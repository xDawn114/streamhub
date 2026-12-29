// Consume only bytes emitted by the client. Time and packet loss are deterministic.
#include "src/AdaptiveRate.h"
#include <cstdio>
#include <cstdlib>
#include <string>
#include <vector>

extern "C" {
void startClient(void (*sink)(int, const char *, size_t));
void stopClient();
void tickClient();
void skipFrame();
void sendFrame(uint32_t frame, int blocks, int drop);
}

using streamhub::AdaptiveRate;
using namespace std::chrono_literals;
#define CHECK(x) do { if (!(x)) { std::fprintf(stderr, "FAIL host %d: %s\n", __LINE__, #x); std::exit(1); } } while (0)

static AdaptiveRate rate;
static AdaptiveRate::clock::time_point now;
static uint32_t frame;
static int pings;
static bool discardNext;
static std::vector<std::string> reports;
static std::vector<std::string> gaps;

static void capture(int type, const char *data, size_t len) {
  if (type == 0x0200) {
    ++pings;
    rate.ping({data, len}, now);
    return;
  }
  if (type == 0x4950) {
    CHECK(len == 8);
    gaps.emplace_back(data, len);
    rate.gap(gaps.back());
    rate.gap(gaps.back());
    return;
  }
  CHECK(type == 0x5502 && len == 21);
  reports.emplace_back(data, len);
  if (discardNext) {
    discardNext = false;
    return;
  }
  rate.fec(reports.back());
  rate.fec(reports.back());  // Unsequenced duplicates must not double-count.
}

static void tick() {
  int before = pings;
  now += 100ms;
  tickClient();
  CHECK(pings == before + 1);
}

static void window(int damaged, int missing, int blocks, int expected, bool burst = false) {
  reports.clear();
  gaps.clear();
  const auto first = frame + 1;
  for (int i = 0; i < 120; ++i) {
    rate.sent(++frame);
    sendFrame(frame, blocks, i < damaged ? missing : 0);
    if ((i + 1) % 6) continue;
    if (burst && i == 5) continue; // Delay the first poll until ten reports compete for eight slots.
    if (burst && i == 11) now += 100ms;
    tick();
  }
  CHECK(gaps.empty() && reports.size() == size_t(burst ? 8 : damaged));
  for (size_t i = 0; i < reports.size(); ++i) {
    const auto *p = reinterpret_cast<const unsigned char *>(reports[i].data());
    uint32_t id = uint32_t(p[0]) << 24 | p[1] << 16 | p[2] << 8 | p[3];
    CHECK(id == first + i);
    CHECK(p[11] == 4 && p[13] == 1 && p[15] == 4 - missing && p[17] == 1);
    CHECK(p[18] == 25 && p[19] == blocks - 1 && p[20] == blocks);
  }
  std::printf("frame=%u damaged=%d missing=%d blocks=%d reports=%zu pings=%d percent=%d\n",
              frame, damaged, missing, blocks, reports.size(), pings, rate.percent());
  CHECK(rate.percent() == expected);
}

static void holes(unsigned skipped, int lost, int expected) {
  reports.clear();
  gaps.clear();
  auto first = frame + 1;
  frame += skipped;
  for (int i = 0; i < 120; ++i) {
    rate.sent(++frame);
    if (i < lost) skipFrame();
    else sendFrame(frame, 1, 0);
    if ((i + 1) % 6 == 0) tick();
  }
  CHECK(reports.empty() && gaps.size() == 1);
  const auto *p = reinterpret_cast<const unsigned char *>(gaps.front().data());
  for (int i = 0; i < 4; ++i) {
    CHECK(p[i] == uint8_t(first >> (24 - 8 * i)));
    CHECK(p[i + 4] == uint8_t((first + skipped + lost) >> (24 - 8 * i)));
  }
  std::printf("encoderSkipped=%u missingWholeFrames=%d fec=0 gaps=1 pings=%d percent=%d\n",
              skipped, lost, pings, rate.percent());
  CHECK(rate.percent() == expected);
}

int main() {
  startClient(capture);
  rate.start();
  tick();
  window(12, 1, 1, 100); // Successfully repaired.
  window(5, 2, 1, 100);  // Below 5%, even with duplicates.
  discardNext = true;
  window(6, 2, 1, 100); // One unsequenced report lost in transit.
  CHECK(!discardNext);
  window(6, 2, 4, 80);
  for (const auto &stale : reports) rate.fec(stale);
  window(0, 0, 1, 80);
  window(6, 1, 2, 80);
  window(0, 0, 1, 90);
  window(6, 2, 1, 70);
  window(10, 2, 1, 50, true);
  holes(6, 0, 50);
  holes(1, 5, 50);
  now += 600ms;
  window(6, 2, 1, 50); // No stale downshift across a control gap.
  tick();
  CHECK(rate.percent() == 50);
  holes(0, 6, 40);
  window(6, 2, 1, 40);
  CHECK(pings == 281);
  stopClient();
}
