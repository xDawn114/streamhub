package com.limelight.streamhub;

import android.content.Context;
import android.os.SystemClock;
import java.time.Duration;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowSystemClock;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=28, application=android.app.Application.class)
public class HubStartupTraceTest {
    private final Context context = RuntimeEnvironment.getApplication();
    private HubStartupTrace begin() {
        HubSessionDiagnostics.begin(context, "remote", "usb");
        return new HubStartupTrace(context, SystemClock.elapsedRealtime());
    }
    private JSONObject data() throws Exception { return new JSONObject(HubSessionDiagnostics.read(context)); }
    private void advance(long ms) { ShadowSystemClock.advanceBy(Duration.ofMillis(ms)); }

    @Test public void lateRecoveryKeepsItsTraceWithoutExtendingStartupHistory() throws Exception {
        HubStartupTrace trace = begin();
        String prefix = "trace=" + HubSessionDiagnostics.traceId(context) + " event=transport-recovery ";
        advance(600001);
        trace.terminated(-1, 20, 1);
        String ended = HubSessionDiagnostics.read(context);
        trace.event("transport-recovery");
        assertEquals(ended, HubSessionDiagnostics.read(context));
        begin();
        trace.event("transport-recovery");
        assertEquals(1, org.robolectric.shadows.ShadowLog.getLogsForTag("HubStartup").stream()
                .filter(entry -> entry.msg.startsWith(prefix)).count());
        assertFalse(data().getJSONObject("mediaEventsMs").has("transport-recovery"));
    }

    @Test public void disconnectRejectsPickerReturnAndQueuedMediaWithoutChangingOwnership() throws Exception {
        HubStartupTrace trace = begin();
        trace.awaitPickerFrame(() -> true);
        trace.stageStarted("decoder-config");
        trace.terminated(-1, 20, 1);
        String ended = HubSessionDiagnostics.read(context);
        assertTrue(trace.isCurrent());
        assertNull(trace.frameRendered(System.nanoTime() + 1));
        trace.stageCompleted("decoder-config");
        trace.event("transport-ready");
        trace.firstFrame();
        assertEquals(ended, HubSessionDiagnostics.read(context));
    }

    @Test public void replacementRejectsLateEventsStagesAndFirstFrame() throws Exception {
        HubStartupTrace old = begin(); old.stageStarted("app-launch"); advance(100);
        HubStartupTrace current = begin();
        String before = HubSessionDiagnostics.read(context);
        old.stageCompleted("app-launch"); old.event("first-video-unit"); old.firstFrame();
        assertEquals(before, HubSessionDiagnostics.read(context));
        current.event("first-video-unit"); current.firstFrame();
        assertTrue(data().getJSONObject("mediaEventsMs").has("first-video-unit"));
        assertTrue(data().getJSONObject("phases").has("first-frame"));
    }

    @Test public void firstEventsAreImmutableAndRetriesRetainSeparateIntervals() throws Exception {
        HubStartupTrace trace = begin(); trace.event("first-video-unit"); advance(20);
        trace.event("first-video-unit");
        assertEquals(0, data().getJSONObject("mediaEventsMs").getLong("first-video-unit"));
        trace.stageStarted("app-launch"); advance(40); trace.stageCompleted("app-launch");
        advance(10); trace.stageStarted("app-launch"); advance(80); trace.stageCompleted("app-launch");
        JSONArray intervals = data().getJSONArray("mediaIntervalsMs");
        assertEquals(2, intervals.length());
        assertEquals(40, intervals.getJSONObject(0).getLong("endMs") - intervals.getJSONObject(0).getLong("startMs"));
        assertEquals(80, intervals.getJSONObject(1).getLong("endMs") - intervals.getJSONObject(1).getLong("startMs"));
        assertEquals(150, trace.firstFrame());
        advance(25); trace.firstFrame();
        assertEquals(150, data().getJSONObject("phases").getLong("first-frame"));
        assertEquals(150, data().getJSONObject("mediaEventsMs").getLong("first-frame-rendered"));
    }

    @Test public void everyPickerTripLogsOnlyWhileItsGenerationIsCurrent() throws Exception {
        HubStartupTrace trace = begin();
        String prefix = "trace=" + HubSessionDiagnostics.traceId(context) + " event=picker-";
        trace.event("picker-open"); advance(10); trace.event("picker-return");
        advance(610000); trace.event("picker-open"); advance(10); trace.event("picker-return");
        assertEquals(10, data().getJSONObject("mediaEventsMs").getLong("picker-return"));
        begin(); trace.event("picker-open"); trace.event("picker-return");
        assertEquals(4, org.robolectric.shadows.ShadowLog.getLogsForTag("HubStartup").stream()
                .filter(entry -> entry.msg.startsWith(prefix)).count());
    }

    @Test public void pickerLogsRejectInvalidKeysAndUnknownRepeatEvents() {
        HubStartupTrace trace = begin();
        String prefix = "trace=" + HubSessionDiagnostics.traceId(context) + " event=picker-";
        trace.event("picker-invalid key");
        trace.event("picker-other"); trace.event("picker-other");
        advance(610000); trace.event("picker-other");
        assertEquals(1, org.robolectric.shadows.ShadowLog.getLogsForTag("HubStartup").stream()
                .filter(entry -> entry.msg.startsWith(prefix)).count());
    }

