#include <algorithm>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <functional>
#include <iostream>
#include <memory>
#include <mutex>
#include <optional>
#include <stdexcept>
#include <string>
#include <thread>
#include <vector>
using namespace std::literals;

namespace config {
  struct video_t { std::string output_name; } video;
}
namespace display_device {
  std::string mapped;
  struct device_t { bool m_info; };
  std::vector<device_t> devices;
  auto enumerate_devices() { return devices; }
  std::string map_output_name(const std::string &) { return mapped; }
}
namespace streamhub {
  template<class F> auto measured(const char *, F action) { return action(); }
}
namespace platf {
  int enumerations = 0;
  bool needs_encoder_reenumeration() { ++enumerations; return true; }
  enum class mem_type_e { test, dxgi, system };
  constexpr int DXGI_FORMAT_UNKNOWN = 0, DXGI_FORMAT_B8G8R8A8_UNORM = 1, DXGI_FORMAT_B8G8R8X8_UNORM = 2;
  constexpr int IID_IDXGIOutput6 = 6, DXGI_COLOR_SPACE_RGB_FULL_G22_NONE_P709 = 0;
  struct DXGI_OUTPUT_DESC1 { int ColorSpace = 0; };
  struct DXGI_OUTDUPL_DESC {
    struct { int Format = DXGI_FORMAT_B8G8R8A8_UNORM, Width = 1920, Height = 1080; } ModeDesc;
    int Rotation = 0;
  };
  struct display_t { virtual ~display_t() = default; };
  namespace dxgi {
    struct DXGI_OUTPUT_DESC {
      bool AttachedToDesktop = true;
      std::string DeviceName = "secondary";
      int Rotation = 0;
      struct { int left = 200, top = -10, right = 2120, bottom = 1070; } DesktopCoordinates;
    };
    struct session_t {
      DXGI_OUTDUPL_DESC desc;
      void GetDesc(DXGI_OUTDUPL_DESC *out) { *out = desc; }
    };
    struct duplication_t {
      std::unique_ptr<session_t> dup;
      bool has_frame = false;
    };
    struct display_base_t : display_t {
      int display_rotation = 0, width = 1920, height = 1080;
      int width_before_rotation = width, height_before_rotation = height, capture_format = DXGI_FORMAT_UNKNOWN;
      std::unique_ptr<int> context = std::make_unique<int>(42);
    };
    struct display_ddup_vram_t : display_base_t {
      duplication_t dup {std::make_unique<session_t>()};
      bool current = true;
      int removed = 0, status = 0, query = 0, color_status = 0;
      DXGI_OUTPUT_DESC1 color;
      DXGI_OUTPUT_DESC desc;
      display_ddup_vram_t *factory = this, *device = this, *output = this;
      bool IsCurrent() { return current; }
      int GetDeviceRemovedReason() { return removed; }
      int GetDesc(DXGI_OUTPUT_DESC *out) { *out = desc; return status; }
      int QueryInterface(int, void **out) { *out = this; return query; }
      int GetDesc1(DXGI_OUTPUT_DESC1 *out) { *out = color; return color_status; }
    };
    using output6_t = display_ddup_vram_t *;
    struct display_ram_t : display_base_t {
      explicit display_ram_t(display_base_t &&base): display_base_t(std::move(base)) {}
    };
    struct display_ddup_ram_t : display_ram_t {
      explicit display_ddup_ram_t(display_ddup_vram_t &&probe);
      duplication_t dup;
    };
  }
  using dxgi::DXGI_OUTPUT_DESC;
  namespace utf_utils { std::string to_utf8(std::string name) { return name; } }
  constexpr int S_OK = 0;
  bool FAILED(int status) { return status < 0; }
#include "production_transfer.inc"
#include "production_current.inc"
  std::vector<std::string> enumerated;
  bool backend_busy = false;
  std::function<void()> during_enumeration;
  std::vector<std::string> display_names(mem_type_e) {
    if (during_enumeration) during_enumeration();
    return enumerated;
  }
}
struct log_sink {
  template<class T> log_sink &operator<<(const T &) { return *this; }
};
#define BOOST_LOG(level) log_sink{}
#include "production_window.inc"
;
#include "production_handoff.inc"
;
#include "production_refresh.inc"

