// Use the engine task queue and packet handlers, never the system input device.
#include <algorithm>
#include <array>
#include <string_view>
#include <iostream>
#include <string>
#include "task_pool.h"
using namespace std::literals;
using Pool = task_pool_util::TaskPool;
namespace thread_pool_util { using ThreadPool = Pool; }
struct TestQueue : Pool {
  void drain() {
    while (auto work = pop()) (*work)->run();
  }
  void fireTimers() {
    for (auto &timer : _timer_tasks) timer.first = __time_point::min();
    drain();
  }
} task_pool;
namespace config { struct { bool mouse = true; } input; }
namespace util::endian {
  int little(int value) { return value; }
  int big(int value) { return value; }
}
constexpr int BUTTON_LEFT = 1, BUTTON_RIGHT = 3, BUTTON_X2 = 5, MOUSE_BUTTON_UP_EVENT_MAGIC_GEN5 = 1;
struct Button { struct { int magic; } header; int button; };
struct Move { int deltaX, deltaY; };
using PNV_MOUSE_BUTTON_PACKET = Button *;
using PNV_REL_MOUSE_MOVE_PACKET = Move *;
struct input_t { Pool::task_id_t mouse_left_button_timeout {}; };
Pool::task_id_t key_press_repeat_id {};
constexpr std::string_view downCodes = "-LCRBF", upCodes = "-lcrbf";
int platf_input;
std::string events;
namespace platf {
  void button_mouse(int, int button, bool up) {
    events += (up ? upCodes : downCodes).at(button);
  }
  void move_mouse(int, int, int) { events += 'M'; }
}
void reset_keyboard_keys() {}
void reset_gamepads(const std::shared_ptr<input_t> &) {}
#include "production_mouse.inc"

int main() {
  int failures = 0;
  auto check = [&](const char *name, std::string_view actions, std::string_view expected) {
    auto input = std::make_shared<input_t>();
    events.clear();
    for (char action : actions) {
      if (action == '|') { reset(input); task_pool.drain(); events += '|'; }
      else if (action == '.') { task_pool.fireTimers(); events += '.'; }
      else if (action == 'M') { Move m {1, 1}; passthrough(input, &m); }
      else {
        auto index = downCodes.find(action);
        const bool release = index == std::string_view::npos;
        if (release) index = upCodes.find(action);
        Button button {{release}, static_cast<int>(index)};
        passthrough(input, &button);
      }
    }
    const bool passed = events == expected && std::ranges::none_of(mouse_press, [](auto down) { return down; });
    failures += !passed;
    std::cout << (passed ? "PASS " : "FAIL ") << name << " expected=" << expected << " actual=" << events << '\n';
  };
  check("pending-disconnect", "Ll|.", "Ll|.");
  check("held-disconnect", "L||.", "Ll||.");
  check("completed-before-reset", "Ll.|.", "Ll.|.");
  check("duplicate-release", "Lll||.", "Ll||.");
  check("relative-drag", "MLl|.", "MLl|.");
  check("move-before-timer", "LlM|.", "LlM|.");
  check("right-before-left-up", "LlRr.|.", "LRrl.|.");
  check("right-then-reset", "LlRr|.", "LRrl|.");
  check("second-press", "LlL.|.", "LlL.l|.");
  check("rapid-double-click", "LlLl.|.", "LlLl.|.");
  check("resume-still-delays", "Ll|LlRr.|.", "Ll|LRrl.|.");
  check("no-stale-release", "Ll|L.|.", "Ll|L.l|.");
  check("middle-disconnect", "C||.", "Cc||.");
  check("back-disconnect", "B||.", "Bb||.");
  check("forward-disconnect", "F||.", "Ff||.");
  check("forward-repeat", "FFff|.", "Ff|.");
  check("all-held", "LCRBF||.", "LCRBFlcrbf||.");
  // The last input can already be queued but not yet processed when the stream thread requests reset.
  auto input = std::make_shared<input_t>();
  events.clear();
  task_pool.push([input]() mutable {
    Button down {{0}, BUTTON_LEFT}, up {{1}, BUTTON_LEFT};
    passthrough(input, &down);
    passthrough(input, &up);
    key_press_repeat_id = task_pool.pushDelayed([] { events += 'K'; }, 100ms).task_id;
  });
  reset(input);
  task_pool.drain();
  events += '|';
  task_pool.fireTimers();
  bool passed = events == "Ll|" && !key_press_repeat_id;
  failures += !passed;
  std::cout << (passed ? "PASS " : "FAIL ") << "queued-before-stop expected=Ll| actual=" << events << '\n';
  return failures != 0;
}
