#include "src/RtspLaunchWindow.h"
#include <cassert>
#include <iostream>

using namespace std::chrono_literals;
using rtsp_stream::launch_window_t;

int main() {
  const auto start = launch_window_t::clock::time_point {};
  launch_window_t slow {start, 10s};
  assert(slow.deadline == start + 10s);
  slow.setup("unknown", start + 1s);
  assert(slow.setup_stage == 0 && slow.deadline == start + 10s);

  // Shift the receiver's port timestamps by 1s for the HTTPS reply in flight.
  slow.setup("audio", start + 5656ms);
  assert(slow.deadline == start + 15656ms);
  slow.setup("video", start + 8029ms);
  assert(slow.deadline == start + 18029ms);
  slow.setup("video", start + 11s);
  slow.setup("audio", start + 11500ms);
  assert(slow.deadline == start + 18029ms);
  slow.setup("control", start + 11826ms);
  assert(slow.setup_stage == 3 && slow.deadline == start + 20s);
  assert(start + 13677ms < slow.deadline);
  slow.setup("control", start + 19s);
  assert(slow.deadline == start + 20s);

  launch_window_t idle {start, 10s};
  idle.setup("audio", start + 10s);
  idle.setup("video", start + 11s);
  assert(idle.setup_stage == 0 && idle.deadline == start + 10s);

  launch_window_t partial {start, 10s};
  partial.setup("audio", start + 100ms);
  partial.setup("video", start + 10101ms);
  assert(partial.setup_stage == 1 && partial.deadline == start + 10100ms);
  for (auto budget : {1s, 9s, 11s, 20s, 60s}) {
    launch_window_t custom {start, budget};
    custom.setup("audio", start + 100ms);
    assert(custom.deadline == start + budget);
  }
  std::cout << "RTSP launch: idle, slow, repeat, expired, cap, custom budgets passed\n";
}
