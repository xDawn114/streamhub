#include <arpa/inet.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
// Use the production UDP receiver, RTP queue, depacketizer and clock without a host session.
#include "VideoStream.c"

#define REQUIRE(test) do { if (!(test)) { fprintf(stderr, "Failed: %s\n", #test); exit(2); } } while (0)

int AppVersionQuad[4] = {7, 1, 450, -1};
STREAM_CONFIGURATION StreamConfig;
uint32_t EncryptionFeaturesEnabled;
bool ReferenceFrameInvalidationSupported;
int NegotiatedVideoFormat = VIDEO_FORMAT_H264;
CONNECTION_LISTENER_CALLBACKS ListenerCallbacks;
DECODER_RENDERER_CALLBACKS VideoCallbacks;

static unsigned requests, invalidations, lossStart, lossEnd, lastSubmitted;
void connectionDetectedFrameLoss(uint32_t start, uint32_t end) {
    invalidations++;
    lossStart = start;
    lossEnd = end;
}
void connectionReceivedCompleteFrame(uint32_t index) {}
void connectionSawFrame(uint32_t index) {}
void connectionSendFrameFecStatus(PSS_FRAME_FEC_STATUS status) {}
void LiRequestIdrFrame(void) { requests++; }
bool LiGetCurrentHostDisplayHdrMode(void) { return false; }

// One 64x64 gray H.264 IDR with SPS and PPS, split inside the slice.
static const unsigned char idr[] = {
    0,0,0,1,0x67,0x64,0,0x0a,0xac,0xd9,0x44,0x26,0xc0,0x44,0,0,
    3,0,4,0,0,3,0,0xc0,0x3c,0x48,0x96,0x58,0,0,0,1,
    0x68,0xeb,0xe3,0xcb,0x22,0xc0,0,0,1,0x65,0x88,0x84,0,0x2b,0xff,0xfe,
    0xf6,0x73,0x7c,0x25,0x72,0x58,0xe3,0x79,0x92,0xef,0x1d,0xb9,0x69,0xe7,0x7a,0xcd,
    3,0xe0,0x1f,0xe3,0x28,9
};
static const unsigned char frameHeader[] = {1,0,0,2,14,0,0,0};
enum { SPLIT = 56, PACKET_SIZE = sizeof(NV_VIDEO_PACKET) + sizeof(frameHeader) + SPLIT };
static int submitted, terminations, errorCode;
static uint64_t terminatedAt;

static int submit(PDECODE_UNIT frame) {
    REQUIRE(frame->frameType == FRAME_TYPE_IDR && frame->frameNumber == 1);
    REQUIRE(frame->fullLength == sizeof(idr));
    size_t offset = 0;
    for (PLENTRY p = frame->bufferList; p; p = p->next) {
        REQUIRE(p->length > 0 && offset + p->length <= sizeof(idr));
        REQUIRE(memcmp(idr + offset, p->data, p->length) == 0);
        offset += p->length;
    }
    REQUIRE(offset == sizeof(idr));
    submitted++;
    return DR_OK;
}

static void terminated(int code) {
    terminatedAt = PltGetMillis();
    errorCode = code;
    terminations++;
}

static void sendFragment(int sender, unsigned index, PPLT_CRYPTO_CONTEXT crypto) {
    unsigned char packet[MAX_RTP_HEADER_SIZE + PACKET_SIZE] = {0};
    PRTP_PACKET rtp = (PRTP_PACKET)packet;
    rtp->header = 0x80 | FLAG_EXTENSION;
    rtp->sequenceNumber = htons(index);
    rtp->timestamp = htonl(90000);
    PNV_VIDEO_PACKET nv = (PNV_VIDEO_PACKET)(packet + MAX_RTP_HEADER_SIZE);
    nv->streamPacketIndex = LE32(index << 8);
    nv->frameIndex = LE32(1);
    nv->flags = FLAG_CONTAINS_PIC_DATA | (index ? FLAG_EOF : FLAG_SOF);
    nv->multiFecFlags = 0x10;
    nv->fecInfo = LE32((2u << 22) | (index << 12));
    unsigned char *payload = (unsigned char*)(nv + 1);
    int size = sizeof(packet);
    if (!index) {
        memcpy(payload, frameHeader, sizeof(frameHeader));
        memcpy(payload + sizeof(frameHeader), idr, SPLIT);
    } else {
        memcpy(payload, idr + SPLIT, sizeof(idr) - SPLIT);
        size = MAX_RTP_HEADER_SIZE + sizeof(*nv) + sizeof(idr) - SPLIT;
    }
    if (crypto) {
        unsigned char data[sizeof(ENC_VIDEO_HEADER) + sizeof(packet)] = {0};
        PENC_VIDEO_HEADER header = (PENC_VIDEO_HEADER)data;
        header->frameNumber = nv->frameIndex;
        PltGenerateRandomData(header->iv, sizeof(header->iv));
        int written;
        REQUIRE(PltEncryptMessage(crypto, ALGORITHM_AES_GCM, 0,
            (unsigned char*)StreamConfig.remoteInputAesKey, sizeof(StreamConfig.remoteInputAesKey),
            header->iv, sizeof(header->iv), header->tag, sizeof(header->tag),
            packet, size, data + sizeof(*header), &written));
        REQUIRE(written == size);
        size += sizeof(*header);
        REQUIRE(send(sender, data, size, 0) == size);
    } else {
        REQUIRE(send(sender, packet, size, 0) == size);
    }
}

