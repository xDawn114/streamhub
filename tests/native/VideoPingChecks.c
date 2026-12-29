// Use the production UDP ping loop with a deterministic clock and no network I/O.
#include <stdio.h>
#include <stdlib.h>
#include "Limelight-internal.h"

#define CHECK(c) do { if (!(c)) { fprintf(stderr, "line %d: %s\n", __LINE__, #c); exit(2); } } while (0)

struct sockaddr_storage RemoteAddr;
SOCKADDR_LEN AddrLen = sizeof(struct sockaddr_in);
uint16_t VideoPortNumber = 47998;
SS_PING VideoPingPayload;

static int now, stopAt, sent, times[128], legacy;
static const char id[] = "test-video-12345";

static int capture(SOCKET s, const char* data, int size, int flags, const struct sockaddr* dst, int len) {
    const struct sockaddr_in* addr = (const struct sockaddr_in*)dst;
    CHECK(s == 17 && flags == 0 && len == AddrLen && addr->sin_family == AF_INET);
    CHECK(ntohs(addr->sin_port) == VideoPortNumber && ntohl(addr->sin_addr.s_addr) == INADDR_LOOPBACK);
    CHECK(now < stopAt && sent < 128);
    times[sent++] = now;
    if (legacy) {
        CHECK(size == 4 && !memcmp(data, "PING", 4));
    } else {
        SS_PING packet;
        CHECK(size == sizeof(packet));
        memcpy(&packet, data, sizeof(packet));
        CHECK(!memcmp(packet.payload, id, sizeof(packet.payload)) && ntohl(packet.sequenceNumber) == sent);
    }
    return stopAt == 101 && sent == 1 ? -1 : size;
}

bool PltIsThreadInterrupted(PLT_THREAD* thread) { return now >= stopAt; }
void PltSleepMsInterruptible(PLT_THREAD* thread, int ms) {
    CHECK(ms > 0 && ms <= 500);
    now = now + ms < stopAt ? now + ms : stopAt;
}

#define sendto capture
#include "VideoStream.c"
#undef sendto

static void run(int oldProtocol, int duration) {
    legacy = oldProtocol;
    now = sent = 0;
    stopAt = duration;
    memset(&VideoPingPayload, 0, sizeof(VideoPingPayload));
    if (!legacy) memcpy(VideoPingPayload.payload, id, sizeof(VideoPingPayload.payload));
    rtpSocket = 17;
    VideoPingThreadProc(NULL);
    CHECK(now == stopAt);
}

static int firstArrival(int ready, int lost) {
    for (int i = lost; i < sent; i++) if (times[i] >= ready) return times[i];
    return -1;
}

int main(void) {
    struct sockaddr_in address = {0};
    address.sin_family = AF_INET;
    address.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    memcpy(&RemoteAddr, &address, sizeof(address));
    run(1, 60000);
    CHECK(sent == 120);
    for (int i = 0; i < sent; i++) CHECK(times[i] == 500 * i);
    run(0, 60000);
    printf("normal=%d loss1=%d loss2=%d ready90=%d ready180=%d ready400=%d ready501=%d count60s=%d\n",
           firstArrival(0, 0), firstArrival(0, 1), firstArrival(0, 2), firstArrival(90, 0),
           firstArrival(180, 0), firstArrival(400, 0), firstArrival(501, 0), sent);
    CHECK(firstArrival(0, 0) == 0 && firstArrival(0, 1) <= 100 && firstArrival(0, 2) <= 250);
    CHECK(firstArrival(90, 0) == 100 && firstArrival(180, 0) == 250);
    CHECK(sent == 122);
    for (int i = 3; i < sent; i++) CHECK(times[i] == 500 * (i - 2));
    for (int t = 0; t <= 1500; t++) {
        run(0, t);
        CHECK(sent == (t > 0) + (t > 100) + (t > 250) + (t > 500) + (t > 1000));
    }
    run(0, 101);
    CHECK(sent == 2 && times[0] == 0 && times[1] == 100);
    puts("PASS: legacy, payload, sequence, 60s cadence, 1501 cancellation boundaries and restart");
    return 0;
}
