// Synthetic NV12 only. Wrap the locked FFmpeg archive's oneVPL calls, not the rate controller.
#define NOMINMAX
#include <windows.h>
#include <d3d11_4.h>
#include <dxgi.h>
#include <wrl/client.h>
#include <algorithm>
#include <chrono>
#include <climits>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <string>
#include <string_view>
#include <vector>
extern "C" {
#include <libavcodec/avcodec.h>
#include <libavutil/hwcontext_d3d11va.h>
#include <libavutil/hwcontext_qsv.h>
}
#include <atomic>
#include <semaphore>
#include <mfxdispatcher.h>
#include "src/QsvStartup.h"
#include "src/AdaptiveRate.h"
#include "AdaptiveRateReports.h"

using Microsoft::WRL::ComPtr;
using Clock = std::chrono::steady_clock;
using Outcome = streamhub::AdaptiveRateQsv::Outcome;

namespace {
  constexpr int fps = 60;
  int width = 1280, height = 720, ceiling = 6000;
  int index_now = -1, opens, closes, attempts, submitted;
  bool rollback, injected, adaptive;
  mfxSession session;
  using Startup = streamhub::QsvStartup;
  std::atomic_int loads, unloads, derives;
  std::atomic<mfxHDL> bound_device {};
  std::binary_semaphore in_derive {0};
  bool fail_derive = false, cancel_during = false;

  void check(bool ok, const char *what) {
    if (!ok) {
      std::fprintf(stderr, "FAIL frame=%d %s\n", index_now, what);
      std::exit(1);
    }
  }

  long long us(Clock::duration delta) {
    return std::chrono::duration_cast<std::chrono::microseconds>(delta).count();
  }

  void check_rate(const AVCodecContext *ctx, int kbps) {
    check(ctx->rc_max_rate == kbps * 1000 && ctx->bit_rate == ctx->rc_max_rate - 1 &&
          !ctx->rc_min_rate && !ctx->rc_buffer_size, "QSV VBR context");
  }

  void readback(int kbps) {
    mfxExtCodingOption3 opt {};
    opt.Header = {MFX_EXTBUFF_CODING_OPTION3, sizeof(opt)};
    mfxExtCodingOption2 opt2 {};
    opt2.Header = {MFX_EXTBUFF_CODING_OPTION2, sizeof(opt2)};
    mfxExtBuffer *ext[] = {&opt.Header, &opt2.Header};
    mfxVideoParam p {};
    p.ExtParam = ext; p.NumExtParam = 2;
    check(MFXVideoENCODE_GetVideoParam(session, &p) == MFX_ERR_NONE, "GetVideoParam");
    std::printf("extbrc=%d max_frame=%u\n", opt2.ExtBRC, opt2.MaxFrameSize);
    check((opt2.ExtBRC == MFX_CODINGOPTION_ON) == adaptive &&
          opt.LowDelayBRC == (adaptive ? MFX_CODINGOPTION_OFF : MFX_CODINGOPTION_ON), "driver BRC mode");
    const auto &v = p.mfx;
    const int scale = std::max<int>(1, v.BRCParamMultiplier);
    std::printf("frame=%d active_kbps=%d max_kbps=%d buffer_kb=%d rc=%d low_power=%d low_delay_brc=%d\n",
                index_now, v.TargetKbps * scale, v.MaxKbps * scale, v.BufferSizeInKB * scale,
                v.RateControlMethod, v.LowPower, opt.LowDelayBRC);
    check(v.TargetKbps * scale == kbps - 1 && v.MaxKbps * scale == kbps && v.RateControlMethod == MFX_RATECONTROL_VBR,
          "driver VBR target/max");
    check(v.LowPower == MFX_CODINGOPTION_ON && v.TargetUsage == 4 &&
          v.CodecProfile == MFX_PROFILE_HEVC_MAIN && v.GopRefDist == 1 && p.AsyncDepth == 1, "driver HEVC options");
  }

