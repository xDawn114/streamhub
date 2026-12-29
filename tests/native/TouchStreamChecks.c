#include <arpa/inet.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
// Exercise the actual input queue without starting the streaming threads.
#include "InputStream.c"

uint32_t SunshineFeatureFlags = LI_FF_PEN_TOUCH_EVENTS;
CONNECTION_LISTENER_CALLBACKS ListenerCallbacks;

#define REQUIRE(test) do { if (!(test)) { fprintf(stderr, "Failed: %s\n", #test); exit(2); } } while (0)

static unsigned position(const SS_TOUCH_PACKET *touch) {
    float x;
    memcpy(&x, touch->x, sizeof(x));
    return (unsigned)(x * 128);
}

static int drop_move(ENetHost *host, ENetEvent *event) {
    // Each test datagram ends in the single touch packet we flushed.
    SS_TOUCH_PACKET touch;
    if (host->receivedDataLength < sizeof(touch)) return 0;
    memcpy(&touch, host->receivedData + host->receivedDataLength - sizeof(touch), sizeof(touch));
    if (touch.header.magic != LE32(SS_TOUCH_MAGIC) || position(&touch) != 24) return 0;
    host->intercept = NULL;
    return 1;
}

static unsigned queue_event(ENetPeer *peer, unsigned channel, unsigned sequence, uint8_t type) {
    float x = sequence / 128.0f;
    if (channel == CTRL_CHANNEL_PEN) {
        REQUIRE(LiSendPenEvent(type, LI_TOOL_TYPE_PEN, 0, x, 0, 0, 0, 0, LI_ROT_UNKNOWN, LI_TILT_UNKNOWN) == 0);
    } else {
        REQUIRE(LiSendTouchEvent(type, 1, x, 0, 0, 0, 0, LI_ROT_UNKNOWN) == 0);
    }
    PPACKET_HOLDER holder;
    REQUIRE(LbqPollQueueElement(&packetQueue, (void**)&holder) == LBQ_SUCCESS);
    REQUIRE(holder->channelId == channel);
    unsigned flags = holder->enetPacketFlags;
    if (peer) {
        ENetPacket *packet = enet_packet_create(&holder->packet, PACKET_SIZE(holder), flags);
        REQUIRE(packet && enet_peer_send(peer, holder->channelId, packet) == 0);
    }
    free(holder);
    return flags;
}

static unsigned touch_flags(uint8_t type) {
    return queue_event(NULL, CTRL_CHANNEL_TOUCH, 0, type);
}

static void check_fec_batches(ENetHost *server, ENetPeer *peer) {
    // Each unsequenced status has sequence pair (0, 0), but is not a continuation fragment.
    REQUIRE(peer->packetThrottle == 0 && peer->packetThrottleCounter == 0);
    for (unsigned i = 1; i <= 32; ++i) {
        SS_FRAME_FEC_STATUS status = {0};
        status.frameIndex = BE32(i);
        ENetPacket *packet = enet_packet_create(&status, sizeof(status), ENET_PACKET_FLAG_UNSEQUENCED);
        REQUIRE(packet && enet_peer_send(peer, CTRL_CHANNEL_GENERIC, packet) == 0);
        if (i % 8 == 0) enet_host_flush(peer->host);
    }
    ENetEvent event;
    int result = enet_host_service(server, &event, 50);
    printf("fec-batch received=%d counter=%u\n", result, peer->packetThrottleCounter);
    REQUIRE(result == 1 && event.type == ENET_EVENT_TYPE_RECEIVE);
    REQUIRE(event.channelID == CTRL_CHANNEL_GENERIC && event.packet->dataLength == sizeof(SS_FRAME_FEC_STATUS));
    SS_FRAME_FEC_STATUS status;
    memcpy(&status, event.packet->data, sizeof(status));
    enet_packet_destroy(event.packet);
    REQUIRE(BE32(status.frameIndex) == 32 && peer->packetThrottleCounter == 0);
    REQUIRE(enet_host_service(server, &event, 2) == 0);
}