// Feed whole and reordered frames through the production FEC queue, without UDP scheduling jitter.
static void fragment(unsigned frame, unsigned index, unsigned type) {
    enum { SIZE = MAX_RTP_HEADER_SIZE + PACKET_SIZE };
    unsigned char *packet = calloc(1, SIZE + sizeof(RTPV_QUEUE_ENTRY));
    REQUIRE(packet);
    PRTP_PACKET rtp = (PRTP_PACKET)packet;
    rtp->header = 0x80 | FLAG_EXTENSION;
    rtp->sequenceNumber = 2 * frame + index;
    rtp->timestamp = frame * 3750;
    PNV_VIDEO_PACKET nv = (PNV_VIDEO_PACKET)(packet + MAX_RTP_HEADER_SIZE);
    nv->streamPacketIndex = LE32(rtp->sequenceNumber << 8);
    nv->frameIndex = LE32(frame);
    nv->flags = FLAG_CONTAINS_PIC_DATA | (index ? FLAG_EOF : FLAG_SOF);
    nv->multiFecFlags = 0x10;
    nv->fecInfo = LE32((2u << 22) | (index << 12));
    unsigned char *payload = (unsigned char*)(nv + 1);
    if (!index) {
        memcpy(payload, frameHeader, sizeof(frameHeader));
        payload[3] = type;
        payload += sizeof(frameHeader);
        if (type == 2) memcpy(payload, idr, SPLIT);
        else memcpy(payload, (unsigned char[]){0,0,0,1,0x41,0x9a}, 6);
    } else {
        memcpy(payload, idr + SPLIT, sizeof(idr) - SPLIT);
    }
    REQUIRE(RtpvAddPacket(&rtpQueue, rtp, SIZE, (PRTPV_QUEUE_ENTRY)(packet + SIZE)) == RTPF_RET_QUEUED);
}

static void videoFrame(unsigned frame, unsigned type) {
    fragment(frame, 0, type);
    fragment(frame, 1, type);
}

static int countFrame(PDECODE_UNIT frame) {
    REQUIRE(frame->frameNumber > lastSubmitted);
    REQUIRE(submitted || frame->frameType == FRAME_TYPE_IDR);
    lastSubmitted = frame->frameNumber;
    submitted++;
    return DR_OK;
}

static void beginRecovery(bool rfi) {
    requests = invalidations = lastSubmitted = submitted = 0;
    ReferenceFrameInvalidationSupported = rfi;
    VideoCallbacks.capabilities = CAPABILITY_DIRECT_SUBMIT | CAPABILITY_REFERENCE_FRAME_INVALIDATION_AVC;
    VideoCallbacks.submitDecodeUnit = countFrame;
    initializeVideoStream();
}

static int recovery(void) {
    beginRecovery(false);
    videoFrame(1, 2);
    fragment(2, 1, 1);
    REQUIRE(rtpQueue.reportedLostFrame && submitted == 1 && !requests && !invalidations);
    fragment(2, 0, 1);
    REQUIRE(rtpQueue.receivedOosData);
    for (unsigned frame = 3; frame <= 120; frame++) videoFrame(frame, 1);
    printf("reordered frames=120 submitted=%d requests=%u rfi=%u\n", submitted, requests, invalidations);
    REQUIRE(submitted == 120 && !requests && !invalidations);
    destroyVideoStream();

    beginRecovery(false);
    videoFrame(1, 2);
    fragment(2, 1, 1);
    REQUIRE(rtpQueue.reportedLostFrame);
    notifyFrameLost(2, true);
    videoFrame(3, 1);
    REQUIRE(submitted == 1 && requests == 1 && !invalidations);
    for (unsigned frame = 4; frame <= 16; frame++) videoFrame(frame, 1);
    REQUIRE(submitted == 1 && requests == 1);
    videoFrame(17, 2);
    videoFrame(18, 1);
    REQUIRE(submitted == 3 && lastSubmitted == 18);
    videoFrame(20, 2);
    REQUIRE(submitted == 4 && requests == 1);
    videoFrame(22, 1);
    REQUIRE(submitted == 4 && requests == 2 && !invalidations);
    destroyVideoStream();

    beginRecovery(true);
    for (unsigned frame = 1; frame < 120; frame++) videoFrame(frame, 1);
    REQUIRE(!submitted && !requests && !invalidations);
    videoFrame(120, 1);
    REQUIRE(requests == 1 && !invalidations);
    videoFrame(121, 2);
    fragment(122, 1, 1);
    REQUIRE(invalidations == 1 && lossStart == 122 && lossEnd == 122);
    fragment(122, 0, 1);
    REQUIRE(submitted == 1);
    videoFrame(123, 5);
    REQUIRE(submitted == 2 && requests == 1 && invalidations == 1);
    requestDecoderRefresh();
    fragment(124, 1, 1);
    fragment(124, 0, 1);
    REQUIRE(submitted == 2 && requests == 2 && invalidations == 1);
    videoFrame(125, 2);
    REQUIRE(submitted == 3 && lastSubmitted == 125);
    destroyVideoStream();
    puts("recovery: reordered, incomplete, repeated, gap, keyframe, reconnect, startup limit, RFI, refresh passed");
    return 0;
}