  struct Display {
    ComPtr<IDXGIFactory1> factory;
    ComPtr<IDXGIAdapter1> adapter, other;
    DXGI_ADAPTER_DESC1 desc {};

    Display() {
      check(SUCCEEDED(CreateDXGIFactory1(IID_PPV_ARGS(&factory))), "DXGI");
      for (UINT i = 0;; ++i) {
        ComPtr<IDXGIAdapter1> current;
        DXGI_ADAPTER_DESC1 d {};
        const auto hr = factory->EnumAdapters1(i, &current);
        if (hr == DXGI_ERROR_NOT_FOUND) break;
        check(SUCCEEDED(hr) && SUCCEEDED(current->GetDesc1(&d)), "adapter");
        if (d.Flags & DXGI_ADAPTER_FLAG_SOFTWARE) continue;
        bool connected = false;
        for (UINT j = 0; ; ++j) {
          ComPtr<IDXGIOutput> output;
          DXGI_OUTPUT_DESC target {};
          const auto status = current->EnumOutputs(j, &output);
          if (status == DXGI_ERROR_NOT_FOUND) break;
          check(SUCCEEDED(status) && SUCCEEDED(output->GetDesc(&target)), "DXGI output");
          connected |= target.AttachedToDesktop;
        }
        if (connected && d.VendorId == 0x8086) {
          check(!adapter, "test needs one active Intel adapter");
          adapter = current;
          desc = d;
        } else if (!other || d.VendorId == 0x8086) {
          other = current;
        }
      }
      check(adapter && factory->IsCurrent(), "Intel adapter");
    }
  };

  void check_startup() {
    Display display;
    const auto &d = display.desc;
    DXGI_ADAPTER_DESC1 alternate {};
    if (display.other) {
      check(SUCCEEDED(display.other->GetDesc1(&alternate)) && !Startup::matches(d, alternate), "alternate GPU");
      std::printf("other=%04x:%04x same_model=%d\n", alternate.VendorId, alternate.DeviceId,
                  alternate.VendorId == d.VendorId && alternate.DeviceId == d.DeviceId);
    }
    check(Startup::eligible(true, 1, 0, 0) && !Startup::eligible(false, 1, 0, 0) &&
          !Startup::eligible(true, 0, 0, 0) && !Startup::eligible(true, 2, 0, 0) &&
          !Startup::eligible(true, 1, 1, 0) && !Startup::eligible(true, 1, 0, 1), "startup scope");
    auto wrong = d;
    wrong.AdapterLuid.HighPart ^= 1;
    check(!Startup::matches(d, wrong), "high LUID");
    wrong = d; wrong.AdapterLuid.LowPart ^= 1;
    check(!Startup::matches(d, wrong), "low LUID");
    wrong = d; wrong.DeviceId ^= 1;
    check(!Startup::matches(d, wrong), "device");
    wrong = d; wrong.Flags |= DXGI_ADAPTER_FLAG_SOFTWARE;
    check(!Startup::matches(d, wrong), "software");
    wrong = d; wrong.VendorId ^= 1;
    check(!Startup::matches(d, wrong) && Startup::matches(d, d), "vendor");
    {
      Startup off(false);
      check(!off.pending() && !off.take(display.factory.Get(), display.adapter.Get()).qsv && !derives, "disabled worker");
    }
    fail_derive = true;
    {
      Startup failed(true);
      check(!failed.take(display.factory.Get(), display.adapter.Get()).qsv && !failed.pending(), "derive failure");
    }
    fail_derive = false;
    check(derives == 1 && !loads && !unloads, "failed derive cleanup");
    cancel_during = true;
    {
      Startup cancelled(true);
      check(in_derive.try_acquire_for(std::chrono::seconds(5)), "worker entered derive");
      // Simulate a failed ping during the synchronous driver call. Destruction must join and unref.
    }
    cancel_during = false;
    check(derives == 2 && loads == 1 && unloads == 1, "cancel during derive");
    {
      Startup withdrawn(true);
      check(!withdrawn.take(nullptr, display.adapter.Get()).qsv && unloads == 2, "withdrawn display");
    }
    {
      Startup wrong_gpu(true);
      check(!wrong_gpu.take(display.factory.Get(), display.other.Get()).qsv && unloads == 3, "wrong display adapter");
      check(!wrong_gpu.take(display.factory.Get(), display.adapter.Get()).qsv, "consumed mismatch");
    }
    for (int i = 0; i < 2; ++i) {
      Startup next(true);
      auto gpu = next.take(display.factory.Get(), display.adapter.Get());
      check(gpu.qsv && gpu.d3d && !next.pending() && !next.take(display.factory.Get(), display.adapter.Get()).qsv, "single use");
      check(loads == 4 + i && unloads == 3 + i && !opens && !submitted, "isolated startup");
    }
    cancel_during = true;
    {
      Startup skipped(true);
      check(in_derive.try_acquire_for(std::chrono::seconds(5)), "skipped worker entered derive");
      skipped.discard();
      check(!skipped.pending() && !skipped.take(display.factory.Get(), display.adapter.Get()).qsv, "skipped display");
    }
    cancel_during = false;
    check(derives == 7 && loads == 6 && unloads == 6 && !opens && !submitted, "startup resource lifetime");
    std::printf("startup derives=%d loads=%d unloads=%d opens=%d other_adapter=%d\n", derives.load(), loads.load(), unloads.load(), opens, !!display.other);
  }

