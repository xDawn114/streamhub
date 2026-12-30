package com.limelight.streamhub;

import android.content.Context;
import android.os.SystemClock;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/** One video generation's numeric startup trace; old callbacks cannot edit a replacement. */
public final class HubStartupTrace {
    private final Context context;
    private final String id;
    private final long started;
    private volatile boolean mediaEnded;
    private static final class PickerFrame {
        final long after = System.nanoTime();
        final BooleanSupplier originalStream;
        PickerFrame(BooleanSupplier originalStream) { this.originalStream = originalStream; }
    }
    private final AtomicReference<PickerFrame> pickerFrame = new AtomicReference<>();
    private final ConcurrentHashMap<String, Long> stages = new ConcurrentHashMap<>();

    public HubStartupTrace(Context context, long started) {
        this.context = context.getApplicationContext();
        this.started = started;
        this.id = HubSessionDiagnostics.traceId(this.context);
    }

    public boolean isCurrent() {
        return !id.isEmpty() && id.equals(HubSessionDiagnostics.traceId(context));
    }

    public String terminationHint(int code) {
        if (id.isEmpty()) return null;
        try {
            org.json.JSONObject record = new org.json.JSONObject(HubSessionDiagnostics.read(context));
            org.json.JSONObject end = record.optJSONObject("termination");
            if (!id.equals(record.optString("traceId")) || end == null || end.optInt("code") != code) return null;
            return HubConnectionFeedback.sessionHint(record);
        } catch (org.json.JSONException ignored) {
            return null;
        }
    }

    // Recovery still belongs to this trace after the decoder has stopped producing usable frames.
    public boolean mediaEnded() { return mediaEnded; }
    public boolean acceptsMedia() { return !mediaEnded && isCurrent(); }

    synchronized void endMedia() {
        mediaEnded = true;
        cancelPickerFrame();
    }

    public long elapsed() { return Math.max(0, SystemClock.elapsedRealtime() - started); }

    public void stageStarted(String key) {
        if (acceptsMedia() && key != null && key.matches("[a-z0-9-]{1,40}") && stages.size() < 48)
            stages.putIfAbsent(key, elapsed());
    }

    public synchronized void stageCompleted(String key) {
        if (key == null) return;
        Long begin = stages.remove(key);
        if (begin == null || !acceptsMedia()) return;
        long end = elapsed();
        if (HubSessionDiagnostics.mediaInterval(context, id, key, begin, end))
            android.util.Log.i("HubStartup", "trace=" + id + " stage=" + key +
                    " startMs=" + begin + " endMs=" + end);
    }

    public synchronized void awaitPickerFrame(BooleanSupplier originalStream) {
        if (!mediaEnded) pickerFrame.compareAndSet(null, new PickerFrame(originalStream));
    }

    public BooleanSupplier cancelPickerFrame() {
        PickerFrame frame = pickerFrame.getAndSet(null);
        return frame == null ? null : frame.originalStream;
    }

    // MediaCodec can batch callbacks for frames rendered while the picker still covered the stream.
    public BooleanSupplier frameRendered(long renderTimeNanos) {
        PickerFrame frame = pickerFrame.get();
        if (frame == null || renderTimeNanos <= frame.after || !pickerFrame.compareAndSet(frame, null)) return null;
        if (!frame.originalStream.getAsBoolean() || !acceptsMedia()) {
            android.util.Log.i("HubConnection", "picker-stream-changed");
            return null;
        }
        event("picker-frame");
        return frame.originalStream;
    }

    public synchronized void event(String key) {
        if (!mediaEnded || "transport-recovery".equals(key)) event(key, elapsed());
    }

    private void event(String key, long at) {
        // Picker trips and recovery can outlive the startup history window.
        if (HubSessionDiagnostics.mediaEvent(context, id, key, at)
                || (("picker-open".equals(key) || "picker-return".equals(key) || "picker-frame".equals(key)
                        || "transport-recovery".equals(key)) && isCurrent()))
            android.util.Log.i("HubStartup", "trace=" + id + " event=" + key + " elapsedMs=" + at);
    }

    synchronized long firstFrame() {
        if (!acceptsMedia()) return -1;
        // Share one timestamp across the UI and both log tags, before writing diagnostics.
        long at = elapsed();
        if (HubSessionDiagnostics.phase(context, id, "first-frame", at)) event("first-frame-rendered", at);
        return at;
    }

    public synchronized void performance(float requestedFps, float displayHz, float requestedDisplayHz, int panelModeId,
            int requestedPanelModeId, int hostPreparedFps, float receivedFps, float renderedFps, float decodeMs,
            int rttMs, int lost, int frames) {
        if (mediaEnded) return;
        HubSessionDiagnostics.performance(context, id, requestedFps, displayHz, requestedDisplayHz, panelModeId,
                requestedPanelModeId, hostPreparedFps, receivedFps, renderedFps, decodeMs, rttMs, lost, frames);
    }

    synchronized void terminated(int errorCode, long heartbeatAgeMs, int heartbeatFailures) {
        if (mediaEnded) return;
        endMedia();
        if (errorCode == com.limelight.nvstream.jni.MoonBridge.ML_ERROR_GRACEFUL_TERMINATION) return;
        HubSessionDiagnostics.terminated(context, id, errorCode, elapsed(), heartbeatAgeMs, heartbeatFailures);
    }
}
