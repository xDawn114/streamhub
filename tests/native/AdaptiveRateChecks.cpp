// Offline. Link against the same static FFmpeg and x264 archives as the candidate.
#include "src/AdaptiveRate.h"
#include "AdaptiveRateReports.h"
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
extern "C" {
#include <x264.h>
#include <libavutil/opt.h>
}

using namespace std::chrono_literals;
using streamhub::AdaptiveRate;
using streamhub::AdaptiveRateX264;
using rate_test::gap;
using rate_test::ping;
using rate_test::report;

void check(bool ok, const char *message) {
  if (!ok) {
    std::fprintf(stderr, "FAIL %s\n", message);
    std::exit(1);
  }
}

// Wrap the actual archive calls. A recycled pointer still fails the open count.
x264_t *handle;
int opens, closes, encodes, changes;
extern "C" {
x264_t *__real_x264_encoder_open_165(x264_param_t *);
int __real_x264_encoder_reconfig(x264_t *, x264_param_t *);
int __real_x264_encoder_encode(x264_t *, x264_nal_t **, int *, x264_picture_t *, x264_picture_t *);
void __real_x264_encoder_close(x264_t *);
x264_t *__wrap_x264_encoder_open_165(x264_param_t *p) {
  check(++opens == 1, "reopen");
  return handle = __real_x264_encoder_open_165(p);
}
int __wrap_x264_encoder_reconfig(x264_t *h, x264_param_t *p) {
  check(h && h == handle && !closes, "reconfig handle");
  int rc = __real_x264_encoder_reconfig(h, p);
  std::printf("frame=%d reconfig=%d rate=%d max=%d buf=%d\n", encodes, rc, p->rc.i_bitrate, p->rc.i_vbv_max_bitrate, p->rc.i_vbv_buffer_size);
  check(!rc, "reconfig");
  ++changes;
  return rc;
}
int __wrap_x264_encoder_encode(x264_t *h, x264_nal_t **n, int *nn, x264_picture_t *in, x264_picture_t *out) {
  check(h && h == handle && !closes, "encode handle");
  if (in) ++encodes;
  return __real_x264_encoder_encode(h, n, nn, in, out);
}
void __wrap_x264_encoder_close(x264_t *h) {
  check(h && h == handle && ++closes == 1, "close handle");
  __real_x264_encoder_close(h);
}
}

struct Replay {
  AdaptiveRate rate;
  AdaptiveRate::clock::time_point now {};
  std::uint32_t frame = 0;

  void start() {
    rate.start();
    rate.ping(ping, now);
  }

  void window(int frames, int lost, int ticks = 20) {
    for (int i = 0; i < frames; ++i) {
      rate.sent(++frame);
      if (i < lost) rate.fec(report(frame));
    }
    for (int i = 0; i < ticks; ++i) {
      now += 2000ms / ticks;
      rate.ping(ping, now);
    }
  }
};

void gapBoundaries() {
  Replay a;
  a.start();
  auto send = [&a](int count) { while (count--) a.rate.sent(++a.frame); };
  send(120);
  a.rate.gap(gap(1, 7).substr(0, 7));
  a.rate.gap(gap(1, 7) + "!");
  a.rate.gap(gap(1, 1));
  a.rate.gap(gap(50, 8));
  a.rate.gap(gap(100, 122));
  a.rate.gap(gap(8u - 1025, 8));
  a.rate.gap(gap(31, 36));
  a.rate.gap(gap(32, 36));
  a.rate.fec(report(31));
  a.window(0, 0);
  check(a.rate.percent() == 100, "invalid, oversized, future and overlapping gap reports");
  send(120);
  a.rate.gap(gap(1, 7));
  a.rate.gap(gap(118, 126));
  a.window(0, 0);
  check(a.rate.percent() == 100, "clip previous window to five valid losses");
  send(120);
  a.rate.gap(gap(238, 246));
  a.rate.fec(report(246));
  a.window(0, 0);
  check(a.rate.percent() == 80, "five whole frames plus one incomplete frame");
  a.frame += 8;
  send(120);
  for (unsigned i = 361; i <= 368; ++i) a.rate.fec(report(i));
  a.rate.gap(gap(361, 369));
  a.window(0, 0);
  check(a.rate.percent() == 80, "no report may charge unsent frames");
  a.rate.gap(gap(489, 495));
  a.window(120, 0);
  check(a.rate.percent() == 80, "gap cannot predict future IDs");
  a.window(120, 0);
  check(a.rate.percent() == 90, "recovery after three clean windows");
  a.rate.sent(a.frame = UINT32_MAX - 3);
  a.rate.ping(ping, a.now += 1s);
  send(120);
  a.rate.gap(gap(UINT32_MAX - 2, 3));
  a.window(0, 0);
  check(a.rate.percent() == 70, "frame counter wrap");
  std::puts("gap checks OK");
}