  AVCodecContext *open_encoder(ComPtr<ID3D11DeviceContext> &immediate) {
    Startup startup(true);
    Display display;
    const auto &desc = display.desc;
    auto prepared = startup.take(display.factory.Get(), display.adapter.Get());
    check(prepared.d3d && prepared.qsv && !startup.pending(), "prepared device");
    prepared.d3d->GetImmediateContext(&immediate);
    ComPtr<ID3D11Multithread> mt;
    check(SUCCEEDED(prepared.d3d.As(&mt)) && mt->GetMultithreadProtected(), "multithread");
    auto *qsv = prepared.qsv.release();
    check(bound_device.exchange(nullptr) == prepared.d3d.Get(), "oneVPL derived device");
    const auto derive = startup.derive_us;

    auto *codec = avcodec_find_encoder_by_name("hevc_qsv");
    auto *ctx = avcodec_alloc_context3(codec);
    check(codec && ctx, "hevc_qsv");
    ctx->width = width; ctx->height = height; ctx->framerate = {fps, 1}; ctx->time_base = {1, fps};
    ctx->pix_fmt = AV_PIX_FMT_QSV; ctx->sw_pix_fmt = AV_PIX_FMT_NV12;
    ctx->hw_frames_ctx = av_hwframe_ctx_alloc(qsv);
    av_buffer_unref(&qsv);
    check(ctx->hw_frames_ctx, "QSV frames");
    auto *pool = reinterpret_cast<AVHWFramesContext *>(ctx->hw_frames_ctx->data);
    pool->width = width; pool->height = height; pool->initial_pool_size = 1;
    pool->format = ctx->pix_fmt; pool->sw_format = ctx->sw_pix_fmt;
    check(!av_hwframe_ctx_init(ctx->hw_frames_ctx), "QSV pool");
    ctx->profile = AV_PROFILE_HEVC_MAIN; ctx->max_b_frames = 0; ctx->gop_size = ctx->keyint_min = INT_MAX;
    ctx->flags = AV_CODEC_FLAG_CLOSED_GOP | AV_CODEC_FLAG_LOW_DELAY; ctx->flags2 |= AV_CODEC_FLAG2_FAST;
    ctx->color_range = AVCOL_RANGE_MPEG; ctx->color_primaries = AVCOL_PRI_BT709;
    ctx->color_trc = AVCOL_TRC_BT709; ctx->colorspace = AVCOL_SPC_BT709;
    ctx->thread_type = FF_THREAD_SLICE; ctx->thread_count = ctx->slices = 1;
    ctx->strict_std_compliance = FF_COMPLIANCE_UNOFFICIAL;
    ctx->rc_max_rate = ceiling * 1000; ctx->bit_rate = ctx->rc_max_rate - 1;
    AVDictionary *opts = nullptr;
    check(!av_dict_parse_string(&opts, "profile=1:preset=4:forced_idr=1:async_depth=1:low_delay_brc=1:low_power=1:"
                                "recovery_point_sei=0:pic_timing_sei=0", "=", ":", 0), "options");
    using Budget = streamhub::AdaptiveRateQsv;
    Budget::configure(ctx, &opts, true, 1);
    ctx->profile = AV_PROFILE_HEVC_MAIN_10;
    Budget::configure(ctx, &opts, true, 0);
    ctx->profile = AV_PROFILE_HEVC_MAIN;
    Budget::configure(ctx, &opts, false, 0);
    check(!av_dict_get(opts, "extbrc", nullptr, 0) &&
          std::string_view(av_dict_get(opts, "low_delay_brc", nullptr, 0)->value) == "1", "fixed or fallback options");
    Budget::configure(ctx, &opts, adaptive, 0);
    const auto before = Clock::now();
    check(!avcodec_open2(ctx, codec, &opts) && !av_dict_count(opts) && session, "open or unused options");
    check(bound_device == prepared.d3d.Get(), "oneVPL encoder device");
    av_dict_free(&opts);
    std::printf("device=%04x:%04x libavcodec=%u derive_us=%lld open_us=%lld\n",
                desc.VendorId, desc.DeviceId, avcodec_version(), derive, us(Clock::now() - before));
    return ctx;
  }

