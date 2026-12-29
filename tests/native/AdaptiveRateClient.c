// Drive the actual client queue and control sender in one thread. No sockets or desktop.
#include "Platform.c"
#include "LinkedBlockingQueue.c"
#include "ByteBuffer.c"
#include "callbacks.c"
#include "packet.c"
#include "rs.c"
#include "RtpVideoQueue.c"

#define CHECK(x) do { if (!(x)) { fprintf(stderr, "FAIL client %d: %s\n", __LINE__, #x); exit(1); } } while (0)
static void tickEnd(PLT_THREAD *thread, int ms) {
    CHECK(ms == 100);
    PltInterruptThread(thread);
}
#define PltSleepMsInterruptible tickEnd
#include "ControlStream.c"
#undef PltSleepMsInterruptible

int AppVersionQuad[4] = {7, 1, 450, -1};
STREAM_CONFIGURATION StreamConfig = {.packetSize = 64};
CONNECTION_LISTENER_CALLBACKS ListenerCallbacks;
uint32_t EncryptionFeaturesEnabled = SS_ENC_CONTROL_V2;
static RTP_VIDEO_QUEUE video;
static unsigned delivered;
static uint16_t sequence;
static ENetPeer receiver;
static reed_solomon *code;
static void (*receive)(int, const char *, size_t);

// Capture the inner control header and payload at the encryption boundary.
PPLT_CRYPTO_CONTEXT PltCreateCryptoContext(void) { return NULL; }
void PltDestroyCryptoContext(PPLT_CRYPTO_CONTEXT ctx) {}
bool PltEncryptMessage(PPLT_CRYPTO_CONTEXT ctx, int alg, int flags, unsigned char *key, int keyLen,
                       unsigned char *iv, int ivLen, unsigned char *tag, int tagLen,
                       unsigned char *input, int len, unsigned char *out, int *outLen) {
    CHECK(alg == ALGORITHM_AES_GCM && ivLen == 12 && tagLen == 16 && len == *outLen);
    memcpy(out, input, len);
    return true;
}
int enet_host_service(ENetHost *host, ENetEvent *event, enet_uint32 ms) { return 0; }
int enet_peer_send(ENetPeer *dst, enet_uint8 channel, ENetPacket *packet) {
    CHECK(dst == &receiver && channel == 0 && packet->dataLength >= 28);
    const unsigned char *inner = packet->data + sizeof(NVCTL_ENCRYPTED_PACKET_HEADER) + AES_GCM_TAG_LENGTH;
    const size_t length = packet->dataLength - (inner - packet->data) - 4;
    CHECK(inner[2] == length && inner[3] == 0);
    const uint32_t feedbackFlags = ENET_PACKET_FLAG_UNSEQUENCED | ENET_PACKET_FLAG_NO_THROTTLE;
    if (inner[0] == 2 && inner[1] == 0x55) {
        CHECK(length == 21 && packet->flags == feedbackFlags);
    } else if (inner[0] == 0x50 && inner[1] == 0x49) {
        CHECK(length == 8 && packet->flags == feedbackFlags);
    } else {
        CHECK(inner[0] == 0 && inner[1] == 2 && length == 8 && packet->flags == ENET_PACKET_FLAG_RELIABLE);
        if (memcmp(inner + 4, "\4\0\0\0\0\0\0\0", 8)) {
            fprintf(stderr, "Invalid ping: ");
            for (int i = 0; i < 8; ++i) fprintf(stderr, "%02x ", inner[4 + i]);
            exit(1);
        }
    }
    receive(inner[0] | inner[1] << 8, (const char *)inner + 4, length);
    enet_packet_destroy(packet);
    return 0;
}
void notifyFrameLost(unsigned frame, bool speculative) {}
void queueRtpPacket(PRTPV_QUEUE_ENTRY entry) {
    CHECK(!entry->isParity);
    ++delivered;
    free(entry->packet);
}

