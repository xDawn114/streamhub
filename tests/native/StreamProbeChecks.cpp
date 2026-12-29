#include "src/streamhub_probe_cache.h"
#include <chrono>
#include <iostream>
#include <stdexcept>
#include <thread>

using namespace std::chrono_literals;
using gate = streamhub::probe_cache_gate;
using action = gate::action;

int main() {
  const gate::clock::time_point t {100s};
  const std::string target = "gpu:driver:target:2560:1600:sdr:hevc-auto";
  int checks = 0;
  auto check = [&](bool ok, const char *label) {
    if (!ok) throw std::runtime_error(label);
    ++checks;
  };
  gate cache;
  check(!cache.begin_stream(t), "no sample before validation");
  cache.remember(target, t);
  check(cache.decide(target, false, t + 14min) == action::reuse, "normal cache");
  check(cache.decide(target, true, t + 14min) == action::platform, "platform change always rechecks");
  check(cache.decide(target, false, t + 15min) == action::expired, "mere lookups never refresh");
  check(cache.decide(target, true, t + 15min) == action::both, "simultaneous causes");
  check(!cache.begin_stream(t + 15min), "cannot issue from expired probe");
  check(!cache.begin_stream(t - 1s), "backwards clock");
  auto ticket = cache.begin_stream(t + 13min);
  check(ticket != 0, "valid ticket");
  cache.observe_idr(ticket, 2, 2, 512, t + 13min);
  cache.observe_idr(ticket, 1, 2, 512, t + 13min);
  cache.observe_idr(ticket, 1, 1, 0, t + 13min);
  cache.observe_idr(0, 1, 1, 512, t + 13min);
  check(cache.decide(target, false, t + 16min) == action::expired, "empty, unrelated, late and synthetic frames do not qualify");
  std::thread encoder([&] { cache.observe_idr(ticket, 1, 1, 512, t + 13min); });
  encoder.join();
  check(cache.decide(target, false, t + 14min) == action::reuse, "ordinary TTL takes precedence");
  check(cache.decide(target, false, t + 16min) == action::live, "trial 6 timeline");
  check(cache.decide(target, true, t + 16min) == action::both, "fresh IDR cannot override DXGI invalidation");
  check(cache.decide("", false, t + 16min) == action::full, "unknown output");
  check(cache.decide(target + ":new", false, t + 16min) == action::full, "different driver, target or mode");
  check(cache.decide(target, false, t + 28min) == action::expired, "sample also expires at fifteen minutes");
  check(!cache.begin_stream(t + 28min), "no silent renewal");
  check(cache.begin_stream(t + 16min) != 0, "a proven stream can produce a new sample");
  cache.invalidate();
  cache.observe_idr(ticket, 1, 1, 512, t + 17min);
  check(cache.decide(target, false, t + 17min) == action::full, "failed encoder cannot be resurrected");
  cache.remember(target, t + 18min);
  cache.observe_idr(ticket, 1, 1, 512, t + 19min);
  check(cache.decide(target, false, t + 33min) == action::expired, "stale generation on same target");
  ticket = cache.begin_stream(t + 32min);
  cache.observe_idr(ticket, 1, 1, 512, t + 33min);
  check(cache.decide(target, false, t + 34min) == action::expired, "late packet cannot revive expired validation");
  cache.remember("", t + 35min);
  check(!cache.begin_stream(t + 35min), "no fingerprint");
  std::cout << checks << " live stream probe checks passed.\n";
}
