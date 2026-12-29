#include <arpa/inet.h>
#include <stdarg.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
// Exercise the production sender, receiver and intercept on real loopback sockets.
#include "ControlStream.c"

#define CHECK(x) do { if (!(x)) { fprintf(stderr, "Failed at %d: %s\n", __LINE__, #x); exit(2); } } while (0)

int AppVersionQuad[4] = {7, 1, 450, -1};
volatile bool ConnectionInterrupted;
STREAM_CONFIGURATION StreamConfig;
CONNECTION_LISTENER_CALLBACKS ListenerCallbacks;
uint32_t EncryptionFeaturesEnabled = SS_ENC_CONTROL_V2;

static unsigned pending, unexpected, expired, causes, callbacks, received;
static int code, ackAge;
static unsigned waitMs, attempts, throttle;
static char cause[24];
static uint64_t epoch, elapsed;
static atomic_bool done;

static void logEvent(const char* fmt, ...) {
    if (strstr(fmt, "disconnect event pending")) pending++;
    else if (strstr(fmt, "unexpected disconnect event")) unexpected++;
    else if (strstr(fmt, "Disconnect event timeout expired")) expired++;
    else if (strstr(fmt, "Control disconnect source=")) {
        char text[180];
        va_list args;
        va_start(args, fmt);
        int size = vsnprintf(text, sizeof(text), fmt, args);
        va_end(args);
        CHECK(size > 0 && size < sizeof(text) && !unexpected && !expired && !callbacks);
        int end = 0;
        CHECK(sscanf(text, "Control disconnect source=%23s ackAgeMs=%d waitMs=%u attempts=%u throttle=%u%n",
                     cause, &ackAge, &waitMs, &attempts, &throttle, &end) == 5);
        CHECK(end == size - 1 && text[end] == '\n');
        fputs(text, stdout);
        causes++;
    }
}

static void terminated(int error) {
    elapsed = PltGetMillis() - epoch;
    code = error;
    callbacks++;
    atomic_store(&done, true);
}

static void pingOnce(void) {
    const unsigned char data[8] = {4};
    CHECK(sendMessageEnet(0x0200, sizeof(data), data, CTRL_CHANNEL_GENERIC, ENET_PACKET_FLAG_RELIABLE, false));
}

static void pump(ENetHost* server) {
    ENetEvent event;
    int n = enet_host_service(server, &event, 1);
    CHECK(n >= 0);
    if (n && event.type == ENET_EVENT_TYPE_RECEIVE) {
        CHECK(event.packet->flags & ENET_PACKET_FLAG_RELIABLE);
        CHECK(event.packet->dataLength > 16);
        received++;
        enet_packet_destroy(event.packet);
    }
    enet_host_flush(server);
}

static ENetPeer* connectAndWarmUp(ENetHost* server) {
    client->intercept = ignoreDisconnectIntercept;
    peer = enet_host_connect(client, &server->address, CTRL_CHANNEL_COUNT, 0);
    CHECK(peer);
    ENetPeer* remote = NULL;
    bool connected = false;
    ENetEvent event;
    for (int i = 0; i < 200 && (!remote || !connected); i++) {
        if (serviceEnetHost(client, &event, 2) > 0 && event.type == ENET_EVENT_TYPE_CONNECT) connected = true;
        if (enet_host_service(server, &event, 2) > 0 && event.type == ENET_EVENT_TYPE_CONNECT) remote = event.peer;
    }
    CHECK(connected && remote);
    enet_host_flush(client);
    enet_peer_timeout(peer, 2, 10000, 10000);
    pingOnce();
    for (int i = 0; i < 100 && (!received || !enet_list_empty(&peer->sentReliableCommands)); i++) {
        pump(server);
        CHECK(serviceEnetHost(client, &event, 2) == 0);
    }
    CHECK(received == 1 && peer->lastReceiveTime && enet_list_empty(&peer->sentReliableCommands));
    return remote;
}