// -fwhole-program discards unrelated streaming and networking paths.
#define EXPORT __attribute__((externally_visible))
EXPORT void startClient(void (*sink)(int, const char *, size_t)) {
    receive = sink;
    CHECK(initializeControlStream() == 0 && usePeriodicPing && encryptedControlStream);
    CHECK(frameFecStatusQueue.sizeBound == 8);
    const char* offer = "a=x-ss-general.featureFlags:3\na=x-inpalm-video.frameGap:1\n";
    configureFrameGapFeedback(offer);
    CHECK(!frameGapFeedback); // Fixed rate.
    StreamConfig.adaptiveBitrate = true;
    configureFrameGapFeedback(offer);
    CHECK(frameGapFeedback);
    configureFrameGapFeedback("a=x-ss-general.featureFlags:3\n");
    CHECK(!frameGapFeedback); // Previous host must not enable feedback for the next host.
    configureFrameGapFeedback("a=x-inpalm-video.frameGap:10\r\n");
    CHECK(!frameGapFeedback);
    AppVersionQuad[3] = 0;
    configureFrameGapFeedback(offer);
    CHECK(!frameGapFeedback);
    AppVersionQuad[3] = -1;
    configureFrameGapFeedback("a=x-inpalm-video.frameGap:1\r\n");
    CHECK(frameGapFeedback);
    peer = &receiver;
    peer->channelCount = CTRL_CHANNEL_COUNT;
    peer->state = ENET_PEER_STATE_CONNECTED;
    RtpvInitializeQueue(&video);
    code = reed_solomon_new(4, 1);
    CHECK(code);
}
EXPORT void stopClient(void) {
    CHECK(LbqGetItemCount(&frameFecStatusQueue) == 0);
    reed_solomon_release(code);
    RtpvCleanupQueue(&video);
    LbqSignalQueueShutdown(&frameFecStatusQueue);
    stopping = true;
    destroyControlStream();
}
EXPORT void tickClient(void) {
    lossStatsThread.cancelled = false;
    lossStatsThreadFunc(NULL);
}

// Advance the RTP sequence only for frames actually transmitted.
EXPORT void skipFrame(void) {
    sequence += 5;
}

// Each block has four data shards and one parity shard. Drop 0, 1 or 2 data shards
// from the last block. The next frame flushes an unrecoverable block.
EXPORT void sendFrame(uint32_t frame, int blocks, int drop) {
    const int size = StreamConfig.packetSize + MAX_RTP_HEADER_SIZE;
    delivered = 0;
    for (int block = 0; block < blocks; ++block) {
        unsigned char *shards[5];
        for (int i = 0; i < 5; ++i) {
            shards[i] = calloc(1, size + sizeof(RTPV_QUEUE_ENTRY));
            CHECK(shards[i]);
            PNV_VIDEO_PACKET nv = (PNV_VIDEO_PACKET)(shards[i] + MAX_RTP_HEADER_SIZE);
            nv->flags = FLAG_CONTAINS_PIC_DATA | (i == 0 ? FLAG_SOF : 0) | (i == 3 ? FLAG_EOF : 0);
        }
        CHECK(reed_solomon_encode(code, shards, 5, size) == 0);
        for (int i = 0; i < 5; ++i) {
            PRTP_PACKET rtp = (PRTP_PACKET)shards[i];
            rtp->header = 0x80 | FLAG_EXTENSION;
            rtp->sequenceNumber = ++sequence;
            PNV_VIDEO_PACKET nv = (PNV_VIDEO_PACKET)(shards[i] + MAX_RTP_HEADER_SIZE);
            nv->frameIndex = LE32(frame);
            nv->multiFecBlocks = ((blocks - 1) << 6) | (block << 4);
            nv->fecInfo = LE32((4u << 22) | (i << 12) | (25 << 4));
            int missing = block == blocks - 1 ? drop : 0;
            if ((i > 0 && i <= missing) || (i == 4 && !missing)) {
                free(rtp);
                continue;
            }
            CHECK(RtpvAddPacket(&video, rtp, size, (PRTPV_QUEUE_ENTRY)(shards[i] + size)) == RTPF_RET_QUEUED);
        }
    }
    CHECK(delivered == (drop > 1 ? 0u : 4u * blocks));
}
