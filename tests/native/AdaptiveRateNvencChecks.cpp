// Synthetic D3D11 textures only. Trace the driver's actual table in this test process.
#include <winsock2.h>
#include "src/nvenc/nvenc_d3d11_native.h"
#include "src/config.h"
#include "src/platform/common.h"
#include "src/AdaptiveRate.h"
#include "AdaptiveRateReports.h"
#include <bit>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <wrl/client.h>
extern "C" {
#include <moonlight-common-c/src/Limelight-internal.h>
}

using namespace NVENC_NAMESPACE;
using namespace std::chrono_literals;
using Microsoft::WRL::ComPtr;
using streamhub::AdaptiveRate;

// Supply only the globals referenced by the isolated production objects.
boost::log::sources::severity_logger<int> debug {1}, info {2}, warning {3}, error {4};
config::sunshine_t config::sunshine {};
config::video_t config::video {};

namespace {
  void check(bool ok, const char *message) {
    if (!ok) {
      std::fprintf(stderr, "FAIL %s\n", message);
      std::exit(1);
    }
  }

  NV_ENCODE_API_FUNCTION_LIST api;
  NV_ENC_INITIALIZE_PARAMS init;
  NV_ENC_CONFIG initial;
  void *session;
  int opens, closes, inits, attempts, changes, frame;
  std::uint32_t active;
  std::string_view mode;

  NVENCSTATUS NVENCAPI on_open(NV_ENC_OPEN_ENCODE_SESSION_EX_PARAMS *p, void **s) {
    check(++opens == 1, "reopen");
    auto status = api.nvEncOpenEncodeSessionEx(p, s);
    if (status == NV_ENC_SUCCESS) session = *s;
    return status;
  }

  NVENCSTATUS NVENCAPI on_close(void *s) {
    check(s == session && ++closes == 1, "destroy");
    return api.nvEncDestroyEncoder(s);
  }

  NVENCSTATUS NVENCAPI on_init(void *s, NV_ENC_INITIALIZE_PARAMS *p) {
    check(s == session && ++inits == 1, "reinit");
    init = *p;
    init.encodeConfig = nullptr;
    initial = *p->encodeConfig;
    active = initial.rcParams.averageBitRate;
    std::printf("init=%p bps=%u max=%u vbv=%u\n", s, active, initial.rcParams.maxBitRate, initial.rcParams.vbvBufferSize);
    return api.nvEncInitializeEncoder(s, p);
  }

  NVENCSTATUS NVENCAPI on_caps(void *s, GUID guid, NV_ENC_CAPS_PARAM *p, int *value) {
    if (mode == "unsupported" && p->capsToQuery == NV_ENC_CAPS_SUPPORT_DYN_BITRATE_CHANGE) {
      *value = 0;
      return NV_ENC_SUCCESS;
    }
    return api.nvEncGetEncodeCaps(s, guid, p, value);
  }

  NVENCSTATUS NVENCAPI on_change(void *s, NV_ENC_RECONFIGURE_PARAMS *p) {
    ++attempts;
    check(s && s == session && !closes && !p->forceIDR && !p->resetEncoder, "handle, IDR or reset");
    auto params = p->reInitEncodeParams;
    const auto &config = *params.encodeConfig;
    params.encodeConfig = nullptr;
    check(!std::memcmp(&params, &init, sizeof(init)), "initialization parameters changed");
    auto expected = initial;
    const auto target = config.rcParams.averageBitRate;
    check(target >= 1000000 && target <= initial.rcParams.averageBitRate && target != active, "target bounds");
    expected.rcParams.averageBitRate = target;
    // At 60 Hz, the manual +20% buffer is 1/50 s and the default is 1/60 s.
    expected.rcParams.vbvBufferSize = target / (mode == "tablet" ? 60 : 50);
    check(config.rcParams.vbvBufferSize == expected.rcParams.vbvBufferSize, "VBV scaling");
    check(!std::memcmp(&config, &expected, sizeof(config)), "quality, maximum or codec changed");
    const bool reject = mode == "failure" && attempts == 2;
    auto rc = reject ? NV_ENC_ERR_UNSUPPORTED_PARAM : api.nvEncReconfigureEncoder(s, p);
    std::printf("frame=%d handle=%p target=%u vbv=%u status=%d injected=%d\n", frame, s, target,
                expected.rcParams.vbvBufferSize, rc, reject);
    if (!reject) {
      check(rc == NV_ENC_SUCCESS, "driver reconfigure");
      active = target;
      ++changes;
    }
    return rc;
  }