static int check_drag(unsigned throttle, int loss, int mixed) {
    struct sockaddr_in local = { .sin_family = AF_INET, .sin_addr.s_addr = htonl(INADDR_LOOPBACK) };
    ENetAddress address = {0};
    REQUIRE(enet_address_set_address(&address, (struct sockaddr *)&local, sizeof(local)) == 0);
    ENetHost *server = enet_host_create(AF_INET, &address, 1, CTRL_CHANNEL_COUNT, 0, 0);
    ENetHost *client = enet_host_create(AF_INET, &address, 1, CTRL_CHANNEL_COUNT, 0, 0);
    REQUIRE(server && client);
    ENetPeer *peer = enet_host_connect(client, &server->address, CTRL_CHANNEL_COUNT, 0);
    REQUIRE(peer);
    int connected = 0;
    for (int i = 0; i < 100 && connected != 3; ++i) {
        ENetEvent event;
        if (enet_host_service(client, &event, 2) > 0 && event.type == ENET_EVENT_TYPE_CONNECT) connected |= 1;
        if (enet_host_service(server, &event, 2) > 0 && event.type == ENET_EVENT_TYPE_CONNECT) connected |= 2;
    }
    REQUIRE(connected == 3);
    enet_host_flush(client);
    peer->packetThrottle = throttle;
    if (!throttle && !mixed) check_fec_batches(server, peer);
    if (loss) server->intercept = drop_move;
    if (mixed) queue_event(peer, CTRL_CHANNEL_PEN, 0, LI_TOUCH_EVENT_DOWN);
    for (unsigned i = 0; i <= 97; ++i) {
        uint8_t type = i == 0 ? LI_TOUCH_EVENT_DOWN : i == 97 ? LI_TOUCH_EVENT_UP : LI_TOUCH_EVENT_MOVE;
        // Both channels now have the same reliable and unreliable sequence numbers.
        if (mixed && i == 1) queue_event(peer, CTRL_CHANNEL_PEN, i, LI_TOUCH_EVENT_MOVE);
        queue_event(peer, CTRL_CHANNEL_TOUCH, i, type);
        enet_host_flush(client);
    }
    // Drain the receiver before allowing the sender to retransmit a lost move.
    unsigned received = 0, previous = 0, maxStep = 0, other = 0;
    for (;;) {
        ENetEvent event;
        int result = enet_host_service(server, &event, 2);
        REQUIRE(result >= 0);
        if (!result) break;
        REQUIRE(event.type == ENET_EVENT_TYPE_RECEIVE);
        if (event.channelID == CTRL_CHANNEL_PEN) {
            REQUIRE(event.packet->dataLength == sizeof(SS_PEN_PACKET));
            REQUIRE(((SS_PEN_PACKET*)event.packet->data)->eventType == LI_TOUCH_EVENT_DOWN);
            enet_packet_destroy(event.packet);
            ++other;
            continue;
        }
        REQUIRE(event.channelID == CTRL_CHANNEL_TOUCH && event.packet->dataLength == sizeof(SS_TOUCH_PACKET));
        SS_TOUCH_PACKET *touch = (SS_TOUCH_PACKET*)event.packet->data;
        REQUIRE(touch->header.magic == LE32(SS_TOUCH_MAGIC) && touch->pointerId == LE32(1));
        unsigned sequence = position(touch);
        REQUIRE(touch->eventType == (sequence == 0 ? LI_TOUCH_EVENT_DOWN : sequence == 97 ? LI_TOUCH_EVENT_UP : LI_TOUCH_EVENT_MOVE));
        REQUIRE(!loss || sequence != 24);
        enet_packet_destroy(event.packet);
        REQUIRE(received == 0 ? sequence == 0 : sequence > previous && sequence <= 97);
        if (sequence - previous > maxStep) maxStep = sequence - previous;
        previous = sequence;
        ++received;
    }
    REQUIRE(!server->intercept && other == mixed);
    REQUIRE(peer->state == ENET_PEER_STATE_CONNECTED && received > 0);
    unsigned moves = received - 1 - (previous == 97);
    printf("throttle=%u, loss=%d, mixed=%d, received=%u, maxStep=%u, last=%u, up=%d\n",
           throttle, loss, mixed, moves, maxStep, previous, previous == 97);
    enet_host_destroy(client);
    enet_host_destroy(server);
    return previous == 97 && moves == 96 - loss && maxStep == 1 + loss;
}

int main(void) {
    REQUIRE(enet_initialize() == 0);
    REQUIRE(LbqInitializeLinkedBlockingQueue(&packetQueue, MAX_QUEUED_INPUT_PACKETS) == 0);
    REQUIRE(LbqInitializeLinkedBlockingQueue(&packetHolderFreeList, MAX_QUEUED_INPUT_PACKETS) == 0);
    initialized = true;
    REQUIRE(touch_flags(LI_TOUCH_EVENT_DOWN) == ENET_PACKET_FLAG_RELIABLE);
    REQUIRE(touch_flags(LI_TOUCH_EVENT_UP) == ENET_PACKET_FLAG_RELIABLE);
    REQUIRE(touch_flags(LI_TOUCH_EVENT_CANCEL) == ENET_PACKET_FLAG_RELIABLE);
    REQUIRE(touch_flags(LI_TOUCH_EVENT_CANCEL_ALL) == ENET_PACKET_FLAG_RELIABLE);
    REQUIRE(touch_flags(LI_TOUCH_EVENT_HOVER) == 0);
    REQUIRE(touch_flags(LI_TOUCH_EVENT_HOVER_LEAVE) == ENET_PACKET_FLAG_RELIABLE);
    REQUIRE(!(touch_flags(LI_TOUCH_EVENT_MOVE) & ENET_PACKET_FLAG_UNSEQUENCED));
    int full = check_drag(ENET_PEER_PACKET_THROTTLE_SCALE, 0, 0);
    int limited = check_drag(0, 0, 0);
    int loss = check_drag(ENET_PEER_PACKET_THROTTLE_SCALE, 1, 0);
    int mixed = check_drag(0, 0, 1);
    initialized = false;
    LbqSignalQueueShutdown(&packetQueue);
    REQUIRE(LbqDestroyLinkedBlockingQueue(&packetQueue) == NULL);
    REQUIRE(LbqDestroyLinkedBlockingQueue(&packetHolderFreeList) == NULL);
    enet_deinitialize();
    REQUIRE(full && limited && loss && mixed);
    return 0;
}
