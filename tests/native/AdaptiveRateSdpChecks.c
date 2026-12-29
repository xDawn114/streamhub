// Link the client generator directly so manual/automatic sessions share the same globals.
#include <stdio.h>
#include "SdpGenerator.c"

int AppVersionQuad[4] = {7, 1, 450, -1};
STREAM_CONFIGURATION StreamConfig;
CONNECTION_LISTENER_CALLBACKS ListenerCallbacks;
AUDIO_RENDERER_CALLBACKS AudioCallbacks;
DECODER_RENDERER_CALLBACKS VideoCallbacks;
int NegotiatedVideoFormat = VIDEO_FORMAT_H264, AudioPacketDuration;
bool HighQualitySurroundSupported, HighQualitySurroundEnabled, AudioEncryptionEnabled;
uint32_t EncryptionFeaturesSupported, EncryptionFeaturesRequested, EncryptionFeaturesEnabled;
uint16_t RtspPortNumber = 48010, VideoPortNumber = 47998;
struct sockaddr_storage RemoteAddr;
void addrToUrlSafeString(struct sockaddr_storage *addr, char *out, size_t n) {
    (void)addr;
    snprintf(out, n, "127.0.0.1");
}
bool PltSafeStrcpy(char *dest, size_t n, const char *source) {
    if (strlen(source) >= n) return false;
    strcpy(dest, source);
    return true;
}
bool isReferenceFrameInvalidationSupportedByDecoder(void) { return false; }

static void checkStream(bool automatic, bool sunshine) {
    AppVersionQuad[3] = sunshine ? -1 : 0;
    StreamConfig = (STREAM_CONFIGURATION){.width=1920, .height=1080, .fps=60, .bitrate=18000,
        .packetSize=1392, .audioConfiguration=AUDIO_CONFIGURATION_STEREO, .streamingRemotely=STREAM_CFG_LOCAL,
        .adaptiveBitrate=automatic};
    int length=0;
    char *payload=getSdpPayloadForStreamConfig(14, &length);
    if (!payload || length <= 0) exit(1);
    char *text=calloc((size_t)length+1, 1);
    if (!text) exit(5);
    memcpy(text, payload, (size_t)length);
    free(payload);
    const char *name="a=x-inpalm-video.adaptiveBitrate:";
    const char *p=strstr(text,name);
    if ((p!=NULL) != (automatic && sunshine)) exit(2);
    if (p && (strncmp(p+strlen(name),"1 \r\n",4) || strstr(p+1,name))) exit(3);
    if (sunshine && (!strstr(text,"a=x-ml-general.featureFlags:3 \r\n") ||
        !strstr(text,"a=x-ml-video.configuredBitrateKbps:18000 \r\n"))) exit(4);
    printf("automatic=%d sunshine=%d request=%d\n",automatic,sunshine,p!=NULL);
    free(text);
}
int main(void) {
    checkStream(false,true);
    checkStream(true,true);
    checkStream(false,true);
    checkStream(true,false);
    checkStream(false,false);
    return 0;
}
