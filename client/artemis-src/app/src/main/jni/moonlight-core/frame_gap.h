#pragma once

#include <stdbool.h>
#include <stdint.h>

typedef struct {
    uint32_t number, ptsMs;
    uint16_t host10;
    int64_t receiveMs, enqueueMs, startMs, doneMs;
} FramePoint;

typedef struct {
    int pairs, over50, maxMs, ageMs, adjacent, ptsMs, hostBefore10, hostAfter10;
    int rxMs, assemblyChangeMs, queueChangeMs, submitChangeMs;
    int spanMs, hostTimed;
} FrameGap;

#define FRAME_GAP_FORMAT "Video gap pairs=%d over50=%d maxMs=%d ageMs=%d adjacent=%d ptsMs=%d " \
    "hostBefore10=%d hostAfter10=%d rxMs=%d assemblyChangeMs=%d queueChangeMs=%d submitChangeMs=%d " \
    "spanMs=%d hostTimed=%d"
#define FRAME_GAP_VALUES(g) (g)->pairs, (g)->over50, (g)->maxMs, (g)->ageMs, (g)->adjacent, \
    (g)->ptsMs, (g)->hostBefore10, (g)->hostAfter10, (g)->rxMs, (g)->assemblyChangeMs, \
    (g)->queueChangeMs, (g)->submitChangeMs, (g)->spanMs, (g)->hostTimed

typedef struct {
    bool started;
    int64_t sinceMs, peakMs;
    FramePoint previous;
    FrameGap gap;
} FrameWindow;

static void flushFrames(FrameWindow* window, int64_t now, void (*report)(const FrameGap*)) {
    if (!window->gap.pairs) return;
    // Cleanup can follow the final submission by seconds. Only count observed intervals.
    window->gap.spanMs = (int)(window->previous.doneMs - window->sinceMs);
    window->gap.ageMs = (int)(now - window->peakMs);
    report(&window->gap);
    window->gap = (FrameGap){0};
    window->sinceMs = window->previous.doneMs;
}

static void observeFrame(FrameWindow* window, FramePoint frame, void (*report)(const FrameGap*)) {
    FramePoint prev = window->previous;
    window->previous = frame;
    if (!window->started) {
        window->started = true;
        window->sinceMs = frame.doneMs;
        return;
    }

    FrameGap* gap = &window->gap;
    int elapsed = (int)(frame.doneMs - prev.doneMs);
    gap->pairs++;
    if (frame.host10) gap->hostTimed++;
    if (elapsed > 50) gap->over50++;
    if (gap->pairs == 1 || elapsed > gap->maxMs) {
        window->peakMs = frame.doneMs;
        gap->maxMs = elapsed;
        gap->adjacent = frame.number == prev.number + 1;
        gap->hostBefore10 = prev.host10;
        gap->hostAfter10 = frame.host10;
        // Repeats, synthetic timestamps, loss and RTP wrap cannot measure a capture interval.
        gap->ptsMs = gap->adjacent && prev.host10 && frame.host10 && prev.ptsMs && frame.ptsMs > prev.ptsMs
                ? (int)(frame.ptsMs - prev.ptsMs) : -1;
        // Compare the same two frames at each boundary. Signed changes telescope to the observed gap.
        int enqueueGap = (int)(frame.enqueueMs - prev.enqueueMs);
        int startGap = (int)(frame.startMs - prev.startMs);
        gap->rxMs = (int)(frame.receiveMs - prev.receiveMs);
        gap->assemblyChangeMs = enqueueGap - gap->rxMs;
        gap->queueChangeMs = startGap - enqueueGap;
        gap->submitChangeMs = elapsed - startGap;
    }
    if (frame.doneMs - window->sinceMs >= 1000) flushFrames(window, frame.doneMs, report);
}