void boundaries() {
  gapBoundaries();
  Replay clean;
  clean.start();
  for (int i = 0; i < 3; ++i) clean.window(120, 6);
  check(clean.rate.percent() == 40, "three impaired windows hit the floor");
  for (int i = 1; i <= 13; ++i) {
    clean.window(120, 0);
    check(clean.rate.percent() == 40 + (i - 1) / 2 * 10, "six clean seconds then four per step");
  }
  clean.window(120, 6);
  clean.window(120, 0); clean.window(120, 0);
  check(clean.rate.percent() == 80, "a new drop requires the full first observation period");
  clean.window(120, 0);
  check(clean.rate.percent() == 90, "first probe after a fresh drop");
  clean.window(120, 1);
  clean.window(120, 0); clean.window(120, 0);
  check(clean.rate.percent() == 90, "one lost frame cancels accelerated recovery");
  clean.window(120, 0);
  check(clean.rate.percent() == 100, "three clean windows recover after interruption");
  Replay a, b;
  a.window(60, 12);
  check(a.rate.percent() == 0, "inactive session");
  a.start();
  a.window(29, 10);
  a.window(60, 2);
  a.window(120, 5);
  a.window(60, 6, 10);
  check(a.rate.percent() == 100, "small send, loss or ping sample");
  for (int i = 0; i < 30; ++i) {
    a.rate.sent(++a.frame);
    a.rate.fec(report(a.frame, true));
    a.rate.fec(report(a.frame, false, 2));
    a.rate.fec(report(a.frame).substr(0, 20));
    auto invalid = report(a.frame);
    invalid[17] = 3;
    a.rate.fec(invalid);
    a.rate.fec(report(a.frame + 1));
    a.rate.fec(report(a.frame - 31));
  }
  for (int i = 0; i < 12; ++i) a.rate.fec(report(a.frame, false, i % 2));
  a.window(0, 0);
  check(a.rate.percent() == 100, "repaired, malformed, future, stale or duplicate block");
  a.window(60, 3);
  check(a.rate.percent() == 80, "5 percent threshold");
  a.rate.start();
  check(a.rate.percent() == 80, "same-session display handoff");
  // Missing heartbeats must hold a mid-range target even with pending loss reports.
  for (int i = 0; i < 60; ++i) {
    a.rate.sent(++a.frame);
    if (i < 6) a.rate.fec(report(a.frame));
  }
  a.now += 7s;
  a.rate.ping(ping, a.now);
  check(a.rate.percent() == 80, "stale losses on first ping after silence");
  for (int i = 0; i < 3; ++i) {
    for (int j = 0; j < 60; ++j) a.rate.sent(++a.frame);
    a.rate.ping(ping, a.now += 2s);
  }
  check(a.rate.percent() == 80, "sparse pings cannot recover");
  b.start();
  for (int i = 0; i < 5; ++i) a.window(120, 6);
  check(a.rate.percent() == 40 && b.rate.percent() == 100, "floor and old session isolation");
  a.window(60, 0); a.window(60, 0);
  for (int i = 0; i < 180; ++i) {
    a.rate.sent(++a.frame);
    a.rate.fec(report(a.frame));
    a.rate.ping(ping.substr(0, 6), a.now += 100ms);
  }
  check(a.rate.percent() == 40, "no valid heartbeat");
  a.rate.ping(ping, a.now);
  a.window(60, 0); a.window(60, 0);
  check(a.rate.percent() == 40, "gap cancels recovery history");
  a.window(60, 1); a.window(60, 0); a.window(60, 0);
  check(a.rate.percent() == 40, "one loss interrupts recovery");
  a.window(60, 0);
  check(a.rate.percent() == 50, "three consecutive recovery windows");
  for (int i = 0; i < 4; ++i) a.window(0, 0);
  check(a.rate.percent() == 50, "idle video");

  AVCodecContext ctx {};
  ctx.codec = avcodec_find_encoder_by_name("libx264");
  ctx.slices = 1;
  ctx.bit_rate = 1500000;
  AdaptiveRateX264 budget(&ctx, 60);
  check(budget.apply(a.rate) && ctx.bit_rate == 1000000 && ctx.rc_buffer_size == 16666, "low budget and one slice");
  for (int i = 0; i < 21; ++i) a.window(60, 0);
  check(a.rate.percent() == 100 && budget.apply(a.rate) && ctx.bit_rate == 1500000, "manual ceiling");
  ctx.bit_rate = 900000;
  check(!AdaptiveRateX264(&ctx, 60).supported(), "sub-floor budget stays fixed");
  ctx.bit_rate = 6000000;
  AVCodec other {};
  other.name = "h264_nvenc";
  ctx.codec = &other;
  check(!AdaptiveRateX264(&ctx, 60).supported() && !AdaptiveRateX264(nullptr, 60).supported(), "unsupported encoder");
  std::puts("boundary checks OK");
}