    @Test public void pickerFramesRequireNewRenderTimeAndTheSameGeneration() throws Exception {
        HubStartupTrace trace = begin();
        String prefix = "trace=" + HubSessionDiagnostics.traceId(context) + " event=picker-frame ";
        long old = System.nanoTime();
        java.util.function.BooleanSupplier original = () -> true;
        advance(10); trace.awaitPickerFrame(original);
        assertNull(trace.frameRendered(old));
        assertFalse(data().getJSONObject("mediaEventsMs").has("picker-frame"));
        advance(20); assertSame(original, trace.frameRendered(System.nanoTime() + 1));
        assertNull(trace.frameRendered(System.nanoTime() + 2));
        assertEquals(30, data().getJSONObject("mediaEventsMs").getLong("picker-frame"));
        trace.awaitPickerFrame(() -> true); trace.cancelPickerFrame(); trace.frameRendered(System.nanoTime() + 1);
        advance(610000); trace.awaitPickerFrame(() -> true); trace.frameRendered(System.nanoTime() + 1);
        trace.awaitPickerFrame(() -> true); begin(); assertNull(trace.frameRendered(System.nanoTime() + 1));
        assertEquals(2, org.robolectric.shadows.ShadowLog.getLogsForTag("HubStartup").stream()
                .filter(entry -> entry.msg.startsWith(prefix)).count());
        assertFalse(data().getJSONObject("mediaEventsMs").has("picker-frame"));
    }

    @Test public void queuedRenderBeforeFocusLossIsTooOldWhenFocusReturns() throws Exception {
        HubStartupTrace trace = begin();
        java.util.function.BooleanSupplier original = () -> true;
        trace.awaitPickerFrame(original);
        advance(10);
        long queued = System.nanoTime();
        trace.cancelPickerFrame();
        advance(10); trace.awaitPickerFrame(original);
        assertNull(trace.frameRendered(queued));
        assertFalse(data().getJSONObject("mediaEventsMs").has("picker-frame"));
        advance(10); long fresh = System.nanoTime();
        advance(10); trace.awaitPickerFrame(original);
        assertSame(original, trace.frameRendered(fresh));
    }

    @Test public void transientFocusLossRequiresANewFrameAndRetainsTheOriginalStreamCheck() throws Exception {
        HubStartupTrace trace = begin();
        java.util.concurrent.atomic.AtomicBoolean active = new java.util.concurrent.atomic.AtomicBoolean(true);
        trace.awaitPickerFrame(active::get);
        var guard = trace.cancelPickerFrame();
        assertNotNull(guard);
        trace.frameRendered(System.nanoTime() + 1);
        advance(10); trace.awaitPickerFrame(guard);
        active.set(false);
        trace.frameRendered(System.nanoTime() + 1);
        assertNull(trace.cancelPickerFrame());
        assertFalse(data().getJSONObject("mediaEventsMs").has("picker-frame"));
    }

    @Test public void coverageUnionsNestedAndParallelIntervalsAndClipsAfterFirstRender() throws Exception {
        JSONObject value = new JSONObject().put("phases", new JSONObject().put("first-frame", 1000)
                .put("address-probe-complete", 100)).put("mediaIntervalsMs", new JSONArray()
                .put(interval(200, 700)).put(interval(250, 400)).put(interval(600, 800))
                .put(interval(900, 1200)).put(interval(-1, 100)).put(interval(800, 700)));
        JSONObject coverage = HubSessionDiagnostics.startupCoverage(value);
        assertTrue(coverage.getBoolean("available"));
        assertEquals(800, coverage.getLong("measuredMs"));
        assertEquals(200, coverage.getLong("unattributedMs"));
    }

    @Test public void missingCheckpointsAreNotInventedAndLegacyRecordsRemainUnknown() throws Exception {
        JSONObject value = new JSONObject().put("phases", new JSONObject().put("first-frame", 1000)
                .put("host-ready", 900)).put("mediaIntervalsMs", new JSONArray());
        assertEquals(1000, HubSessionDiagnostics.startupCoverage(value).getLong("unattributedMs"));
        value.remove("mediaIntervalsMs");
        assertFalse(HubSessionDiagnostics.startupCoverage(value).getBoolean("available"));
    }

    @Test public void invalidAndUnboundedInputCannotGrowTheExport() throws Exception {
        HubStartupTrace trace = begin(); String id = HubSessionDiagnostics.traceId(context);
        assertFalse(HubSessionDiagnostics.mediaInterval(context, id, "bad key", 0, 1));
        assertFalse(HubSessionDiagnostics.mediaInterval(context, id, "bad-order", 10, 1));
        assertFalse(HubSessionDiagnostics.mediaInterval(context, id, "too-long", 0, 600001));
        for (int i = 0; i < 80; i++) {
            trace.stageStarted("stage-" + i); advance(1); trace.stageCompleted("stage-" + i);
            trace.event("event-" + i);
        }
        assertEquals(64, data().getJSONArray("mediaIntervalsMs").length());
        assertEquals(32, data().getJSONObject("mediaEventsMs").length());
    }

    private JSONObject interval(long start, long end) throws Exception {
        return new JSONObject().put("startMs", start).put("endMs", end);
    }
}