  // Repeat the same 30 textures in every sampling window, independent of encoder state.
  auto pattern(unsigned pitch, unsigned rows) {
    std::vector<std::vector<uint8_t>> data(30, std::vector<uint8_t>(pitch * rows * 3 / 2, 128));
    for (unsigned i = 0; i < data.size(); ++i) {
      unsigned seed = 12345 + i;
      for (int y = 0; y < height; ++y) {
        for (int x = 0; x < width; ++x) {
          seed = 1664525u * seed + 1013904223u;
          unsigned tile = (((x + 8 * i) / 40) ^ ((y + 4 * i) / 32)) & 1;
          data[i][y * pitch + x] = 16 + tile * 60 + (x + y + 4 * i) % 80 + (seed >> 26);
        }
      }
    }
    return data;
  }
}  // namespace

extern "C" {
  // Observe the binding without acquiring a driver-dependent reference via GetHandle.
  decltype(MFXVideoCORE_SetHandle) __real_MFXVideoCORE_SetHandle;
  mfxStatus MFX_CDECL __wrap_MFXVideoCORE_SetHandle(mfxSession s, mfxHandleType type, mfxHDL h) {
    const auto rc = __real_MFXVideoCORE_SetHandle(s, type, h);
    if (rc == MFX_ERR_NONE && type == MFX_HANDLE_D3D11_DEVICE) bound_device = h;
    return rc;
  }
  decltype(MFXLoad) __real_MFXLoad;
  decltype(MFXUnload) __real_MFXUnload;
  decltype(av_hwdevice_ctx_create_derived) __real_av_hwdevice_ctx_create_derived;
  mfxLoader MFX_CDECL __wrap_MFXLoad() {
    ++loads;
    return __real_MFXLoad();
  }
  void MFX_CDECL __wrap_MFXUnload(mfxLoader loader) {
    __real_MFXUnload(loader);
    ++unloads;
  }
  int __wrap_av_hwdevice_ctx_create_derived(AVBufferRef **dst, AVHWDeviceType type, AVBufferRef *base, int flags) {
    ++derives;
    if (fail_derive) return AVERROR(EIO);
    if (cancel_during) {
      in_derive.release();
      std::this_thread::sleep_for(std::chrono::milliseconds(30));
    }
    return __real_av_hwdevice_ctx_create_derived(dst, type, base, flags);
  }

  mfxStatus MFX_CDECL __real_MFXVideoENCODE_Init(mfxSession, mfxVideoParam *);
  mfxStatus MFX_CDECL __real_MFXVideoENCODE_Close(mfxSession);
  mfxStatus MFX_CDECL __real_MFXVideoENCODE_Reset(mfxSession, mfxVideoParam *);
  mfxStatus MFX_CDECL __real_MFXVideoENCODE_EncodeFrameAsync(mfxSession, mfxEncodeCtrl *, mfxFrameSurface1 *, mfxBitstream *, mfxSyncPoint *);

  mfxStatus MFX_CDECL __wrap_MFXVideoENCODE_Init(mfxSession s, mfxVideoParam *p) {
    check(s && ++opens == 1, "reinit");
    session = s;
    return __real_MFXVideoENCODE_Init(s, p);
  }

  mfxStatus MFX_CDECL __wrap_MFXVideoENCODE_Close(mfxSession s) {
    check(s == session && ++closes == 1, "close");
    const auto rc = __real_MFXVideoENCODE_Close(s);
    check(rc == MFX_ERR_NONE, "driver close");
    return rc;
  }

  mfxStatus MFX_CDECL __wrap_MFXVideoENCODE_Reset(mfxSession s, mfxVideoParam *p) {
    check(s == session && !closes && submitted == index_now, "reset after submission or session change");
    ++attempts;
    const auto requested = p->mfx;
    const bool reject = rollback && index_now == 30 && !injected;
    if (injected) check(requested.TargetKbps == 4799 && requested.MaxKbps == 4800, "restore last accepted rate");
    injected |= reject;
    const auto start = Clock::now();
    const auto rc = reject ? MFX_ERR_INCOMPATIBLE_VIDEO_PARAM : __real_MFXVideoENCODE_Reset(s, p);
    std::printf("frame=%d reset=%d target=%d max=%d status=%d injected=%d reset_us=%lld\n",
                index_now, attempts, requested.TargetKbps, requested.MaxKbps, rc, reject, us(Clock::now() - start));
    check(reject ? requested.TargetKbps == 2399 && requested.MaxKbps == 2400 : rc == MFX_ERR_NONE, "reset");
    return rc;
  }

  mfxStatus MFX_CDECL __wrap_MFXVideoENCODE_EncodeFrameAsync(mfxSession s, mfxEncodeCtrl *ctrl, mfxFrameSurface1 *surface,
                                                          mfxBitstream *bs, mfxSyncPoint *sync) {
    check(s == session && !closes, "encode session");
    const auto rc = __real_MFXVideoENCODE_EncodeFrameAsync(s, ctrl, surface, bs, sync);
    if (surface && (rc == MFX_ERR_NONE || rc == MFX_ERR_MORE_DATA || (rc > 0 && sync && *sync))) {
      check(submitted == index_now, "duplicate submission");
      ++submitted;
    }
    return rc;
  }
}