static int checkRetryBounds(ENetHost* server) {
    static const struct {
        uint16_t sends;
        uint32_t limit, age, maximum;
        bool disconnect;
    } cases[] = {
        {1, 2, 12000, 30000, false},
        {2, 2, 12000, 30000, true},
        {31, 0x40000000, 12000, 30000, true},
        {31, 0x40000001, 12000, 30000, false},
        {32, 0x80000000, 12000, 30000, true},
        {32, UINT32_MAX, 12000, 30000, false},
        {33, UINT32_MAX, 12000, 30000, true},
        {65, 2, 12000, 30000, true},
        {UINT16_MAX, UINT32_MAX, 12000, 30000, true},
        {33, 2, 5000, 30000, false},
        {1, UINT32_MAX, 31000, 30000, true},
        {33, 2, 5000, 10000, false},
        {33, 2, 10000, 10000, true},
    };
    int failed = 0;
    for (size_t i = 0; i < sizeof(cases) / sizeof(cases[0]); ++i) {
        // Leave CONNECT unanswered and age its queue entry without waiting for real retries.
        ENetPeer* p = enet_host_connect(client, &server->address, 1, 0);
        CHECK(p);
        enet_peer_timeout(p, cases[i].limit, 10000, cases[i].maximum);
        enet_host_flush(client);
        CHECK(enet_list_size(&p->sentReliableCommands) == 1);
        ENetOutgoingCommand* cmd = (ENetOutgoingCommand*)enet_list_front(&p->sentReliableCommands);
        cmd->sendAttempts = cases[i].sends;
        cmd->sentTime = enet_time_get() - cases[i].age;
        p->nextTimeout = cmd->sentTime + cmd->roundTripTimeout;
        ENetEvent event;
        int n = enet_host_service(client, &event, 0);
        CHECK(n == 0 || (n == 1 && event.type == ENET_EVENT_TYPE_DISCONNECT));
        if (!n) CHECK(p->state == ENET_PEER_STATE_CONNECTING && cmd->sendAttempts == (uint16_t)(cases[i].sends + 1));
        printf("sends=%u limit=%u age=%u maximum=%u expected=%d disconnected=%d\n",
               cases[i].sends, cases[i].limit, cases[i].age, cases[i].maximum, cases[i].disconnect, n);
        failed += n != cases[i].disconnect;
        enet_peer_reset(p);
    }
    return failed != 0;
}

static int dropDatagram(ENetHost* host, ENetEvent* event) {
    (void)host;
    (void)event;
    return 1;
}

// Drop datagrams before the server can ACK them. A stalled server that merely
// queues packets can acknowledge the very first send and hide slow recovery.
static int checkBlackout(ENetHost* server, unsigned duration) {
    ENetEvent event;
    unsigned startPackets = client->totalSentPackets;
    unsigned startLost = peer->packetsLost;
    unsigned sent = 0, initialRto = 0;
    peer->roundTripTime = 1;
    peer->roundTripTimeVariance = 0;
    server->intercept = dropDatagram;
    uint64_t start = PltGetMillis();
    while (PltGetMillis() - start < duration) {
        if (PltGetMillis() - start >= sent * 100 && sent * 100 < duration) {
            pingOnce();
            if (!sent) {
                CHECK(!enet_list_empty(&peer->sentReliableCommands));
                initialRto = ((ENetOutgoingCommand*)enet_list_front(&peer->sentReliableCommands))->roundTripTimeout;
            }
            sent++;
        }
        CHECK(enet_host_service(server, &event, 0) == 0);
        CHECK(serviceEnetHost(client, &event, 2) == 0);
    }
    CHECK(enet_host_service(server, &event, 0) == 0);
    CHECK(received == 1 && peer->reliableDataInTransit && sent == (duration + 99) / 100);
    unsigned packets = client->totalSentPackets - startPackets;
    unsigned retries = peer->packetsLost - startLost;
    server->intercept = NULL;
    uint64_t resume = PltGetMillis();
    while ((peer->reliableDataInTransit || received < sent + 1) && PltGetMillis() - resume < 1000) {
        pump(server);
        CHECK(serviceEnetHost(client, &event, 1) == 0);
    }
    unsigned recovery = (unsigned)(PltGetMillis() - resume);
    bool pass = initialRto == 2 && peer->state == ENET_PEER_STATE_CONNECTED && !callbacks &&
                !peer->reliableDataInTransit && received == sent + 1 && recovery < 200 &&
                retries > 0 && retries <= (duration == 2000 ? 360 : 9);
    printf("case=blackout durationMs=%u initialRtoMs=%u sent=%u packets=%u retries=%u received=%u recoveryMs=%u pass=%d\n",
           duration, initialRto, sent, packets, retries, received - 1, recovery, pass);
    return !pass;
}