std::vector<std::string> capture_attempts;
struct config_t {
  int dynamicRange;
  config_t(int range): dynamicRange(range) {}
};
namespace platf {
std::shared_ptr<display_t> display(const mem_type_e &type, const std::string &name, const config_t &) {
  capture_attempts.push_back(name);
  if (backend_busy) return {};
  if ((name.empty() && !enumerated.empty()) ||
      std::find(enumerated.begin(), enumerated.end(), name) != enumerated.end()) {
    if (type == mem_type_e::dxgi) return std::make_shared<dxgi::display_ddup_vram_t>();
    return std::make_shared<display_t>();
  }
  return {};
}
}
#include "production_reset.inc"
struct formats_t { platf::mem_type_e dev_type = platf::mem_type_e::test; } formats;
struct encoder_t { formats_t *platform_formats = &formats; };
struct probe_t {
  std::string output_name = "secondary";
  std::shared_ptr<platf::display_t> disp;
  int probe_dynamic_range = -1;
  void select(int range = 0, platf::mem_type_e type = platf::mem_type_e::dxgi) {
    formats_t format {type};
    encoder_t encoder {&format};
#include "production_reuse.inc"
    probe_display(config_t {range});
  }
};
struct shutdown_t { bool stopped = false; bool peek() { return stopped; } };
struct context_t { int config = 0; std::shared_ptr<shutdown_t> shutdown_event; };
enum class encode_e { ok, error };
namespace streamhub {
  enum class first_frame_phase { first_capture_available };
}
namespace stream {
  void first_frame_mark(std::vector<int> *marks, streamhub::first_frame_phase phase, int frame_nr) {
    if (phase == streamhub::first_frame_phase::first_capture_available) marks->push_back(frame_nr);
  }
}
bool desktop_ready(int capture_format) {
  constexpr int DXGI_FORMAT_UNKNOWN = 0;
#include "production_desktop.inc"
}
struct frame_source_t {
  struct image_t { std::optional<int> frame_timestamp; } image;
  std::vector<int> capture_marks;
  int polls = 0, conversions = 0;
  bool available = false, fail = false, submitted = false;
  bool running() const { return true; }
  bool peek() const { return available; }
  image_t *pop(std::chrono::milliseconds) { ++polls; return available ? &image : nullptr; }
  bool convert(image_t &) { ++conversions; return fail; }
  encode_e step(bool first_frame, bool requested_idr_frame, int frame_nr = 1) {
    auto images = this, session = this;
    auto channel_data = &capture_marks;
    auto max_frametime = 30ms;
    std::optional<std::chrono::steady_clock::time_point> picked;
    std::optional<int> frame_timestamp;
    // One iteration: continue means the encoder must still wait for input.
    do {
#include "production_image.inc"
      submitted = true;
    } while (false);
    return encode_e::ok;
  }
};
struct worker_t {
  capture_display_t handoff;
  encoder_t encoder, *encoder_p = &encoder;
  shutdown_t stop;
  std::shared_ptr<platf::display_t> active = std::make_shared<platf::display_t>();
  int calls = 0, polls = 0;
  bool streamhub_encode_failed = false;

  bool running() {
    if (++polls > 6) throw std::runtime_error("worker did not exit");
    if (handoff.reinitializing()) {
      if (active.use_count() != 1) throw std::runtime_error("old output still held");
      active = std::make_shared<platf::display_t>();
      handoff.publish(active);
    }
    return true;
  }

