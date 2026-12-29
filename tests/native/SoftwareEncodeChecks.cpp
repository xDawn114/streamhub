// Replaces only Sunshine main; no desktop, driver, server or network initialization.
#include "src/platform/windows/display.h"
#include <algorithm>
#include <thread>
extern "C" {
#include <libavutil/sha.h>
}

namespace {
  using bench_clock = std::chrono::steady_clock;
  using instant = bench_clock::time_point;
  using image = std::shared_ptr<platf::img_t>;
  constexpr int w = 2258, h = 1360, positions = 12, warmup = 16;
  int mouse_calls = 0;
  bool verify_pixels = false;
  std::vector<std::array<uint8_t, 32>> hashes;

  void check(bool ok, const char *msg) {
    if (!ok) {
      std::cerr << msg << std::endl;
      std::exit(1);
    }
  }

  long long us(instant a, instant b) {
    return std::chrono::duration_cast<std::chrono::microseconds>(b - a).count();
  }

  long long cpu_us() {
    FILETIME created, ended, kernel, user;
    check(GetProcessTimes(GetCurrentProcess(), &created, &ended, &kernel, &user), "GetProcessTimes");
    auto ticks = [](FILETIME t) { return (uint64_t(t.dwHighDateTime) << 32) | t.dwLowDateTime; };
    return (ticks(kernel) + ticks(user)) / 10;
  }

  // Only RAM allocation is used. A real DXGI output would be required to query HDR.
  struct synthetic_display: platf::dxgi::display_ddup_ram_t {
    bool is_hdr() override { return false; }
  };

  int position(int i) {
    return std::abs(i % (2 * (positions - 1)) - (positions - 1));
  }

  image draw(synthetic_display &display, int pos) {
    auto img = display.alloc_img();
    check(img && display.complete_img(img.get(), false) == 0 && img->row_pitch == 9216, "RAM allocation");
    const int left = 100 + 96 * pos;
    for (int y = 0; y < h; ++y) {
      auto *row = reinterpret_cast<uint32_t *>(img->data + img->row_pitch * y);
      for (int x = 0; x < img->row_pitch / 4; ++x) {
        row[x] = 0xff142030u + ((x / 40 + y / 32) % 7) * 0x040403u;
      }
      if (y < 240 || y >= 984) continue;
      std::fill_n(row + left, 920, y < 298 ? 0xff2f65a7u : 0xfff4f5f7u);
      if (y >= 380 && y % 28 < 9) {
        for (int x = 30; x < 830 - (y / 28 % 4) * 76; x += 14) {
          std::fill_n(row + left + x, 10, 0xff303440u);
        }
      }
    }
    return img;
  }

  struct output {
    instant received;
    video::packet_t packet;
  };
}

// Link wrapper: refuse any Mouse Keys side effect even on a VM with no mouse.
extern "C" void __wrap__ZN5platf17enable_mouse_keysEv() {
  ++mouse_calls;
}

// Hash active planes only in separate correctness runs, never in timing runs.
extern "C" int __real_avcodec_send_frame(AVCodecContext *, const AVFrame *);
extern "C" int __wrap_avcodec_send_frame(AVCodecContext *ctx, const AVFrame *frame) {
  if (verify_pixels && frame) {
    check(std::string_view(ctx->codec->name) == "libx264" && frame->format == AV_PIX_FMT_YUV420P &&
          frame->width == w && frame->height == h, "unexpected x264 input");
    auto *sha = av_sha_alloc();
    check(sha && !av_sha_init(sha, 256), "SHA-256 init");
    for (int plane = 0; plane < 3; ++plane) {
      const int divisor = plane ? 2 : 1;
      for (int y = 0; y < h / divisor; ++y) {
        av_sha_update(sha, frame->data[plane] + y * frame->linesize[plane], w / divisor);
      }
    }
    av_sha_final(sha, hashes.emplace_back().data());
    av_free(sha);
  }
  return __real_avcodec_send_frame(ctx, frame);
}