static uint64_t threadCpuUs(void) {
    struct timespec t;
    CHECK(clock_gettime(CLOCK_THREAD_CPUTIME_ID, &t) == 0);
    return (uint64_t)t.tv_sec * 1000000 + t.tv_nsec / 1000;
}

static void measureReceiver(void* context) {
    uint64_t start = threadCpuUs();
    controlReceiveThreadFunc(NULL);
    *(uint64_t*)context = threadCpuUs() - start;
}

static int checkPendingWait(ENetHost* server, bool blocking) {
    // Delay the ACK beyond the ping interval and one retry. No other sender refreshes lastSendTime.
    peer->roundTripTime = 900;
    peer->roundTripTimeVariance = 0;
    pingOnce();
    CHECK(enet_list_size(&peer->sentReliableCommands) == 1);
    ENetOutgoingCommand* cmd = (ENetOutgoingCommand*)enet_list_front(&peer->sentReliableCommands);
    unsigned sent = cmd->sentTime, retry = cmd->roundTripTimeout;
    CHECK(peer->pingInterval == 500 && retry == 904);
    ENetEvent event;
    uint64_t cpu, join = 0;
    if (blocking) {
        cpu = threadCpuUs();
        CHECK(serviceEnetHost(client, &event, 1200) == 0);
        cpu = threadCpuUs() - cpu;
    }
    else {
        CHECK(PltCreateThread("ControlRecv", measureReceiver, &cpu, &controlReceiveThread) == 0);
        PltSleepMs(1200);
        uint64_t start = PltGetMillis();
        PltInterruptThread(&controlReceiveThread);
        PltJoinThread(&controlReceiveThread);
        join = PltGetMillis() - start;
    }
    CHECK(!callbacks && peer->state == ENET_PEER_STATE_CONNECTED);
    CHECK(!enet_list_empty(&peer->sentReliableCommands));
    CHECK(enet_list_front(&peer->sentReliableCommands) == (void*)cmd && cmd->sendAttempts == 2);
    unsigned retried = cmd->sentTime - sent;
    for (int i = 0; i < 100 && peer->reliableDataInTransit; ++i) {
        pump(server);
        CHECK(serviceEnetHost(client, &event, 2) == 0);
    }
    CHECK(received == 2 && !peer->reliableDataInTransit && !callbacks);
    bool pass = cpu < 100000 && join < 250 && retried >= retry && retried < retry + 100;
    printf("case=%s cpuUs=%llu joinMs=%llu retryMs=%u serverReceived=%u pass=%d\n",
           blocking ? "serviceWait" : "wait", (unsigned long long)cpu, (unsigned long long)join, retried, received, pass);
    return !pass;
}