  void run(encode_e result, bool retire = false) {
    handoff.publish(active);
    auto shutdown_event = &stop;
    auto ref = this, images = this;
    int frame_nr = 1, mail = 0, config = 0, channel_data = 0, startup = 0;
    auto encode_run = [&](int, int, worker_t *, int, const auto &display, const auto &, const auto &, int, int) {
      if (display != active) throw std::runtime_error("wrong output");
      if (++calls == 1 && retire) handoff.withdraw();
      else if (result == encode_e::ok) stop.stopped = true;
      return result;
    };
#include "production_worker.inc"
  }
};
struct event_t {
  std::optional<int> requested;
  bool peek() { return requested.has_value(); }
  std::optional<int> pop() { auto value = requested; requested.reset(); return value; }
};
struct queue_t {
  int polls = 0, limit = 2;
  std::shared_ptr<shutdown_t> shutdown = std::make_shared<shutdown_t>();
  std::function<void(int)> tick;
  std::vector<std::string> cached = {"primary", "secondary"};
  int index = 1;
  bool running() { ++polls; if (tick) tick(polls); return polls <= limit; }
};
bool recreate_async(queue_t &queue, event_t &event) {
  const encoder_t encoder;
  auto capture_ctx_queue = &queue;
  auto switch_display_event = &event;
  std::vector<context_t> capture_ctxs(1);
  auto display_names = queue.cached;
  int display_p = queue.index;
  std::shared_ptr<platf::display_t> disp;
#include "production_async_loop.inc"
  return bool(disp);
}
bool recreate_sync(queue_t &encode_session_ctx_queue, event_t &event) {
  const encoder_t encoder;
  auto switch_display_event = &event;
  std::vector<std::unique_ptr<context_t>> synced_session_ctxs;
  synced_session_ctxs.push_back(std::make_unique<context_t>());
  synced_session_ctxs.front()->shutdown_event = encode_session_ctx_queue.shutdown;
  auto display_names = encode_session_ctx_queue.cached;
  int display_p = encode_session_ctx_queue.index;
  std::shared_ptr<platf::display_t> disp;
#include "production_sync_loop.inc"
  return bool(disp);
}
namespace dxgi {
  struct output_t { bool AttachedToDesktop; bool supported; int probes = 0; };
  bool test_dxgi_duplication(int, output_t &output, bool) {
    ++output.probes;
    return output.supported;
  }
  bool enumerate(output_t &output) {
    int adapter = 0;
    auto &desc = output;
#include "production_dxgi_enumerate.inc"
  }
  bool open_selected(output_t &output_tmp) {
    int adapter_tmp = 0;
    auto &desc = output_tmp;
#include "production_dxgi_open.inc"
  }
}
namespace video {
  static std::atomic_bool streamhub_probe_failed {false};
  int next_result = 0;
  std::vector<encoder_t> encoders;
#include "production_allow.inc"
  int probe_encoders_impl() {
#include "production_probe_gate.inc"
    return next_result;
  }
#include "production_probe.inc"
#include "production_probe_state.inc"
}
void require(bool result, const std::string &message) {
  if (!result) throw std::runtime_error(message);
}
int main() {
  int passed = 0, failed = 0;
  auto check = [&](const char *name, auto body) {
    config::video.output_name = "secondary-guid";
    display_device::mapped = "secondary";
    display_device::devices = {{true}, {true}};
    platf::enumerations = 0;
    video::next_result = 0;
    platf::enumerated = {"primary", "secondary"};
    platf::during_enumeration = {};
    platf::backend_busy = false;
    capture_attempts.clear();
    try { body(); ++passed; std::cout << "PASS " << name << '\n'; }
    catch (const std::exception &e) { ++failed; std::cout << "FAIL " << name << ": " << e.what() << '\n'; }
  };
  check("window-fresh-timing-and-idr", [] {
    const auto start = frame_window_t::instant {};
    frame_window_t window {start, 7};
    window.record(17, start, start + 3ms, start + 8ms, start + 12ms, start + 19ms, true);
    require(window.fresh == 1 && !window.repeated && !window.idr_reuse, "new IDR counted as reuse");
    require(window.wait.total == 3000 && window.convert.total == 5000 && window.encode.total == 7000, "phase boundaries");
  });
  check("window-timeout-idr-and-reset", [] {
    const auto start = frame_window_t::instant {};
    frame_window_t window {start, 15};
    window.record(19, start, {}, start + 33ms, start + 33ms, start + 37ms, false);
    window.record(20, start + 38ms, {}, start + 38ms, start + 38ms, start + 140ms, true);
    require(!window.fresh && window.repeated == 1 && window.idr_reuse == 1, "incorrect reuse");
    require(window.wait.longest == 33000 && !window.convert.total && window.encode.total == 106000 &&
            window.encode.longest == 102000, "repeat timings");
    require(window.last_frame == 20, "last submitted frame missing");
    window.report(start + 2s, 16);
    require(window.start == start + 2s && window.initial_captures == 16 && !window.repeated && !window.idr_reuse &&
            !window.encode.longest && !window.wait.total, "windows overlap");
    window.report(start + 3s, 17);
    require(!window.last_frame && window.start == start + 2s && window.initial_captures == 16, "empty tail changed window");
  });
  check("first-idr-waits-for-desktop", [] {
    frame_source_t src;
    src.step(true, true);
    require(src.polls == 1 && !src.submitted, "initial IDR encoded without an image");
    require(src.capture_marks.empty(), "empty queue marked a capture");
  });
  check("reopened-encoder-does-not-repeat-blank", [] {
    frame_source_t src;
    src.step(true, false, 24);
    require(!src.submitted, "reinitialization reused placeholder");
    require(src.capture_marks.empty(), "reopened encoder marked an empty queue");
    src.available = true;
    src.image.frame_timestamp = 42;
    src.step(true, false, 24);
    require(src.capture_marks == std::vector<int>{24}, "reopened encoder lost the first capture index");
  });
  check("captured-image-can-lack-timestamp", [] {
    frame_source_t src;
    src.available = true;
    src.step(true, true);
    require(src.submitted && src.conversions == 1, "optional timestamp blocked first image");
    require(src.capture_marks == std::vector<int>{1}, "untimestamped first image was not marked exactly once");
  });
  check("later-timestamped-image-does-not-mark-first-capture", [] {
    frame_source_t src;
    src.available = true;
    src.step(true, false);
    src.image.frame_timestamp = 42;
    src.step(false, false, 2);
    require(src.conversions == 2 && src.capture_marks == std::vector<int>{1}, "later image changed first capture marks");
  });
  check("first-image-conversion-failure", [] {
    frame_source_t src;
    src.available = src.fail = true;
    require(src.step(true, false) == encode_e::error && !src.submitted, "bad input submitted");
    require(src.capture_marks == std::vector<int>{1}, "capture was not marked before failed conversion");
  });
  check("idle-encoder-repeats-valid-image", [] {
    frame_source_t src;
    src.step(false, false, 2);
    require(src.polls == 1 && src.submitted && !src.conversions, "lost minimum-FPS update");
  });
  check("established-idr-does-not-block", [] {
    frame_source_t src;
    src.step(false, true, 2);
    require(!src.polls && src.submitted, "delayed on-demand IDR");
  });
  check("dxgi-ignores-cursor-until-desktop", [] {
    require(!desktop_ready(0) && desktop_ready(87), "cursor-only update became a desktop frame");
  });
  check("encoder-failure-stops-and-invalidates-probe", [] {
    worker_t worker;
    worker.run(encode_e::error);
    require(worker.calls == 1 && worker.streamhub_encode_failed, "failed encoder was reused");
  });
  check("encoder-normal-stop-preserves-probe", [] {
    worker_t worker;
    worker.run(encode_e::ok);
    require(worker.calls == 1 && !worker.streamhub_encode_failed, "normal stop invalidated probe");
  });
  check("encoder-restarts-on-replacement-only", [] {
    worker_t worker;
    worker.run(encode_e::ok, true);
    require(worker.calls == 2 && !worker.streamhub_encode_failed, "replacement did not resume");
  });
  check("encoder-error-during-retirement-tries-replacement-once", [] {
    worker_t worker;
    worker.run(encode_e::error, true);
    require(worker.calls == 2 && worker.streamhub_encode_failed, "wrong number of attempts on replacement");
  });
  check("handoff-withdraw-before-draining", [] {
    capture_display_t handoff;
    auto old = std::make_shared<platf::display_t>();
    handoff.publish(old);
    auto encoding = handoff.acquire();
    handoff.withdraw();
    require(encoding == old && handoff.reinitializing() && !handoff.acquire(), "reacquired retiring output");
    encoding.reset();
    require(old.use_count() == 1, "handoff kept retired output alive");
    auto replacement = std::make_shared<platf::display_t>();
    handoff.publish(replacement);
    require(!handoff.reinitializing() && handoff.acquire() == replacement, "replacement was not published");
  });
  check("handoff-missing-target-observes-shutdown", [] {
    capture_display_t handoff;
    auto start = std::chrono::steady_clock::now();
    require(!handoff.acquire(), "empty handoff supplied a display");
    auto delay = std::chrono::steady_clock::now() - start;
    require(delay >= 10ms && delay < 500ms, "missing target spun or would stall shutdown");
  });
  check("handoff-all-encoders-get-the-same-display", [] {
    capture_display_t handoff;
    auto display = std::make_shared<platf::display_t>();
    std::atomic_int waiting {0}, received {0};
    std::vector<std::thread> workers;
    for (int i = 0; i < 4; ++i) workers.emplace_back([&] {
      ++waiting;
      for (int retry = 0; retry < 10; ++retry) {
        if (auto current = handoff.acquire()) {
          if (current == display) ++received;
          return;
        }
      }
    });
    while (waiting != 4) std::this_thread::yield();
    handoff.publish(display);
    for (auto &worker : workers) worker.join();
    require(received == 4, "display notification lost or consumed");
  });
  check("probe-shares-only-compatible-captures", [] {
    probe_t probe;
    for (int i = 0; i < 4; ++i) probe.select();
    require(probe.disp && capture_attempts.size() == 1, "hardware probe duplicated the same output");
    probe.select(1);
    probe.select(0);
    probe.select(0, platf::mem_type_e::test);
    probe.select();
    require(probe.disp && capture_attempts.size() == 5, "color or memory transition retained old capture");
  });
  check("probe-lost-mapping-will-not-reopen", [] {
    probe_t probe; probe.select();
    display_device::mapped = "primary";
    probe.select();
    require(!probe.disp && capture_attempts.size() == 1, "target changed during encoder search");
  });
  check("probe-automatic-never-shares-between-encoders", [] {
    config::video.output_name.clear(); display_device::mapped.clear();
    probe_t probe; probe.output_name.clear();
    probe.select(); probe.select();
    require(probe.disp && capture_attempts.size() == 2, "changed automatic output selection");
  });
  auto must_reopen = [&](const char *name, auto invalidate) {
    check(name, [&] {
      probe_t probe; probe.select();
      auto &old = dynamic_cast<platf::dxgi::display_ddup_vram_t &>(*probe.disp);
      invalidate(old);
      std::weak_ptr<platf::display_t> released = probe.disp;
      probe.select();
      require(released.expired() && probe.disp && capture_attempts.size() == 2, "retained invalid capture");
    });
  };
  must_reopen("probe-stale-factory", [](auto &d) { d.current = false; });
  must_reopen("probe-removed-device", [](auto &d) { d.removed = -1; });
  must_reopen("probe-desc-error", [](auto &d) { d.status = -1; });
  must_reopen("probe-detached", [](auto &d) { d.desc.AttachedToDesktop = false; });
  must_reopen("probe-renumbered", [](auto &d) { d.desc.DeviceName = "primary"; });
  must_reopen("probe-rotated", [](auto &d) { d.desc.Rotation = 2; });
  must_reopen("probe-resized-width", [](auto &d) { d.desc.DesktopCoordinates.right--; });
  must_reopen("probe-resized-height", [](auto &d) { d.desc.DesktopCoordinates.top++; });
  using video_memory = platf::dxgi::display_ddup_vram_t;
  using system_memory = platf::dxgi::display_ddup_ram_t;
  constexpr auto software = platf::mem_type_e::system;
  for (int format : {platf::DXGI_FORMAT_B8G8R8A8_UNORM, platf::DXGI_FORMAT_B8G8R8X8_UNORM}) {
    check(format == platf::DXGI_FORMAT_B8G8R8A8_UNORM ? "transfer-bgra" : "transfer-bgrx", [&] {
      probe_t probe; probe.select();
      auto &old = dynamic_cast<video_memory &>(*probe.disp);
      auto *session = old.dup.dup.get();
      auto *context = old.context.get();
      session->desc.ModeDesc.Format = format;
      std::weak_ptr<platf::display_t> prior = probe.disp;
      probe.select(0, software);
      auto &ram = dynamic_cast<system_memory &>(*probe.disp);
      require(prior.expired() && ram.context.get() == context && ram.dup.dup.get() == session &&
              !ram.dup.has_frame && capture_attempts.size() == 1, "lost session or copied ownership");
      prior = probe.disp;
      probe.select();
      require(prior.expired() && dynamic_cast<video_memory *>(probe.disp.get()) && capture_attempts.size() == 2,
              "RAM backend passed to hardware");
    });
  }
  auto reject_transfer = [&](const char *name, auto invalidate) {
    check(name, [&] {
      probe_t probe; probe.select();
      invalidate(dynamic_cast<video_memory &>(*probe.disp));
      std::weak_ptr<platf::display_t> prior = probe.disp;
      probe.select(0, software);
      require(prior.expired() && probe.disp && capture_attempts.size() == 2, "unsafe session transfer");
    });
  };
  reject_transfer("transfer-format", [](auto &d) { d.dup.dup->desc.ModeDesc.Format = 3; });
  reject_transfer("transfer-width", [](auto &d) { d.dup.dup->desc.ModeDesc.Width++; });
  reject_transfer("transfer-height", [](auto &d) { d.dup.dup->desc.ModeDesc.Height++; });
  reject_transfer("transfer-rotation", [](auto &d) { d.dup.dup->desc.Rotation++; });
  reject_transfer("transfer-no-output6", [](auto &d) { d.query = -1; });
  reject_transfer("transfer-no-color", [](auto &d) { d.color_status = -1; });
  reject_transfer("transfer-wide-color", [](auto &d) { d.color.ColorSpace = 1; });
  reject_transfer("transfer-missing-session", [](auto &d) { d.dup.dup.reset(); });
  reject_transfer("transfer-held-frame", [](auto &d) { d.dup.has_frame = true; });
  reject_transfer("transfer-after-capture", [](auto &d) { d.capture_format = 1; });
  reject_transfer("transfer-device-lost", [](auto &d) { d.removed = -1; });
  reject_transfer("transfer-detached", [](auto &d) { d.desc.AttachedToDesktop = false; });
  check("transfer-shared-owner", [&] {
    probe_t probe; probe.select();
    auto other = std::dynamic_pointer_cast<video_memory>(probe.disp);
    probe.select(0, software);
    require(other->context && other->dup.dup && probe.disp && capture_attempts.size() == 2, "stole shared resources");
  });
  check("transfer-mapping-lost", [&] {
    probe_t probe; probe.select();
    display_device::mapped = "primary";
    probe.select(0, software);
    require(!probe.disp && capture_attempts.size() == 1, "followed remapped target");
  });
  check("transfer-hdr-to-sdr", [&] {
    probe_t probe; probe.select(1); probe.select(0, software);
    require(probe.disp && capture_attempts.size() == 2, "transferred HDR probe to SDR");
  });
  check("transfer-automatic", [&] {
    config::video.output_name.clear(); display_device::mapped.clear();
    probe_t probe; probe.output_name.clear(); probe.select(); probe.select(0, software);
    require(probe.disp && capture_attempts.size() == 2, "transferred automatic display");
  });
  check("transfer-other-backend", [&] {
    probe_t probe; probe.select(0, platf::mem_type_e::test); probe.select(0, software);
    require(probe.disp && capture_attempts.size() == 2, "transferred non-DD backend");
  });
  check("missing-target-does-not-probe-sole-primary", [] {
    display_device::devices = {{true}, {false}};
    display_device::mapped.clear();
    auto result = video::probe_encoders();
    require(!platf::enumerations, "primary still triggers DXGI probe for missing configured target");
    require(result != 0 && video::encoder_probe_state() == "failed"sv, "probe published success without target");
    display_device::devices.back().m_info = true;
    display_device::mapped = "secondary";
    require(video::probe_encoders() == 0 && video::encoder_probe_state() == "ready"sv && platf::enumerations == 1,
            "reattached target did not recover");
  });
  check("missing-target-and-no-enumeration-data", [] {
    display_device::devices.clear();
    display_device::mapped.clear();
    require(video::probe_encoders() != 0 && !platf::enumerations, "unmapped output reached DXGI");
  });
  check("automatic-probe-preserves-existing-active-output-policy", [] {
    config::video.output_name.clear();
    display_device::mapped.clear();
    display_device::devices = {{true}};
    require(video::probe_encoders() == 0 && platf::enumerations == 1, "blocked automatic output");
    display_device::devices = {{false}};
    require(video::probe_encoders() != 0 && platf::enumerations == 1, "probed all-inactive outputs");
    display_device::devices.clear();
    require(video::probe_encoders() == 0 && platf::enumerations == 2, "automatic discovery no longer works without enumeration data");
  });
  check("probe-state-follows-failure-and-recovery", [] {
    for (int result : {-1, 0, 0, -1, 0}) {
      video::next_result = result;
      require(video::probe_encoders() == result, "probe result changed");
      require(video::encoder_probe_state() == (result ? "failed"sv : "ready"sv), "stale probe status");
    }
  });
  check("pinned-enumeration-does-not-duplicate-either-output", [] {
    dxgi::output_t primary{true, true}, secondary{true, true};
    require(dxgi::enumerate(primary) && dxgi::enumerate(secondary) && primary.probes == 0 && secondary.probes == 0,
            "enumeration created temporary desktop duplication");
  });
  check("pinned-open-does-not-duplicate-before-real-backend", [] {
    dxgi::output_t target{true, true};
    require(dxgi::open_selected(target) && target.probes == 0, "opened a temporary capture before real capture");
  });
  check("pinned-backend-not-gated-on-legacy-duplication", [] {
    dxgi::output_t target{true, false};
    require(dxgi::enumerate(target) && dxgi::open_selected(target) && target.probes == 0, "legacy test vetoed real backend");
  });
  check("disconnected-output-not-probed", [] {
    dxgi::output_t output{false, true};
    require(!dxgi::enumerate(output) && !dxgi::open_selected(output) && output.probes == 0, "detached output was probed");
  });
  check("automatic-selection-retains-duplication-check", [] {
    config::video.output_name.clear();
    dxgi::output_t blocked{true, false}, supported{true, true};
    require(!dxgi::enumerate(blocked) && !dxgi::open_selected(blocked) && blocked.probes == 2 &&
            dxgi::enumerate(supported) && dxgi::open_selected(supported) && supported.probes == 2,
            "automatic output screening changed");
  });
  check("explicit-secondary-initial", [] {
    std::vector<std::string> names; int index = -1;
    require(refresh_displays(platf::mem_type_e::test, names, index) && names.at(index) == "secondary", "wrong initial target");
  });
  check("explicit-secondary-removed", [] {
    std::vector<std::string> names = {"primary", "secondary"}; int index = 1;
    platf::enumerated = {"primary"};
    require(!refresh_displays(platf::mem_type_e::test, names, index) && index == -1, "removed target selected primary");
  });
  check("empty-mapping-does-not-select-primary", [] {
    display_device::mapped.clear();
    std::vector<std::string> names; int index = -1;
    require(!refresh_displays(platf::mem_type_e::test, names, index) && index == -1, "empty mapping selected output");
  });
  check("explicit-no-displays", [] {
    platf::enumerated.clear();
    std::vector<std::string> names = {"primary", "secondary"}; int index = 1;
    require(!refresh_displays(platf::mem_type_e::test, names, index) && index == -1, "stale display list was restored");
  });
  check("explicit-enumeration-order-changes", [] {
    platf::enumerated = {"secondary", "primary"};
    std::vector<std::string> names = {"primary", "secondary"}; int index = 1;
    require(refresh_displays(platf::mem_type_e::test, names, index) && index == 0, "target did not follow enumeration order");
  });
  check("explicit-target-overrides-previous-primary", [] {
    std::vector<std::string> names = {"primary", "secondary"}; int index = 0;
    require(refresh_displays(platf::mem_type_e::test, names, index) && names.at(index) == "secondary", "previous primary overrode explicit target");
  });
  check("explicit-target-returns", [] {
    std::vector<std::string> names = {"primary"}; int index = -1;
    require(refresh_displays(platf::mem_type_e::test, names, index) && names.at(index) == "secondary", "target not recovered");
  });
  check("automatic-removed-target-keeps-fallback", [] {
    config::video.output_name.clear(); display_device::mapped.clear(); platf::enumerated = {"primary"};
    std::vector<std::string> names = {"primary", "secondary"}; int index = 1;
    require(refresh_displays(platf::mem_type_e::test, names, index) && names.at(index) == "primary", "automatic fallback changed");
  });
  check("automatic-empty-enumeration-keeps-old-list", [] {
    config::video.output_name.clear(); display_device::mapped.clear(); platf::enumerated.clear();
    std::vector<std::string> names = {"primary", "secondary"}; int index = 1;
    require(refresh_displays(platf::mem_type_e::test, names, index) && names.at(index) == "secondary", "automatic retry behavior changed");
  });
  check("automatic-no-initial-displays-keeps-backend-default", [] {
    config::video.output_name.clear(); display_device::mapped.clear(); platf::enumerated.clear();
    std::vector<std::string> names; int index = -1;
    require(refresh_displays(platf::mem_type_e::test, names, index) && index == 0 && names.size() == 1 && names[0].empty(), "default backend selection changed");
  });
  check("explicit-unmapped-probe-does-not-select-primary", [] {
    display_device::mapped.clear();
    auto display = std::make_shared<platf::display_t>();
    reset_display(display, platf::mem_type_e::test, "", 0);
    require(!display && capture_attempts.empty(), "encoder probe captured default output");
  });
  check("explicit-mapped-probe-keeps-selected-output", [] {
    std::shared_ptr<platf::display_t> display;
    reset_display(display, platf::mem_type_e::test, "secondary", 0);
    require(display && capture_attempts == std::vector<std::string>{"secondary"}, "mapped probe changed");
  });
  check("automatic-unmapped-probe-keeps-platform-default", [] {
    config::video.output_name.clear(); display_device::mapped.clear();
    std::shared_ptr<platf::display_t> display;
    reset_display(display, platf::mem_type_e::test, "", 0);
    require(display && capture_attempts == std::vector<std::string>{""}, "automatic probe changed");
  });
  check("mapping-lost-during-enumeration", [] {
    platf::during_enumeration = [] { display_device::mapped.clear(); };
    std::vector<std::string> names; int index = -1;
    require(!refresh_displays(platf::mem_type_e::test, names, index) && index == -1, "stale name survived enumeration");
  });
  check("stale-probe-name-never-opens-another-output", [] {
    display_device::mapped = "renumbered";
    std::shared_ptr<platf::display_t> display;
    reset_display(display, platf::mem_type_e::test, "secondary", 0);
    require(!display && capture_attempts.empty(), "opened a reused output name");
  });
  check("sync-shutdown-during-missing-target", [] {
    platf::enumerated = {"primary"}; queue_t queue; event_t event;
    queue.limit = 5;
    queue.tick = [&](int poll) { if (poll == 2) queue.shutdown->stopped = true; };
    require(!recreate_sync(queue, event) && capture_attempts.empty() && queue.polls == 2, "shutdown blocked behind re-enumeration");
  });
  for (bool synchronous : {false, true}) {
    const std::string prefix = synchronous ? "sync-" : "async-";
    auto run = synchronous ? recreate_sync : recreate_async;
    check((prefix + "permanently-missing-target-exits").c_str(), [&] {
      platf::enumerated = {"primary"}; queue_t queue; event_t event; queue.limit = 14;
      require(!run(queue, event) && capture_attempts.empty() && queue.polls <= 11, "waited for external queue stop");
    });
    check((prefix + "pinned-backend-failure-exits").c_str(), [&] {
      platf::backend_busy = true; queue_t queue; event_t event; queue.limit = 14;
      require(!run(queue, event) && queue.polls <= 11 && !capture_attempts.empty() &&
              std::all_of(capture_attempts.begin(), capture_attempts.end(), [](const auto &name) { return name == "secondary"; }),
              "backend failure loop did not end safely");
    });
    check((prefix + "missing-target-stops-without-primary-capture").c_str(), [&] {
      platf::enumerated = {"primary"}; queue_t queue; event_t event;
      require(!run(queue, event) && capture_attempts.empty() && queue.polls == 3, "stop or no-primary guarantee failed");
    });
    check((prefix + "target-recovers-after-one-retry").c_str(), [&] {
      platf::enumerated = {"primary"}; queue_t queue; event_t event;
      queue.tick = [](int poll) { if (poll == 2) platf::enumerated = {"secondary", "primary"}; };
      require(run(queue, event) && capture_attempts == std::vector<std::string>{"secondary"}, "recovery captured wrong output");
    });
    check((prefix + "switch-cannot-override-explicit-target").c_str(), [&] {
      queue_t queue; event_t event; event.requested = 0;
      require(run(queue, event) && !event.peek() && capture_attempts == std::vector<std::string>{"secondary"}, "switch bypassed explicit target");
    });
    check((prefix + "automatic-switch-still-works").c_str(), [&] {
      config::video.output_name.clear(); display_device::mapped.clear();
      queue_t queue; event_t event; event.requested = 0;
      require(run(queue, event) && !event.peek() && capture_attempts == std::vector<std::string>{"primary"}, "automatic switch changed");
    });
  }
  std::cout << "RESULT passed=" << passed << " failed=" << failed << '\n';
  return failed ? 1 : 0;
}