void draw(AVFrame *frame, int i) {
  check(!av_frame_make_writable(frame), "writable");
  frame->pts = i;
  unsigned seed = 12345 + i % 180;
  for (int y = 0; y < frame->height; ++y) {
    auto *row = frame->data[0] + y * frame->linesize[0];
    for (int x = 0; x < frame->width; ++x) {
      seed = seed * 1664525u + 1013904223u;
      row[x] = 16 + ((x + y + 3 * (i % 180)) % 176) + (seed >> 27);
    }
    if (y % 2 == 0) {
      for (int p = 1; p <= 2; ++p) std::memset(frame->data[p] + y / 2 * frame->linesize[p], 128, frame->width / 2);
    }
  }
}

void direct_rate(AVCodecContext *ctx, int kbps) {
  ctx->bit_rate = ctx->rc_max_rate = ctx->rc_min_rate = kbps * 1000;
  ctx->rc_buffer_size = ctx->bit_rate / 40;
}

int main(int argc, char **argv) {
  const bool feedback = argc == 2 && std::string_view(argv[1]) == "feedback";
  check(feedback || (argc == 2 && std::string_view(argv[1]) == "direct"), "expected direct or feedback");
  av_log_set_level(AV_LOG_ERROR);
  if (feedback) boundaries();
  auto *codec = avcodec_find_encoder_by_name("libx264");
  auto *ctx = avcodec_alloc_context3(codec);
  check(codec && ctx, "codec");
  ctx->width = 960; ctx->height = 540; ctx->time_base = {1, 60}; ctx->framerate = {60, 1};
  ctx->pix_fmt = AV_PIX_FMT_YUV420P; ctx->max_b_frames = 0; ctx->gop_size = 100000;
  ctx->slices = 2; ctx->thread_count = 2;
  check(!av_opt_set(ctx->priv_data, "preset", "superfast", 0) && !av_opt_set(ctx->priv_data, "tune", "zerolatency", 0), "options");
  direct_rate(ctx, 6000);
  check(!avcodec_open2(ctx, codec, nullptr), "open");
  auto *frame = av_frame_alloc();
  auto *pkt = av_packet_alloc();
  check(frame && pkt, "alloc");
  frame->width = ctx->width; frame->height = ctx->height; frame->format = ctx->pix_fmt;
  check(!av_frame_get_buffer(frame, 32), "buffer");

  AdaptiveRateX264 budget(ctx, 60);
  Replay replay;
  if (feedback) replay.start();
  const int rates[] = {6000, 2400, 6000};
  // Same input phase for all three 120-frame samples. Exclude 60 transition frames.
  const int start[] = {feedback ? 120 : 60, feedback ? 660 : 240, feedback ? 2820 : 420};
  const int total = start[2] + 120;
  long long bytes[3] {};
  int keys = 0, transitions = 0;
  for (int i = 0; i < total; ++i) {
    draw(frame, i);
    if (feedback) {
      transitions += budget.apply(replay.rate);
    } else if (i % 180 == 0) {
      direct_rate(ctx, rates[i / 180]);
    }
    check(!avcodec_send_frame(ctx, frame) && !avcodec_receive_packet(ctx, pkt), "one packet");
    check(pkt->pts == i && pkt->dts == i && pkt->size > 0, "continuous pts/dts");
    keys += !!(pkt->flags & AV_PKT_FLAG_KEY);
    if (i == 0) check(keys == 1, "first keyframe");
    x264_param_t active;
    x264_encoder_parameters(handle, &active);
    check(active.rc.i_bitrate == ctx->bit_rate / 1000 && active.rc.i_vbv_max_bitrate == active.rc.i_bitrate &&
          active.rc.i_vbv_buffer_size == ctx->rc_buffer_size / 1000 && active.rc.i_bitrate <= 6000, "live x264 rate/VBV");
    for (int phase = 0; phase < 3; ++phase) {
      if (i >= start[phase] && i < start[phase] + 120) {
        check(active.rc.i_bitrate == rates[phase], "wrong phase rate");
        bytes[phase] += pkt->size;
      }
    }
    av_packet_unref(pkt);
    check(avcodec_receive_packet(ctx, pkt) == AVERROR(EAGAIN), "extra packet");
    if (feedback) {
      replay.rate.sent(++replay.frame);
      // 60 fps, ping every 100 ms. Three 2 s windows with six residual losses each.
      if (i == 246) replay.rate.gap(gap(241, 247));
      if (i >= 360 && i < 600 && i % 20 == 0) replay.rate.fec(report(replay.frame));
      if (i % 31 == 0) replay.rate.fec(report(replay.frame, true));
      if (i % 6 == 5) replay.rate.ping(ping, replay.now += 100ms);
    }
  }
  check(!avcodec_send_frame(ctx, nullptr) && avcodec_receive_packet(ctx, pkt) == AVERROR_EOF, "drain");
  av_packet_free(&pkt); av_frame_free(&frame); avcodec_free_context(&ctx);
  std::printf("%s opens=%d closes=%d encodes=%d changes=%d keys=%d\n", argv[1], opens, closes, encodes, changes, keys);
  for (int i = 0; i < 3; ++i) std::printf("target=%d bytes=%lld measured=%.1f kbps\n", rates[i], bytes[i], bytes[i] * 0.004);
  check(opens == 1 && closes == 1 && encodes == total && keys == 1, "lifecycle");
  check(changes == (feedback ? 18 : 4) && (!feedback || transitions == 9), "unexpected reconfig count");
  check(bytes[1] * 1.5 < bytes[0] && bytes[1] * 1.5 < bytes[2] &&
        bytes[2] >= bytes[0] * 0.8 && bytes[2] <= bytes[0] * 1.2, "byte change or recovery");
}