// Read what reached the remote socket, not just what was submitted to enet_peer_send().
static int checkFeedback(ENetHost* server, const char* name) {
    bool fixed = !strcmp(name, "feedbackFixed"), legacy = !strcmp(name, "feedbackLegacy");
    bool v1 = !strcmp(name, "feedbackV1"), full = !strcmp(name, "feedbackFull");
    bool adaptive = !fixed && !legacy && !v1;
    StreamConfig.adaptiveBitrate = !fixed;
    configureFrameGapFeedback(legacy ? "" : "a=x-inpalm-video.frameGap:1\r\n");
    peer->packetThrottle = full ? ENET_PEER_PACKET_THROTTLE_SCALE : 0;
    peer->packetThrottleCounter = 0;
    connectionSawFrame(100);
    connectionSawFrame(107);
    CHECK(LbqGetItemCount(&frameFecStatusQueue) == (int)adaptive);
    SS_FRAME_FEC_STATUS report = {.totalDataPackets = htons(4), .receivedDataPackets = htons(3),
                                  .totalParityPackets = htons(1), .fecPercentage = 25, .multiFecBlockCount = 1};
    for (int i = 0; i < 9; ++i) {
        report.frameIndex = htonl(107 + i);
        connectionSendFrameFecStatus(&report);
    }
    CHECK(LbqGetItemCount(&frameFecStatusQueue) == 8 && usePeriodicPing);
    CHECK(PltCreateThread("LossStats", lossStatsThreadFunc, NULL, &lossStatsThread) == 0);
    unsigned gaps = 0, fecMask = 0, pings = 0;
    uint64_t start = PltGetMillis();
    while (PltGetMillis() - start < 1000) {
        ENetEvent event;
        int n = enet_host_service(server, &event, pings ? 10 : 5);
        CHECK(n >= 0);
        if (!n && pings) break;
        if (!n) continue;
        CHECK(event.type == ENET_EVENT_TYPE_RECEIVE && event.channelID == CTRL_CHANNEL_GENERIC);
        ENetPacket* p = event.packet;
        unsigned char* wire = p->data;
        unsigned char iv[16] = {0}, plain[64];
        CHECK(p->dataLength >= 28 && p->dataLength <= sizeof(plain) + 24);
        CHECK(wire[0] == 1 && !wire[1] && wire[2] == p->dataLength - 4 && !wire[3]);
        memcpy(iv, wire + 4, v1 ? 1 : 4);
        if (!v1) iv[10] = iv[11] = 'C';
        int length = p->dataLength - 24;
        CHECK(PltDecryptMessage(decryptionCtx, ALGORITHM_AES_GCM, 0,
                                (unsigned char*)StreamConfig.remoteInputAesKey, sizeof(StreamConfig.remoteInputAesKey),
                                iv, v1 ? 16 : 12, wire + 8, 16, wire + 24, length, plain, &length));
        CHECK(length >= 4 && plain[2] == length - 4 && !plain[3]);
        int type = plain[0] | plain[1] << 8;
        if (type == 0x0200) {
            CHECK(p->flags == ENET_PACKET_FLAG_RELIABLE && length == 12 && !memcmp(plain + 4, "\4\0\0\0\0\0\0\0", 8));
            ++pings;
            PltInterruptThread(&lossStatsThread);
        }
        else {
            CHECK(p->flags == ENET_PACKET_FLAG_UNSEQUENCED);
            if (type == 0x4950) {
                const uint32_t gap[] = {htonl(101), htonl(107)};
                CHECK(length == 12 && !memcmp(plain + 4, gap, 8));
                ++gaps;
            }
            else {
                CHECK(type == 0x5502 && length == 25);
                memcpy(&report.frameIndex, plain + 4, 4);
                unsigned i = ntohl(report.frameIndex) - 107;
                CHECK(i < 8 && !(fecMask & (1u << i)) && !memcmp(plain + 4, &report, sizeof(report)));
                fecMask |= 1u << i;
            }
        }
        enet_packet_destroy(p);
    }
    if (!pings) PltInterruptThread(&lossStatsThread);
    PltJoinThread(&lossStatsThread);
    CHECK(!callbacks && !LbqGetItemCount(&frameFecStatusQueue));
    bool pass = pings == 1 && gaps == (unsigned)adaptive && fecMask == (adaptive ? 0x7f : 0);
    printf("case=%s throttle=%u gaps=%u fecMask=%02x pings=%u pass=%d\n", name, peer->packetThrottle, gaps, fecMask, pings, pass);
    return !pass;
}