int main(int argc, char **argv) {
  check(argc == 2, "expected startup, step, rollback, guard, control, feedback, desktop or low");
  const std::string_view mode = argv[1];
  if (mode == "startup") {
    check_startup();
    return 0;
  }
  const bool step = mode == "step";
  rollback = mode == "rollback";
  const bool desktop = mode == "desktop";
  const bool guard = mode == "guard";
  const bool feedback = mode == "feedback" || desktop || mode == "low";
  check(step || rollback || guard || feedback || mode == "control", "unknown mode");
  if (desktop || mode == "low") {
    // Automatic Win11 session: 40 Mbps client request, 30.988 Mbps encoder budget.
    width = 2560; height = 1600; ceiling = desktop ? 30988 : 8000;
  }
  const int samples[] = {feedback ? 120 : 60, feedback ? 660 : 240, feedback ? 2820 : 420};
  constexpr int period = 3000;
  const int total = rollback ? 120 : guard ? 240 : desktop ? 2 * period : samples[2] + 120;
  std::printf("mode=%s size=%dx%d fps=%d\n", argv[1], width, height, fps);
  ComPtr<ID3D11DeviceContext> immediate;
  adaptive = mode != "control";
  auto *ctx = open_encoder(immediate);
  streamhub::AdaptiveRateQsv budget {ctx};
  check(budget.supported() == adaptive, "HEVC QSV eligibility");
  check_rate(ctx, ceiling);
  readback(ceiling);
  auto *frame = av_frame_alloc(), *mapped = av_frame_alloc();
  auto *pkt = av_packet_alloc();
  check(frame && mapped && pkt && !av_hwframe_get_buffer(ctx->hw_frames_ctx, frame, 0), "allocate frames");
  frame->width = width; frame->height = height;
  frame->color_range = ctx->color_range; frame->color_primaries = ctx->color_primaries;
  frame->color_trc = ctx->color_trc; frame->colorspace = ctx->colorspace;
  mapped->format = AV_PIX_FMT_D3D11;
  check(!av_hwframe_map(mapped, frame, AV_HWFRAME_MAP_WRITE | AV_HWFRAME_MAP_OVERWRITE), "QSV texture");
  auto *texture = reinterpret_cast<ID3D11Texture2D *>(mapped->data[0]);
  ComPtr<ID3D11Device> owner, encoder;
  texture->GetDevice(&owner);
  immediate->GetDevice(&encoder);
  check(owner.Get() == encoder.Get(), "QSV texture ownership");
  const auto sub = UINT(reinterpret_cast<uintptr_t>(mapped->data[1]));
  D3D11_TEXTURE2D_DESC desc {};
  texture->GetDesc(&desc);
  check(desc.Format == DXGI_FORMAT_NV12 && desc.Width >= UINT(width) && desc.Height >= UINT(height) && sub < desc.ArraySize, "NV12 layout");
  const auto data = pattern(desc.Width, desc.Height);
  const auto path = "qsv-" + std::string(mode) + ".hevc";
  auto *stream = std::fopen(path.c_str(), "wb");
  check(stream, "output");
  HANDLE timer = CreateWaitableTimerExW(nullptr, nullptr, CREATE_WAITABLE_TIMER_HIGH_RESOLUTION, TIMER_ALL_ACCESS);
  check(timer, "pacing timer");
  long long bytes[2][3] {}, max_gap = 0, burst = 0, peak = 0;
  streamhub::AdaptiveRate rate;
  streamhub::AdaptiveRate::clock::time_point tick {};
  check(!budget.request(40), "manual session must ignore adaptive changes");
  if (adaptive) budget.bind(rate);
  if (feedback) {
    rate.start();
    rate.ping(rate_test::ping, tick);
  }
  constexpr int transitions[] = {360, 480, 600, 960, 1200, 1440, 1680, 1920, 2160};
  constexpr int levels[] = {100, 80, 60, 40, 50, 60, 70, 80, 90, 100};
  int stage = 0, slow = 0, slow_changes = 0;
  auto last = Clock::now(), due = last;
  for (int i = 0; i < total; ++i) {
    index_now = i;
    const auto pacing = Clock::now();
    LARGE_INTEGER wait {};
    wait.QuadPart = -10 * us(due - Clock::now());
    if (wait.QuadPart < 0) {
      check(SetWaitableTimer(timer, &wait, 0, nullptr, nullptr, FALSE) && WaitForSingleObject(timer, 500) == WAIT_OBJECT_0, "pace");
    }
    const auto upload = Clock::now();
    due = std::max(due, upload - std::chrono::milliseconds(1)) + std::chrono::nanoseconds(1000000000 / fps);
    immediate->UpdateSubresource(texture, sub, nullptr, data[i % data.size()].data(), desc.Width, 0);
    const auto uploaded = Clock::now();
    frame->pts = i;
    frame->pict_type = i ? AV_PICTURE_TYPE_NONE : AV_PICTURE_TYPE_I;
    if (i) frame->flags &= ~AV_FRAME_FLAG_KEY; else frame->flags |= AV_FRAME_FLAG_KEY;

    // A non-initial good rate distinguishes rollback from restoring the original ceiling.
    const bool reject = rollback && i == 30;
    const int pos = i % period;
    if (!pos) stage = 0;
    const bool transition = feedback && stage < 9 && pos == transitions[stage];
    if (transition) ++stage;
    if (feedback) check(rate.percent() == levels[stage], "unexpected feedback level or transition time");
    const bool change = transition || (rollback && i == 15) ||
                        (step && (i == 180 || i == 360)) || (guard && (i == 15 || i == 30 || i == 90 || i == 120 || i == 150 || i == 180 || i == 210));
    const int percent = guard ? (i >= 15 && i < 30 ? 80 : (i >= 120 && i < 150) || (i >= 180 && i < 210) ? 40 : 100) :
                        feedback ? rate.percent() : rollback ? (i < 15 ? 100 : i < 30 ? 80 : i < 60 ? 40 : 100) :
                        step && i / 180 == 1 ? 40 : 100;
    const int effective = guard && i >= 90 ? std::min(percent, i < 120 ? 80 : 60) : percent;
    const int active = rollback && i >= 15 ? 4800 : ceiling * effective / 100;
    const int prior = attempts;
    check(budget.request(percent) == (change || reject) && attempts == prior, "request must only stage changes");
    check_rate(ctx, reject ? 2400 : active);
    const auto begin = Clock::now();
    const int rc = budget.send(frame);
    const auto result = budget.outcome();
    const auto expected = reject ? Outcome::rolled_back : change ? Outcome::accepted : Outcome::unchanged;
    if (rc || result != expected) {
      std::fprintf(stderr, "FAIL frame=%d send=%d outcome=%d expected=%d\n", i, rc, int(result), int(expected));
      return 1;
    }
    check(attempts - prior == (reject ? 2 : int(change)) && submitted == i + 1, "reset or submission count");
    check(budget.supported() == (adaptive && !(rollback && i >= 30)), "context disable");
    check_rate(ctx, active);
    check(!avcodec_receive_packet(ctx, pkt), "missing packet");
    const auto now = Clock::now();
    const auto gap = i ? us(now - last) : 0;
    if (gap > 33333) {
      ++slow;
      slow_changes += change || reject;
      std::printf("slow_frame=%d switching=%d gap_us=%lld prior_work_us=%lld wait_us=%lld upload_us=%lld setup_us=%lld send_to_packet_us=%lld\n",
                  i, change || reject, gap, us(pacing - last), us(upload - pacing), us(uploaded - upload), us(begin - uploaded), us(now - begin));
    }
    max_gap = std::max(max_gap, gap); last = now;
    check(pkt->pts == i && pkt->dts == i && pkt->size > 0 && bool(pkt->flags & AV_PKT_FLAG_KEY) == !i, "PTS/DTS, size or key");
    bool vcl = false, idr = false;
    for (int j = 0; j + 4 < pkt->size; ++j) {
      if (pkt->data[j] || pkt->data[j + 1] || pkt->data[j + 2] != 1) continue;
      const int type = (pkt->data[j + 3] >> 1) & 63;
      vcl |= type < 32;
      idr |= type == 19 || type == 20;
    }
    check(vcl && idr == !i, "HEVC VCL or IDR");
    check(std::fwrite(pkt->data, 1, pkt->size, stream) == size_t(pkt->size), "write");
    for (int phase = 0; phase < 3; ++phase) {
      if (pos >= samples[phase] && pos < samples[phase] + 120) bytes[i / period][phase] += pkt->size;
    }
    // Only the monitor receives fabricated sizes. Keep the encoded output intact for full decode.
    AVPacket sample = *pkt;
    if (guard && ((i >= 30 && i < 120) || (i >= 180 && i < 210))) {
      sample.size = 200000;
      if (i == 59) sample.flags |= AV_PKT_FLAG_KEY;
    }
    const int cap = budget.observe(sample);
    check(cap == (guard && i == 89 ? 80 : guard && i == 119 ? 60 : 0), "unexpected overshoot decision");
    if (cap) std::printf("frame=%d cap_percent=%d injected_bytes=%d\n", i, cap, sample.size);
    if (feedback) {
      burst += pkt->size;
      if (i % 30 == 29) {
        if (i >= 30) peak = std::max(peak, burst);
        burst = 0;
      }
    }
    av_packet_unref(pkt);
    check(avcodec_receive_packet(ctx, pkt) == AVERROR(EAGAIN), "extra packet");
    if (feedback) {
      rate.sent(i + 1);
      if (pos == 246) rate.gap(rate_test::gap(i - 5, i + 1));
      else if (pos >= 360 && pos < 600 && i % 20 == 0) rate.fec(rate_test::report(i + 1));
      else if (pos != 240 && i % 10 == 0) rate.fec(rate_test::report(i + 1, true));
      if (i % 6 == 5) rate.ping(rate_test::ping, tick += std::chrono::milliseconds(100));
    }
    if (change || reject || !i || i == total - 1 || (rollback && (i == 31 || i == 60)) ||
        (!feedback && (i % 180 == 0 || i % 180 == 179))) {
      const char *name = result == Outcome::rolled_back ? "rolled_back" : result == Outcome::accepted ? "accepted" : "unchanged";
      std::printf("frame=%d percent=%d outcome=%s supported=%d submitted=%d send_to_packet_us=%lld gap_us=%lld\n",
                  i, percent, name, budget.supported(), submitted, us(now - begin), gap);
      readback(active);
    }
  }
  CloseHandle(timer);
  check(!avcodec_send_frame(ctx, nullptr) && avcodec_receive_packet(ctx, pkt) == AVERROR_EOF, "unexpected drain output");
  check(!std::fclose(stream), "flush");
  av_packet_free(&pkt); av_frame_free(&mapped); av_frame_free(&frame); avcodec_free_context(&ctx);
  check(derives == 1 && loads == 1 && unloads == 1, "prepared device release");
  check(opens == 1 && closes == 1 && injected == rollback && submitted == total, "lifetime or injection");
  if (feedback) {
    check(stage == 9 && attempts == (desktop ? 18 : 9), "feedback change count");
    std::printf("peak_half_second_kbps=%.1f\n", peak * .016);
    check(peak * .016 <= 1.5 * ceiling, "sustained overshoot");
  }
  if (guard) check(attempts == 7 && rate.qsv.cap == 60 && !rate.qsv.held, "guard must preserve further adaptation");
  if (rollback) check(rate.qsv.held == 80, "session must remember accepted rate after a rejected change");
  std::printf("slow_frames=%d slow_changes=%d\n", slow, slow_changes);
  for (int cycle = 0; !rollback && !guard && cycle < (desktop ? 2 : 1); ++cycle) {
    const auto &sample = bytes[cycle];
    std::printf("bytes/120frames=%lld,%lld,%lld measured_kbps=%.1f,%.1f,%.1f\n",
                sample[0], sample[1], sample[2], sample[0] * .004, sample[1] * .004, sample[2] * .004);
    check(sample[2] > bytes[0][0] * .8 && sample[2] < bytes[0][0] * 1.2, "recovery vs initial ceiling");
    check(sample[2] > sample[0] * .8 && sample[2] < sample[0] * 1.2, "recovery");
    check((step || feedback) ? sample[1] * 1.5 < std::min(sample[0], sample[2]) : sample[1] > sample[0] * .8 && sample[1] < sample[0] * 1.2,
          "byte response");
  }
  std::printf("mode=%s init=%d close=%d frames=%d submitted=%d idr=1 attempts=%d injected=%d max_gap_us=%lld\n",
              argv[1], opens, closes, total, submitted, attempts, injected, max_gap);
}