int main(int argc, char **argv) {
  check(argc == 4, "usage: probe verify|serial|paced measured_frames new_output_prefix");
  SetDefaultDllDirectories(LOAD_LIBRARY_SEARCH_APPLICATION_DIR | LOAD_LIBRARY_SEARCH_SYSTEM32);
  lifetime::argv = argv;
  mail::man = std::make_shared<safe::mail_raw_t>();
  verify_pixels = std::string(argv[1]) == "verify";
  const bool paced = std::string(argv[1]) == "paced";
  const int count = std::stoi(argv[2]);
  const std::string path = argv[3];
  check((verify_pixels || paced || std::string(argv[1]) == "serial") && count > 0 && count <= 1200, "arguments");
  check(!std::filesystem::exists(path + ".csv") && !std::filesystem::exists(path + ".h264"), "output exists");
  config::sunshine.min_log_level = 3;
  auto log = logging::init(3, path + ".log");
  check(log && config::video.min_threads == 2 && config::video.sw.sw_preset == "superfast" &&
        config::video.sw.sw_tune == "zerolatency", "unexpected software encoder defaults");
  auto screen = std::make_shared<synthetic_display>();
  screen->width = screen->env_width = w;
  screen->height = screen->env_height = h;
  screen->capture_format = DXGI_FORMAT_B8G8R8A8_UNORM;
  screen->img_info.RowPitch = 9216;
  std::vector<image> pool;
  for (int pos = 0; pos < positions; ++pos) pool.push_back(draw(*screen, pos));
  video::capture_display_t handoff;
  handoff.publish(screen);
  auto images = std::make_shared<video::img_event_t::element_type>();
  video::software.h264[video::encoder_t::PASSED] = true;
  video::software.h264[video::encoder_t::VUI_PARAMETERS] = true;
  const video::config_t cfg {w, h, 60, 6000, 18000, 1, 0, 2, 0, 0, 0, 0};
  auto bus = std::make_shared<safe::mail_raw_t>();
  auto shutdown = bus->event<bool>(mail::shutdown);
  auto idr = bus->event<bool>(mail::idr);
  auto packets = mail::man->queue<video::packet_t>(mail::video_packets);
  idr->raise(true);
  int nr = 1;
  const int total = warmup + count;
  std::vector<instant> sent(total), due(total);
  std::vector<output> frames;
  frames.reserve(total + 32);
  std::atomic<bool> finished {false};
  auto send = [&](int i) {
    auto &img = pool[position(i)];
    check(img.use_count() == 1, "image still in use");
    sent[i] = bench_clock::now();
    img->frame_timestamp = sent[i];
    if (i + 1 == total) finished = true;
    images->raise(img);
  };
  auto receive = [&](instant stamp) {
    const auto timeout = bench_clock::now() + 4s;
    while (bench_clock::now() < timeout) {
      auto p = packets->pop(100ms);
      if (!p) continue;
      const bool match = p->frame_timestamp == stamp;
      frames.push_back({bench_clock::now(), std::move(p)});
      if (match) return;
    }
    check(false, "no packet for last submitted image");
  };
  HANDLE timer = CreateWaitableTimerExW(nullptr, nullptr, CREATE_WAITABLE_TIMER_HIGH_RESOLUTION, TIMER_ALL_ACCESS);
  check(timer, "high resolution timer");
  auto result = platf::capture_e::error;
  std::jthread worker([&] {
    result = video::encode_run(nr, bus, images, cfg, screen, handoff, video::software, nullptr);
  });
  for (int i = 0; i < warmup; ++i) {
    send(i);
    receive(sent[i]);
  }
  std::atomic<bool> drained {false};
  std::jthread consumer;
  if (paced) {
    consumer = std::jthread([&] {
      while (!drained.load()) {
        auto p = packets->pop(100ms);
        if (!p) continue;
        frames.push_back({bench_clock::now(), std::move(p)});
        if (finished.load() && frames.back().packet->frame_timestamp == sent.back()) {
          drained = true;
        }
      }
    });
  }
  const auto cpu_start = cpu_us();
  const auto start = bench_clock::now();
  if (paced) {
    // The encoder consumes its single-slot input independently of this producer.
    for (int i = warmup; i < total; ++i) {
      due[i] = start + std::chrono::nanoseconds(1000000000LL * (i - warmup) / 60);
      auto remaining = us(bench_clock::now(), due[i]);
      if (remaining > 0) {
        LARGE_INTEGER delay;
        delay.QuadPart = -10 * remaining;
        check(SetWaitableTimer(timer, &delay, 0, nullptr, nullptr, FALSE) &&
              WaitForSingleObject(timer, 1000) == WAIT_OBJECT_0, "timer wait");
      }
      send(i);
    }
    const auto limit = bench_clock::now() + 4s;
    while (!drained && bench_clock::now() < limit) std::this_thread::sleep_for(1ms);
    check(drained, "timed out draining paced input");
    consumer.join();
  } else {
    for (int i = warmup; i < total; ++i) {
      send(i);
      receive(sent[i]);
    }
  }
  const auto cpu = cpu_us() - cpu_start;
  shutdown->raise(true);
  images->stop();
  worker.join();
  CloseHandle(timer);
  check(result == platf::capture_e::ok && frames.front().packet->is_idr(), "encoder failed or missing IDR");
  check(mouse_calls == int(frames.size()) && nr == mouse_calls + 1, "packet gap or mouse wrapper absent");
  if (verify_pixels) {
    check(hashes.size() == frames.size(), "missing YUV digest");
    std::ofstream raw(path + ".yuvsha", std::ios::binary);
    for (const auto &digest : hashes) raw.write(reinterpret_cast<const char *>(digest.data()), digest.size());
    raw.close();
    check(bool(raw), "write digests");
  }
  std::ofstream stream(path + ".h264", std::ios::binary), csv(path + ".csv");
  csv << "index,input,submit_us,late_us,receive_us,bytes,idr\n";
  for (auto &[received, p] : frames) {
    int i = -1;
    if (p->frame_timestamp) {
      auto it = std::lower_bound(sent.begin(), sent.end(), *p->frame_timestamp);
      check(it != sent.end() && *it == *p->frame_timestamp, "unmatched packet");
      i = int(it - sent.begin());
    }
    csv << p->frame_index() << ',' << i << ',' << (i < 0 ? 0 : us(start, sent[i])) << ','
        << (paced && i >= warmup ? us(due[i], sent[i]) : 0) << ',' << us(start, received) << ','
        << p->data_size() << ',' << p->is_idr() << '\n';
    stream.write(reinterpret_cast<const char *>(p->data()), p->data_size());
  }
  stream.close();
  csv.close();
  std::ofstream feed(path + ".feed");
  for (int i = warmup; i < total; ++i) feed << us(start, sent[i]) << '\n';
  feed.close();
  std::ofstream meta(path + ".txt");
  meta << warmup << ' ' << count << ' ' << cpu << ' ' << us(start, frames.back().received) << '\n';
  meta.close();
  check(meta && stream && csv && feed, "write output");
  return 0;
}