  void send_report(AdaptiveRate &rate, bool repaired) {
    static_assert(SS_FRAME_FEC_PTYPE == 0x5502 && sizeof(SS_FRAME_FEC_STATUS) == 21);
    auto be16 = [](std::uint16_t n) { return std::byteswap(n); };
    SS_FRAME_FEC_STATUS fec {
      std::byteswap(std::uint32_t(frame)), be16(repaired ? 11 : 10), be16(8), be16(2),
      be16(10), be16(2), be16(8), be16(repaired ? 2 : 1), 20, 0, 1
    };
    rate.fec({reinterpret_cast<const char *>(&fec), sizeof(fec)});
  }

  void draw(std::vector<unsigned char> &yuv, int width, int height, int phase) {
    std::uint32_t seed = phase + 1;
    for (int y = 0; y < height; ++y) {
      for (int x = 0; x < width; ++x) {
        seed = seed * 1664525 + 1013904223;
        yuv[y * width + x] = 16 + (seed >> 25) + (y + x + phase * 5) % 90;
      }
    }
  }
}  // namespace

int main(int argc, char **argv) {
  check(argc == 2, "missing mode");
  mode = argv[1];
  const bool tablet = mode == "tablet";
  const bool feedback = mode == "feedback", direct = mode == "direct" || tablet, failure = mode == "failure";
  const int width = tablet ? 3096 : 1280, height = tablet ? 2064 : 720;
  const bool fixed = mode == "unsupported" || mode == "floor";
  check(feedback || direct || failure || fixed, "unknown mode");
  ComPtr<IDXGIFactory1> factory;
  check(SUCCEEDED(CreateDXGIFactory1(IID_PPV_ARGS(&factory))), "factory");
  ComPtr<IDXGIAdapter1> adapter;
  for (unsigned i = 0; factory->EnumAdapters1(i, adapter.ReleaseAndGetAddressOf()) == S_OK; ++i) {
    DXGI_ADAPTER_DESC1 desc {};
    check(SUCCEEDED(adapter->GetDesc1(&desc)), "adapter info");
    if (desc.VendorId == 0x10de) {
      std::printf("adapter=%ls sdk=%u mode=%s\n", desc.Description, NVENC_SDK_VERSION, argv[1]);
      break;
    }
  }
  check(!!adapter, "no NVIDIA adapter");
  ComPtr<ID3D11Device> dev;
  ComPtr<ID3D11DeviceContext> ctx;
  check(SUCCEEDED(D3D11CreateDevice(adapter.Get(), D3D_DRIVER_TYPE_UNKNOWN, nullptr, 0, nullptr, 0,
                                  D3D11_SDK_VERSION, &dev, nullptr, &ctx)), "D3D11");
  auto dll = nvenc::make_shared_dll(LoadLibraryExW(L"nvEncodeAPI64.dll", nullptr, LOAD_LIBRARY_SEARCH_SYSTEM32));
  check(!!dll, "driver DLL");
  nvenc_d3d11_native enc(dev.Get(), dll);
  check(enc.init_library(), "driver API");
  api = *enc.nvenc;
  enc.nvenc->nvEncInitializeEncoder = on_init;
  enc.nvenc->nvEncOpenEncodeSessionEx = on_open;
  enc.nvenc->nvEncDestroyEncoder = on_close;
  enc.nvenc->nvEncGetEncodeCaps = on_caps;
  enc.nvenc->nvEncReconfigureEncoder = on_change;

  nvenc::nvenc_config settings;
  if (!tablet) {
    settings.quality_preset = 4;
    settings.adaptive_quantization = true;
    settings.enable_min_qp = true;
    settings.min_qp_hevc = 19;
    settings.vbv_percentage_increase = 20;
  }
  const int client = tablet ? 18000 : feedback ? 9000 : failure ? 1500 : mode == "floor" ? 900 : 6000;
  config::video.max_bitrate = feedback ? 6000 : mode == "direct" ? 9000 : 0;
  const unsigned ceiling = feedback ? 6000 : client;
  video::config_t request {width, height, 60, 0, client, 1, 0, 0, 1, 0, 0, 0};
  check(enc.create_encoder(settings, request, {video::colorspace_e::rec709, false, 8}, platf::pix_fmt_e::nv12), "create");
  nvenc::nvenc_encoder &encoder = enc;
  check(encoder.supports_adaptive_rate() == !fixed && active == ceiling * 1000, "initial ceiling");
  check(init.encodeWidth == unsigned(width) && init.encodeHeight == unsigned(height) &&
        init.frameRateNum == 60 * init.frameRateDen && init.frameRateDen, "frame geometry or rate");
  std::printf("size=%ux%u fps=%u/%u\n", init.encodeWidth, init.encodeHeight, init.frameRateNum, init.frameRateDen);
  check(init.encodeGUID == NV_ENC_CODEC_HEVC_GUID && init.presetGUID == (tablet ? NV_ENC_PRESET_P1_GUID : NV_ENC_PRESET_P4_GUID) &&
        initial.rcParams.enableAQ == settings.adaptive_quantization &&
        initial.rcParams.enableMinQP == settings.enable_min_qp && (tablet || initial.rcParams.minQP.qpInterP == 19) &&
        initial.rcParams.multiPass == NV_ENC_TWO_PASS_QUARTER_RESOLUTION && !initial.encodeCodecConfig.hevcConfig.enableFillerDataInsertion,
        "manual quality or filler");
  auto limited = initial;
  limited.rcParams.maxBitRate = 800000;
  enc.configure_rate_control(limited, settings, request, init.encodeGUID);
  check(limited.rcParams.averageBitRate == 800000 && limited.rcParams.maxBitRate == 800000, "positive preset limit");
  encoder.apply_rate_percent(101);
  encoder.apply_rate_percent(0);
  check(!attempts, "invalid targets");
  const auto texture = enc.get_input_texture();
  const auto output = enc.output_bitstream;
  const auto input = enc.registered_input_buffer;
  std::vector<unsigned char> yuv(width * height * 3 / 2, 128);
  const auto file = "nvenc-" + std::string(mode) + ".hevc";
  auto *stream = std::fopen(file.c_str(), "wb");
  check(stream, "output");
  constexpr std::string_view ping {"\4\0\0\0\0\0\0\0", 8};
  AdaptiveRate rate;
  AdaptiveRate::clock::time_point now {};
  rate.start();
  rate.ping(ping, now);
  const int samples[] = {feedback ? 120 : 60, feedback ? 660 : 240, feedback ? 2820 : 420};
  const int total = feedback || direct ? samples[2] + 120 : 120;
  std::uint32_t bytes[3] {};
  for (int i = 0; i < total; ++i) {
    frame = i + 1;
    draw(yuv, width, height, i % 60);
    ctx->UpdateSubresource(texture, 0, nullptr, yuv.data(), width, 0);
    if (feedback) {
      encoder.apply_rate_percent(rate.percent());
      const int percent = i < 360 ? 100 : i < 480 ? 80 : i < 600 ? 60 : i < 960 ? 40 :
                          std::min(100, 50 + (i - 960) / 240 * 10);
      check(active == unsigned(percent) * 60000, "unexpected loss or recovery step");
    } else if (direct) {
      encoder.apply_rate_percent(i >= 180 && i < 360 ? 40 : 100);
      check(active == (i >= 180 && i < 360 ? ceiling * 400 : ceiling * 1000), "direct target");
    } else {
      encoder.apply_rate_percent(i < 30 ? 100 : i < 60 ? 40 : 100);
      if (failure && i >= 30) check(active == 1000000, "failure must hold last successful target");
    }
    const auto packet = encoder.encode_frame(frame, i == 0);
    check(packet.frame_index == unsigned(frame) && !packet.data.empty() && packet.idr == (i == 0), "timestamp, payload or IDR");
    check(enc.encoder == session && enc.output_bitstream == output && enc.registered_input_buffer == input &&
          enc.get_input_texture() == texture && !closes, "session or resource changed");
    check(std::fwrite(packet.data.data(), 1, packet.data.size(), stream) == packet.data.size(), "write");
    for (int j = 0; j < 3; ++j) {
      if (i >= samples[j] && i < samples[j] + 120) bytes[j] += packet.data.size();
    }
    if (feedback) {
      rate.sent(frame);
      // First two windows have repaired reports only. Then three windows at 6/120 lost.
      if (i == 246) rate.gap(rate_test::gap(241, 247));
      else if (i >= 360 && i < 600 && i % 20 == 0) send_report(rate, false);
      else if (i != 240 && i % 10 == 0) send_report(rate, true);
      if (i % 6 == 5) rate.ping(ping, now += 100ms);
    }
  }
  check(!std::fclose(stream), "flush");
  if (failure) check(!encoder.supports_adaptive_rate() && attempts == 2 && changes == 1, "driver rejection retry");
  if (fixed) check(!attempts, "fixed budget");
  if (feedback || direct) {
    check(changes == (feedback ? 9 : 2) && attempts == changes, "transition count");
    check(bytes[1] * 1.5 < bytes[0] && bytes[1] * 1.5 < bytes[2] && bytes[2] > bytes[0] * .85, "byte response");
    std::printf("bytes/120frames=%u,%u,%u targets_kbps=%u,%u,%u\n",
                bytes[0], bytes[1], bytes[2], ceiling, ceiling * 40 / 100, ceiling);
  }
  encoder.destroy_encoder();
  encoder.apply_rate_percent(60);
  check(!encoder.supports_adaptive_rate() && opens == 1 && inits == 1 && closes == 1, "lifetime");
  std::printf("open/init/close=1/1/1 frames=%d idr=1 attempts=%d changes=%d quality=preserved client=%d host=%d\n",
              total, attempts, changes, client, config::video.max_bitrate);
}
