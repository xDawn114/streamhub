#include <assert.h>
#include <stdio.h>
#include "../../client/artemis-src/app/src/main/jni/moonlight-core/frame_gap.h"

static int reports;
static FrameGap last;

static void report(const FrameGap* gap) {
    ++reports;
    last = *gap;
    assert(gap->maxMs == gap->rxMs + gap->assemblyChangeMs + gap->queueChangeMs + gap->submitChangeMs);
    assert(gap->spanMs >= gap->maxMs && gap->hostTimed <= gap->pairs);
    printf(FRAME_GAP_FORMAT "\n", FRAME_GAP_VALUES(gap));
}

static void pair(FramePoint second) {
    FrameWindow window = {0};
    int before = reports;
    observeFrame(&window, (FramePoint){1, 100, 55, 1000, 1004, 1006, 1010}, report);
    observeFrame(&window, second, report);
    flushFrames(&window, second.doneMs + 10, report);
    flushFrames(&window, second.doneMs + 20, report);
    assert(reports == before + 1 && last.pairs == 1 && last.ageMs == 10);
    assert(last.spanMs == second.doneMs - 1010 && last.hostTimed == !!second.host10);
}

int main(void) {
    pair((FramePoint){2, 200, 55, 1100, 1104, 1106, 1110});
    assert(last.maxMs == 100 && last.ptsMs == 100 && last.rxMs == 100 && last.over50 == 1);
    pair((FramePoint){2, 116, 55, 1100, 1104, 1106, 1110});
    assert(last.maxMs == 100 && last.ptsMs == 16 && last.rxMs == 100);
    pair((FramePoint){2, 116, 895, 1100, 1104, 1106, 1110});
    assert(last.ptsMs == 16 && last.hostBefore10 == 55 && last.hostAfter10 == 895);
    pair((FramePoint){2, 116, 55, 1016, 1104, 1106, 1110});
    assert(last.maxMs == 100 && last.rxMs == 16 && last.assemblyChangeMs == 84);
    pair((FramePoint){2, 116, 55, 1016, 1020, 1106, 1110});
    assert(last.maxMs == 100 && last.queueChangeMs == 84);
    pair((FramePoint){2, 116, 55, 1016, 1020, 1022, 1110});
    assert(last.maxMs == 100 && last.submitChangeMs == 84);
    pair((FramePoint){2, 116, 0, 1050, 1051, 1052, 1060});
    assert(last.maxMs == 50 && last.over50 == 0 && last.ptsMs == -1 && last.assemblyChangeMs == -3);
    pair((FramePoint){3, 132, 55, 1032, 1036, 1038, 1042});
    assert(last.ptsMs == -1 && !last.adjacent);
    pair((FramePoint){2, 5, 55, 1016, 1020, 1022, 1026});
    assert(last.ptsMs == -1 && last.adjacent);
    FrameWindow window = {0};
    for (int i = 1; i <= 51; i++) {
        int t = 20 * i;
        observeFrame(&window, (FramePoint){i, t, 20, t, t + 2, t + 3, t + 4}, report);
    }
    assert(reports == 10 && last.pairs == 50 && last.over50 == 0 && last.maxMs == 20);
    assert(last.spanMs == 1000 && last.hostTimed == 50);
    observeFrame(&window, (FramePoint){52, 1090, 20, 1090, 1092, 1093, 1094}, report);
    observeFrame(&window, (FramePoint){53, 1150, 20, 1150, 1152, 1153, 1154}, report);
    flushFrames(&window, 1174, report);
    assert(reports == 11 && last.pairs == 2 && last.over50 == 2 && last.maxMs == 70 && last.ageMs == 80);
    assert(last.spanMs == 130 && last.hostTimed == 2);
    pair((FramePoint){2, 0, 55, 1016, 1020, 1022, 1026});
    assert(last.ptsMs == -1 && last.adjacent);
    pair((FramePoint){2, 100, 55, 1016, 1020, 1022, 1026});
    assert(last.ptsMs == -1 && last.adjacent);
    observeFrame(&window, (FramePoint){54, 5150, 20, 5150, 5152, 5153, 5154}, report);
    flushFrames(&window, 5260, report);
    assert(reports == 14 && last.pairs == 1 && last.maxMs == 4000 && last.ageMs == 0 && last.over50 == 1);
    assert(last.spanMs == 4000 && last.hostTimed == 1);
    window = (FrameWindow){0};
    for (int i = 0; i <= 60; i++) {
        int t = i * 1000 / 30;
        int host = i < 30 ? 0 : (i == 30 || i % 2 == 0 ? 65 : 0);
        observeFrame(&window, (FramePoint){i, t, host, t, t, t, t}, report);
        if (i == 30) assert(reports == 15 && last.pairs == 30 && last.hostTimed == 1 && last.spanMs == 1000);
    }
    assert(reports == 16 && last.pairs == 30 && last.hostTimed == 15 && last.spanMs == 1000);
    observeFrame(&window, (FramePoint){61, 2000, 0, 2000, 2000, 2000, 2000}, report);
    flushFrames(&window, 5000, report);
    assert(reports == 17 && last.pairs == 1 && last.hostTimed == 0 && last.spanMs == 0 && last.ageMs == 3000);
    return 0;
}