int main(int argc, char** argv) {
    CHECK(argc == 2);
    const char* name = argv[1];
    bool healthy = !strcmp(name, "healthy"), recover = !strcmp(name, "recover"), local = !strcmp(name, "local");
    bool reliable = !strcmp(name, "reliable"), once = !strcmp(name, "once");
    bool queued = !strcmp(name, "queue") || !strcmp(name, "queuedNow");
    bool timeout = !strcmp(name, "timeout") || !strcmp(name, "queue");
    bool immediate = !strcmp(name, "now") || !strcmp(name, "queuedNow");
    bool bounds = !strcmp(name, "bounds");
    bool blackout = !strcmp(name, "blackout"), brief = !strcmp(name, "brief");
    bool wait = !strcmp(name, "wait"), serviceWait = !strcmp(name, "serviceWait");
    bool feedback = !strcmp(name, "feedback") || !strcmp(name, "feedbackFull") || !strcmp(name, "feedbackFixed") ||
                    !strcmp(name, "feedbackLegacy") || !strcmp(name, "feedbackV1");
    if (!strcmp(name, "feedbackV1")) EncryptionFeaturesEnabled = 0;
    CHECK(healthy || recover || local || reliable || once || timeout || immediate || bounds || wait || serviceWait ||
          blackout || brief || feedback);
    CHECK(enet_initialize() == 0);
    ListenerCallbacks.logMessage = logEvent;
    ListenerCallbacks.connectionTerminated = terminated;
    CHECK(initializeControlStream() == 0 && encryptedControlStream);
    struct sockaddr_in loopback = {.sin_family = AF_INET, .sin_addr.s_addr = htonl(INADDR_LOOPBACK)};
    ENetAddress addr = {0};
    CHECK(enet_address_set_address(&addr, (struct sockaddr*)&loopback, sizeof(loopback)) == 0);
    ENetHost* server = enet_host_create(AF_INET, &addr, 1, CTRL_CHANNEL_COUNT, 0, 0);
    client = enet_host_create(AF_INET, &addr, 1, CTRL_CHANNEL_COUNT, 0, 0);
    CHECK(client && server);
    ENetPeer* remote = bounds ? NULL : connectAndWarmUp(server);
    if (bounds || wait || serviceWait || blackout || brief || feedback) {
        int result = feedback ? checkFeedback(server, name) : bounds ? checkRetryBounds(server) :
                     (blackout || brief) ? checkBlackout(server, brief ? 80 : 2000) : checkPendingWait(server, serviceWait);
        enet_host_destroy(client);
        enet_host_destroy(server);
        destroyControlStream();
        enet_deinitialize();
        return result;
    }
    enet_uint32 warmAck = peer->lastReceiveTime;
    // Use a non-default value to detect a snapshot taken after peer reset.
    peer->packetThrottle = 7;
    epoch = PltGetMillis();
    if (timeout || recover) {
        pingOnce();
        CHECK(!enet_list_empty(&peer->sentReliableCommands));
    }
    if (immediate) enet_peer_disconnect_now(remote, 0x12345678);
    if (reliable || once) {
        enet_peer_disconnect(remote, 0x12345678);
        enet_host_flush(server);
    }
    if (queued) {
        // The send path also polls without an event pointer.
        while (peer->state == ENET_PEER_STATE_CONNECTED && PltGetMillis() - epoch < 13000) {
            CHECK(enet_host_service(client, NULL, 0) >= 0);
            PltSleepMs(2);
        }
        CHECK(peer->state == ENET_PEER_STATE_ZOMBIE && !callbacks && !causes);
    }
    if (local) {
        stopping = true;
        enet_peer_disconnect_now(peer, 0);
    }
    else {
        CHECK(PltCreateThread("ControlRecv", controlReceiveThreadFunc, NULL, &controlReceiveThread) == 0);
        uint64_t next = 0;
        unsigned limit = healthy || recover ? 11100 : timeout ? 14000 : 3000;
        while (!atomic_load(&done) && PltGetMillis() - epoch < limit) {
            uint64_t age = PltGetMillis() - epoch;
            if (healthy && age >= next) {
                pingOnce();
                next += 100;
            }
            if (healthy || reliable || (recover && age >= 2000)) pump(server);
            PltSleepMs(2);
        }
        PltInterruptThread(&controlReceiveThread);
        PltJoinThread(&controlReceiveThread);
    }

    bool pass;
    if (healthy || recover || local) {
        pass = !callbacks && !unexpected && !expired && !pending && !causes &&
               (local ? peer->state == ENET_PEER_STATE_DISCONNECTED : peer->state == ENET_PEER_STATE_CONNECTED) &&
               // An internal ENet ping may still be pending after all application data was acknowledged.
               (!recover || (received == 2 && peer->lastReceiveTime != warmAck && !peer->reliableDataInTransit)) &&
               (!healthy || received > 100);
    }
    else {
        pass = callbacks == 1 && code == -1 && unexpected == !once && expired == once &&
               !!pending == (reliable || once) && causes == !once;
        if (!once) {
            const char* expected = timeout ? "ack-timeout" : reliable ? "peer-ack" : "peer-noack";
            pass = pass && !strcmp(cause, expected) && throttle == 7 && ackAge >= 0 &&
                   (timeout ? waitMs >= 10000 && attempts > 1 && ackAge >= 10000 && elapsed >= 10000 : !waitMs && !attempts);
        }
    }
    printf("case=%s serverReceived=%u queued=%d callbacks=%u code=%d elapsedMs=%llu pending=%u unexpected=%u expired=%u causes=%u pass=%d\n",
           name, received, queued, callbacks, code, (unsigned long long)(callbacks ? elapsed : PltGetMillis() - epoch),
           pending, unexpected, expired, causes, pass);
    stopping = true;
    enet_host_destroy(client);
    enet_host_destroy(server);
    destroyControlStream();
    enet_deinitialize();
    return !pass;
}