static int run(const char *name) {
    bool empty = !strcmp(name, "empty");
    bool repeat = !strcmp(name, "repeat");
    bool stop = !strcmp(name, "stop");
    bool late = !strcmp(name, "late");
    bool full = late || !strcmp(name, "full") || !strcmp(name, "warmup");
    bool delayed = !strcmp(name, "delayed");
    REQUIRE(empty || repeat || stop || full || delayed || !strcmp(name, "partial"));
    int expected = empty ? ML_ERROR_NO_VIDEO_TRAFFIC : full || stop ? 0 : ML_ERROR_NO_VIDEO_FRAME;
    submitted = terminations = errorCode = 0;
    terminatedAt = 0;
    initializeVideoStream();
    REQUIRE(!receivedDataFromPeer && !receivedFullFrame && firstDataTimeMs == 0);
    PPLT_CRYPTO_CONTEXT crypto = EncryptionFeaturesEnabled ? PltCreateCryptoContext() : NULL;
    REQUIRE(!EncryptionFeaturesEnabled || crypto);
    struct sockaddr_in local = { .sin_family = AF_INET, .sin_addr.s_addr = htonl(INADDR_LOOPBACK) };
    socklen_t len = sizeof(local);
    rtpSocket = socket(AF_INET, SOCK_DGRAM, 0);
    int sender = socket(AF_INET, SOCK_DGRAM, 0);
    REQUIRE(rtpSocket >= 0 && sender >= 0);
    REQUIRE(bind(rtpSocket, (struct sockaddr*)&local, len) == 0);
    REQUIRE(getsockname(rtpSocket, (struct sockaddr*)&local, &len) == 0);
    REQUIRE(connect(sender, (struct sockaddr*)&local, len) == 0);
    uint64_t start = PltGetMillis();
    REQUIRE(PltCreateThread("video-check", VideoReceiveThreadProc, NULL, &receiveThread) == 0);
    if (delayed) PltSleepMs(2000);
    uint64_t sent = PltGetMillis();
    if (!empty) sendFragment(sender, 0, crypto);
    if (late) PltSleepMs(9500);
    if (full) sendFragment(sender, 1, crypto);
    int observeMs = stop || !strcmp(name, "warmup") ? 350 : 11500;
    while (PltGetMillis() - sent < observeMs) {
        PltSleepMs(repeat ? 40 : 50);
        if (repeat) sendFragment(sender, 0, crypto);
    }
    PltInterruptThread(&receiveThread);
    PltJoinThread(&receiveThread);
    uint64_t from = empty ? start : firstDataTimeMs;
    long long elapsed = (terminatedAt ? terminatedAt : PltGetMillis()) - from;
    int pending = rtpQueue.pendingFecBlockList.count;
    bool pass = receivedDataFromPeer == !empty && receivedFullFrame == full && submitted == full &&
        pending == (!empty && !full) && terminations == (expected != 0) && errorCode == expected &&
        (!expected || (elapsed >= 10000 && elapsed < 11500));
    printf("case=%s encrypted=%d firstMs=%lld elapsedMs=%lld pending=%d submitted=%d callbacks=%d code=%d expected=%d pass=%d\n",
           name, !!crypto, empty ? -1LL : (long long)(firstDataTimeMs - start), elapsed, pending, submitted,
           terminations, errorCode, expected, pass);
    closeSocket(sender);
    closeSocket(rtpSocket);
    if (crypto) PltDestroyCryptoContext(crypto);
    destroyVideoStream();
    return pass ? 0 : 1;
}

int main(int argc, char **argv) {
    REQUIRE(argc == 3 && (!strcmp(argv[2], "plain") || !strcmp(argv[2], "encrypted")));
    EncryptionFeaturesEnabled = !strcmp(argv[2], "encrypted") ? SS_ENC_VIDEO : 0;
    StreamConfig.packetSize = PACKET_SIZE;
    VideoCallbacks.capabilities = CAPABILITY_DIRECT_SUBMIT;
    VideoCallbacks.submitDecodeUnit = submit;
    ListenerCallbacks.connectionTerminated = terminated;
    if (!strcmp(argv[1], "recovery")) {
        REQUIRE(!EncryptionFeaturesEnabled);
        return recovery();
    }
    if (!strcmp(argv[1], "reconnect")) {
        REQUIRE(run("warmup") == 0);
        return run("partial");
    }
    return run(argv[1]);
}
