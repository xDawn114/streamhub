package com.limelight.streamhub;

import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import org.json.JSONObject;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Each stream owns a fresh lease; ending an old stream cannot tear down its replacement. */
public final class HubSessionLease {
    static final int END_ATTEMPTS = 2;
    private static final ConcurrentHashMap<String, HubSessionLease> leases =
            new ConcurrentHashMap<>();
    private static final Object endQueueGate = new Object();
    private static volatile String deferredLease;
    private static final java.util.concurrent.atomic.AtomicInteger ending =
            new java.util.concurrent.atomic.AtomicInteger();
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private final java.util.concurrent.ExecutorService reporter =
            Executors.newSingleThreadExecutor();
    private final HubStore store;
    private final Context context;
    private volatile String host;
    private final String leaseId, mode, requestId;
    private final HubSessionEndQueue.Owner owner;
    private final HubSessionTiming timing;
    private int preparedTabletFps;
    private int pendingWirelessCap;
    private String pendingTabletSize;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicReference<Reconnect> offered = new AtomicReference<>();
    private final AtomicBoolean reportPending = new AtomicBoolean();
    private volatile HubStartupTrace startupTrace;
    private final ConcurrentHashMap<String, Long> mediaStageStarts = new ConcurrentHashMap<>();
    private volatile HubControlClient control;
    private String controlHost;
    private volatile boolean userExit;
    private boolean recoveryOffered;
    private boolean viewOnly;
    private volatile long lastHeartbeatAt;
    private String lastHeartbeatHost; // Guarded by timing together with the reply timestamp.
    private volatile int heartbeatFailures;
    private String lastHeartbeatFailureStage;
    private String previousTimeoutHost;
    private volatile String stalledHeartbeatHost;
    private int desktopConfigureFailures;

    public void userExit() {
        synchronized (timing) {
            userExit = true;
            startupTrace.endMedia();
        }
    }

    public boolean isActiveVideo(HubStartupTrace source) {
        return source == startupTrace && !closed.get() && !userExit;
    }

    // A new media connection in the same lease must not silently restore control.
    public boolean allowsInput(HubStartupTrace source) {
        synchronized (timing) {
            return isActiveVideo(source) && !viewOnly;
        }
    }

    public boolean setViewOnly(HubStartupTrace source, boolean value) {
        synchronized (timing) {
            if (!isActiveVideo(source)) return false;
            viewOnly = value;
            return true;
        }
    }

    public enum StopSource {
        ROTATION("rotation"), RESOLUTION("resolution"), DESTROY("destroy"), FINISHING("finishing"), STOP("stop"),
        STAGE_FAILED("stage-failed"), NATIVE_GRACEFUL("native-graceful"),
        NATIVE_ERROR("native-error"), RECOVERY("transport-recovery"), SURFACE("surface");

        private final String label;
        StopSource(String label) { this.label = label; }
    }

    public void stopRequested(HubStartupTrace source, StopSource entry) {
        synchronized (timing) {
            if (source != startupTrace || closed.get()) return;
            source.endMedia();
        }
        android.util.Log.i("HubConnection", "stream-stop source=" + entry.label + " userExit=" + userExit);
    }

    private boolean lockConfigured, lockSupported, hostManagedPolicy;
    private volatile boolean remoteBackendRelease;
    private boolean readyEvidence, fastPrivacyHeartbeat, boundedPrivacyHeartbeat;

    private HubSessionLease(
            Context context,
            String host,
            String leaseId,
            String mode,
            String requestId,
            long started) {
        this.context = context.getApplicationContext();
        store = new HubStore(this.context);
        this.host = host;
        this.leaseId = leaseId;
        this.mode = mode;
        this.requestId = requestId;
        this.timing = new HubSessionTiming(started);
        this.owner = owner(store);
        this.startupTrace = new HubStartupTrace(this.context, started);
    }

    /** Tablet still uses media quit; remote cleanup is owned by the host lease. */
    public static boolean active() {
        return !leases.isEmpty();
    }

    static boolean bindingChangeBlocked(Context context) {
        // A new revision would invalidate the exact-owner retry of an unfinished end.
        android.content.SharedPreferences preferences =
                context.getSharedPreferences("streamhub-session-cleanup", Context.MODE_PRIVATE);
        return active() || ending.get() != 0 || !cleanupRecord(preferences).isEmpty();
    }

    private static String cleanupRecord(android.content.SharedPreferences preferences) {
        return preferences.getString("pendingRemoteEnd", preferences.getString("activeRemoteEnd", ""));
    }

    public static boolean shouldQuitBackend(
            boolean managed, String mode, boolean quitOnStop, boolean rotating) {
        return !rotating && (managed ? "tablet".equals(mode) : quitOnStop);
    }

    public static HubSessionLease start(Context context, Intent intent) {
        return start(
                context,
                intent.getStringExtra(com.limelight.Game.EXTRA_HOST),
                intent.getStringExtra("HubLeaseId"),
                intent.getStringExtra(com.limelight.Game.EXTRA_STREAMHUB_MODE),
                intent.getStringExtra("HubRequestId"),
                intent.getLongExtra("HubConnectionStartedAt", SystemClock.elapsedRealtime()));
    }

    public static HubSessionLease start(
            Context context,
            String host,
            String leaseId,
            String mode,
            String requestId,
            long started) {
        if (leaseId == null || leaseId.isEmpty() || host == null || host.isEmpty()) return null;
        HubSessionLease candidate =
                new HubSessionLease(
                        context, host, leaseId, mode, requestId == null ? "" : requestId, started);
        HubSessionLease existing = leases.putIfAbsent(leaseId, candidate);
        if (existing != null) {
            candidate.worker.shutdown();
            candidate.reporter.shutdown();
            existing.host = host;
            existing.beginConnection(started);
            return existing;
        }
        HubFileService.sessionChanged();
        candidate.worker.scheduleAtFixedRate(candidate::heartbeat, 0, 1, TimeUnit.SECONDS);
        return candidate;
    }

    private synchronized HubControlClient client(String destination) throws Exception {
        if (control == null || !destination.equals(controlHost)) {
            HubControlClient candidate = scopedClient(destination);
            JSONObject info = candidate.probeInfo();
            store.rememberHostPolicy(info);
            JSONObject caps = info.optJSONObject("capabilities");
            hostManagedPolicy = caps != null && caps.optBoolean("hostManagedPolicy");
            remoteBackendRelease = supportsBackendRelease(info);
            lockSupported = caps != null && caps.optBoolean("remoteDesktopLock");
            readyEvidence = caps != null && caps.optBoolean("liveSessionState");
            fastPrivacyHeartbeat = caps != null && caps.optBoolean("fastPrivacyHeartbeat");
            boundedPrivacyHeartbeat = caps != null && caps.optBoolean("boundedPrivacyHeartbeat");
            control = candidate;
            controlHost = destination;
        }
        return control;
    }

    private JSONObject body() throws Exception {
        JSONObject result =
                new JSONObject()
                        .put("leaseId", leaseId)
                        .put("mode", mode)
                        .put("clientId", owner.client);
        // Old PC versions reject unknown fields; send readiness only after negotiation.
        if (readyEvidence) result.put("streamReady", timing.mediaConnected());
        if (fastPrivacyHeartbeat && "remote".equals(mode)) result.put("fastPrivacyHeartbeat", true);
        if (boundedPrivacyHeartbeat && "remote".equals(mode))
            result.put("boundedPrivacyHeartbeat", true);
        return result;
    }

    private static boolean timedOut(Exception error) {
        return error instanceof SocketTimeoutException
                || (error instanceof InterruptedIOException && "timeout".equals(error.getMessage()));
    }

    public int startupBitrateKbps(HubStartupTrace video, String route, boolean manual, int requested) {
        // There are no decoder samples yet. Use the existing stable WAN budget only on a stalled route.
        if (manual || !"remote".equals(mode) || !"remote".equals(route) || !isActiveVideo(video)
                || !host.equals(stalledHeartbeatHost) || timing.mediaConnected()) return requested;
        int limit = HubTransportPolicy.bitrateCap("stable", route, false);
        if (requested > limit)
            android.util.Log.i("HubConnection", "event=stalled-launch requestedKbps=" + requested + " limitKbps=" + limit);
        return Math.min(requested, limit);
    }

    private void heartbeat() {
        if (closed.get()) return;
        String destination = host;
        String stage = "client-probe";
        long stageStarted = SystemClock.elapsedRealtime();
        try {
            HubControlClient heartbeatClient = client(destination);
            stage = "heartbeat";
            stageStarted = SystemClock.elapsedRealtime();
            heartbeatClient.requestHeartbeat(body());
            stalledHeartbeatHost = previousTimeoutHost = null;
            synchronized (timing) {
                lastHeartbeatHost = destination;
                lastHeartbeatAt = SystemClock.elapsedRealtime();
            }
            if (heartbeatFailures > 0 && !closed.get()) {
                android.util.Log.i("HubConnection", "heartbeat-recovered failures=" + heartbeatFailures
                        + " elapsedMs=" + Math.max(0, lastHeartbeatAt - stageStarted));
            }
            heartbeatFailures = 0;
            lastHeartbeatFailureStage = null;
        } catch (Exception error) {
            String timeoutHost = "heartbeat".equals(stage) && timedOut(error) ? destination : null;
            stalledHeartbeatHost = destination.equals(previousTimeoutHost) ? timeoutHost : null;
            previousTimeoutHost = timeoutHost;
            heartbeatFailures++;
            if (!stage.equals(lastHeartbeatFailureStage) || heartbeatFailures % 10 == 0)
                logFailure("heartbeat", heartbeatFailures, stage, stageStarted, error);
            lastHeartbeatFailureStage = stage;
            return;
        }
        if (!timing.connectionReported()
                && !requestId.isEmpty()
                && timing.mediaConnected()
                && reportPending.compareAndSet(false, true)) {
            try {
                reporter.execute(
                        () -> {
                            try {
                                reportConnected();
                            } finally {
                                reportPending.set(false);
                            }
                        });
            } catch (java.util.concurrent.RejectedExecutionException ignored) {
                reportPending.set(false);
            }
        }
        if (lockSupported && !hostManagedPolicy && "remote".equals(mode)
                && !lockConfigured && timing.mediaConnected()) configureDesktop();
    }

    private void configureDesktop() {
        long started = SystemClock.elapsedRealtime();
        try {
            boolean enabled = context.getSharedPreferences("streamhub_controls", Context.MODE_PRIVATE)
                    .getBoolean("lock_on_exit", false);
            client(host).request(
                    "session/desktop",
                    new JSONObject()
                            .put("leaseId", leaseId)
                            .put("clientId", store.clientId())
                            .put("action", "configure")
                            .put("enabled", enabled));
            lockConfigured = true;
        } catch (Exception error) {
            desktopConfigureFailures++;
            if (desktopConfigureFailures == 1 || desktopConfigureFailures % 10 == 0)
                logFailure("desktop-configure", desktopConfigureFailures, "desktop-configure", started, error);
        }
    }

    private void logFailure(String operation, int failures, String stage, long started, Exception error) {
        android.util.Log.w(
                "HubConnection",
                operation + " failures=" + failures + " stage=" + stage
                        + " elapsedMs=" + Math.max(0, SystemClock.elapsedRealtime() - started)
                        + " desiredRoute=" + HubRoutes.type(host)
                        + " type=" + error.getClass().getSimpleName());
    }

    public void terminated(HubStartupTrace source, int errorCode) {
        // The native thread can finish before the UI processes an already queued first frame.
        synchronized (timing) {
            if (!isActiveVideo(source)) return;
            source.terminated(
                    errorCode,
                    lastHeartbeatAt == 0
                            ? -1
                            : Math.max(0, SystemClock.elapsedRealtime() - lastHeartbeatAt),
                    heartbeatFailures);
        }
    }

    public void connected() {
        if (closed.get()) return;
        if (timing.markMediaConnected())
            android.util.Log.i(
                    "HubConnection",
                    "video-ready elapsedMs=" + timing.elapsed(SystemClock.elapsedRealtime()));
        try {
            worker.execute(this::heartbeat);
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
        }
    }

    public void mediaStageStarted(String key) {
        if (!closed.get()) mediaStageStarts.put(key, timing.elapsed(SystemClock.elapsedRealtime()));
    }

    public void mediaStageCompleted(String key) {
        if (closed.get()) return;
        Long started = mediaStageStarts.remove(key);
        if (started != null)
            HubSessionDiagnostics.mediaStage(
                    context,
                    key,
                    Math.max(0, timing.elapsed(SystemClock.elapsedRealtime()) - started));
    }

    public void mediaEvent(String key) {
        if (!closed.get())
            HubSessionDiagnostics.mediaEvent(
                    context, key, timing.elapsed(SystemClock.elapsedRealtime()));
    }

    public HubStartupTrace startupTrace() {
        return startupTrace;
    }

    /** The original stream owns cleanup until the replacement takes over. */
    public final class Reconnect {
        private final String ticket = java.util.UUID.randomUUID().toString();
        private final long recoverUntil;
        private final int wirelessCap;
        private HubStartupTrace generation;
        private boolean stopped, abandoned, delivered;

        private Reconnect(HubStartupTrace generation, boolean recovery, int wirelessCap) {
            this.generation = generation;
            this.wirelessCap = wirelessCap;
            recoverUntil = recovery ? SystemClock.elapsedRealtime() + 15_000 : 0;
        }

        public boolean recovering() { return recoverUntil != 0; }

        int tabletFps() { synchronized (timing) { return preparedTabletFps; } }
        int wirelessCap() { return wirelessCap; }

        long recoveryRemainingMs() {
            return Math.max(0, recoverUntil - SystemClock.elapsedRealtime());
        }

        private synchronized boolean canRestore() {
            return stopped && !abandoned && !delivered && !closed.get() && generation == startupTrace
                    && !userExit && recoveryRemainingMs() > 0 && sameOwner(owner, owner(store));
        }

        // A reachable PC alone is not permission to resume. Confirm the old lease on the
        // verified route, after native stop and immediately before submitting a new job.
        boolean confirmRecovery(HubControlClient destination) throws Exception {
            if (!canRestore()) return false;
            destination.requestHeartbeat(body());
            return canRestore();
        }

        public void attach(Intent intent) {
            intent.putExtra("HubLeaseId", leaseId).putExtra("HubReconnectTicket", ticket);
        }

        String leaseId() { return leaseId; }

        synchronized String liveHost(String binding) {
            synchronized (timing) {
                // Heartbeats run once per second. Never extend a route on a delayed or failed reply.
                if (!stopped || abandoned || delivered || closed.get() || generation != startupTrace
                        || !owner.revision.equals(binding) || !host.equals(lastHeartbeatHost)
                        || heartbeatFailures != 0 || SystemClock.elapsedRealtime() - lastHeartbeatAt >= 3000)
                    return null;
                return host;
            }
        }

        synchronized HubSessionLease resume(String destination, long started) {
            synchronized (timing) {
                if (!stopped || abandoned || delivered || closed.get() || generation != startupTrace)
                    throw new java.util.concurrent.CancellationException("画面切换已过期，请重新连接。");
                host = destination;
                beginConnection(started);
                generation = startupTrace;
                return HubSessionLease.this;
            }
        }

        // Cancellation can precede the native stop. The second event performs cleanup.
        public synchronized boolean nativeStopped() {
            stopped = true;
            return abandoned;
        }

        synchronized void delivered() { delivered = true; }

        public void abandon() {
            synchronized (this) {
                if (abandoned || delivered) return;
                abandoned = true;
                offered.compareAndSet(this, null);
                if (!stopped) return;
            }
            endStoppedStream();
        }

        public void endStoppedStream() {
            end(true, generation);
        }
    }

    public Reconnect offerReconnect(HubStartupTrace source) {
        return offerReconnect(source, 0);
    }

    public Reconnect offerReconnect(HubStartupTrace source, int wirelessCap) {
        synchronized (timing) {
            // A queued resize or turn must not take a terminated stream's recovery slot.
            if (source != startupTrace || closed.get() || source.mediaEnded()) return null;
            if (wirelessCap != 0 && (!"tablet".equals(mode) || !timing.hasFrame()
                    || (wirelessCap != 60 && wirelessCap != 90))) return null;
            Reconnect next = new Reconnect(source, false, wirelessCap);
            return offered.compareAndSet(null, next) ? next : null;
        }
    }

    public Reconnect offerRecovery(HubStartupTrace source, int error) {
        if (!transportInterrupted(error)) return null;
        synchronized (timing) {
            if (source != startupTrace || !source.isCurrent() || closed.get() || userExit || recoveryOffered
                    || !timing.mediaConnected() || !timing.hasFrame() || owner.revision.isEmpty()
                    || !sameOwner(owner, owner(store))) return null;
            Reconnect next = new Reconnect(source, true, 0);
            if (!offered.compareAndSet(null, next)) return null;
            recoveryOffered = true;
            source.event("transport-recovery");
            return next;
        }
    }

    public static boolean transportInterrupted(int code) {
        // The native transport reports -1 on an ENet disconnect timeout. Never treat a host
        // stop, a rejected start, protected content or a decoder failure as a network retry.
        return code == -1 || code > 0 && (code == android.system.OsConstants.ETIMEDOUT
                || code == android.system.OsConstants.ECONNRESET || code == android.system.OsConstants.EPIPE
                || code == android.system.OsConstants.EHOSTUNREACH || code == android.system.OsConstants.ENETUNREACH
                || code == android.system.OsConstants.ENETDOWN);
    }

    static Reconnect takeReconnect(Intent intent) {
        String id = intent.getStringExtra("HubLeaseId");
        HubSessionLease lease = id == null ? null : leases.get(id);
        if (lease == null || lease.closed.get()) return null;
        Reconnect next = lease.offered.get();
        String request = intent.getStringExtra("HubRequestId");
        if (next == null || next.generation != lease.startupTrace
                || !next.ticket.equals(intent.getStringExtra("HubReconnectTicket"))
                || !lease.mode.equals(intent.getStringExtra("HubReconnectMode"))
                || !lease.requestId.equals(request == null ? "" : request)) return null;
        return lease.offered.compareAndSet(next, null) ? next : null;
    }

    void prepareTabletMode(JSONObject request, JSONObject ready, boolean manual, int wirelessCap) {
        synchronized (timing) {
            pendingWirelessCap = wirelessCap;
            // A turn or automatic recovery stays within the last negotiated rate, even after first frame.
            int requested = request.optInt("refreshRate", 60);
            int prepared = ready.optInt("fps");
            preparedTabletFps = prepared >= 24 ? Math.min(requested, prepared) : requested;
            int width = ready.optInt("width"), height = ready.optInt("height");
            boolean remembered = store.hasTabletOverride();
            boolean exact = width == request.optInt("width") && height == request.optInt("height")
                    && HubStreamResolution.valid(width, height, ready.optInt("fps"));
            pendingTabletSize = (manual || remembered) && exact
                    ? Math.max(width, height) + "x" + Math.min(width, height) : "auto";
            // If the decoder exits before the first frame, the next connection starts at balanced.
            if (remembered) store.saveTabletSize(owner.revision, "auto");
        }
    }

    /** Return the first accepted render time, or -1 for a duplicate or retired video. */
    public long firstFrame(HubStartupTrace source) {
        synchronized (timing) {
            if (!isActiveVideo(source) || timing.hasFrame()) return -1;
            long elapsed = source.firstFrame();
            if (elapsed < 0) return -1;
            timing.markFirstFrame();
            if (pendingTabletSize != null) {
                store.saveTabletSize(owner.revision, pendingTabletSize);
                pendingTabletSize = null;
                if (pendingWirelessCap != 0 && sameOwner(owner, owner(store)))
                    HubQualitySettings.saveWirelessFps(store, pendingWirelessCap == 90 ? 1 : 0);
                pendingWirelessCap = 0;
            }
            android.util.Log.i("HubConnection", "first-frame-rendered elapsedMs=" + elapsed);
            return elapsed;
        }
    }

    /** Reset only the per-video timing state; the host lease and heartbeat remain alive. */
    void beginConnection(long started) {
        synchronized (timing) {
            if (!closed.get() && timing.begin(started)) {
                pendingTabletSize = null;
                pendingWirelessCap = 0;
                startupTrace.endMedia();
                startupTrace = new HubStartupTrace(context, started);
                mediaStageStarts.clear();
                android.util.Log.i("HubConnection", "video-generation-start elapsedMs=0");
            }
        }
    }

    private void reportConnected() {
        long generation = timing.pendingReportGeneration();
        if (closed.get() || requestId.isEmpty() || generation < 0) return;
        try {
            JSONObject answer =
                    client(host).requestLease(
                                    "requests/" + requestId + "/respond",
                                    new JSONObject()
                                            .put("clientId", store.clientId())
                                            .put("action", "connected")
                                            .put("message", "视频连接已建立"));
            JSONObject request = answer.optJSONObject("request");
            String state = request == null ? "" : request.optString("state");
            // The server returns terminal requests unchanged. Stop reporting
            // those too: retries may confirm a connection, never revive it.
            if ("connected".equals(state)
                    || "cancelled".equals(state)
                    || "expired".equals(state)
                    || "failed".equals(state)
                    || "rejected".equals(state)) timing.markConnectionReported(generation);
        } catch (Exception ignored) {
        }
    }

    /** An unused prepared lease must not close a backend application. */
    public void end() {
        end(false, null);
    }

    /** Called after this activity has finished stopping native streaming. */
    public void endAfterStream() {
        end(true, null);
    }

    private void end(boolean streamAttempted, HubStartupTrace expected) {
        synchronized (timing) {
            if (expected != null && expected != startupTrace) return;
            if (!closed.compareAndSet(false, true)) return;
            startupTrace.endMedia();
        }
        ending.incrementAndGet();
        if (leases.remove(leaseId, this)) HubFileService.sessionChanged();
        String destination = host;
        boolean stalled = !userExit && destination.equals(stalledHeartbeatHost);
        worker.shutdownNow();
        reporter.shutdownNow();
        // End has its own request so cancelling a heartbeat cannot cancel cleanup.
        boolean releaseBackend = streamAttempted && "remote".equals(mode) && remoteBackendRelease;
        try {
            if (!sameOwner(owner, owner(store)))
                throw new IllegalStateException("Binding changed before session cleanup");
            if (!streamAttempted && "remote".equals(mode)) {
                synchronized (endQueueGate) {
                    endQueue(context, true).discardUnused(owner, leaseId);
                }
            }
            if (releaseBackend) {
                synchronized (endQueueGate) {
                    endQueue(context, false).remember(owner, leaseId, userExit);
                    deferredLease = null;
                    HubControlClient cleanup = scopedClient(destination);
                    for (int attempt = 1; attempt <= END_ATTEMPTS; attempt++) {
                        long started = SystemClock.elapsedRealtime();
                        try {
                            endQueue(context, false).retry(owner, true,
                                    body -> cleanup.requestSessionEnd(body, stalled), () -> {});
                            return;
                        } catch (Exception error) {
                            // The exact lease is durable. Let discovery select the next route before retrying.
                            if (stalled && timedOut(error) && attempt < END_ATTEMPTS) {
                                deferredLease = leaseId;
                                logFailure("remote-end", attempt, "deferred-until-discovery", started, error);
                                return;
                            }
                            if (attempt == END_ATTEMPTS)
                                android.util.Log.w(
                                        "HubConnection",
                                        "Remote backend cleanup pending; retained exact lease for retry");
                        }
                    }
                }
                return;
            }
            HubControlClient cleanup = scopedClient(destination);
            for (int attempt = 1; attempt <= END_ATTEMPTS; attempt++) {
                try {
                    JSONObject end = body();
                    if (lockSupported) {
                        end.put("exitReason", userExit ? "user" : "internal");
                        if (!hostManagedPolicy)
                            end.put(
                                    "lockOnExit",
                                    context.getSharedPreferences(
                                                    "streamhub_controls", Context.MODE_PRIVATE)
                                            .getBoolean("lock_on_exit", false));
                    }
                    cleanup.requestSessionEnd(end, stalled);
                    break;
                } catch (Exception e) {
                    if (attempt == END_ATTEMPTS)
                        android.util.Log.w(
                                "HubConnection", "Lease cleanup deferred to host expiry");
                }
            }
        } catch (Exception error) {
            android.util.Log.w(
                    "HubConnection",
                    "Lease cleanup not confirmed; host ownership was not bypassed");
        } finally {
            ending.decrementAndGet();
        }
    }

    static boolean supportsBackendRelease(JSONObject info) {
        JSONObject caps = info.optJSONObject("capabilities");
        return caps != null && caps.optBoolean("remoteBackendRelease");
    }

    void rememberCapabilities(JSONObject info) throws Exception {
        remoteBackendRelease = supportsBackendRelease(info);
        if (!remoteBackendRelease || !"remote".equals(mode)) return;
        // A killed process never runs endAfterStream. Save the exact owner before
        // handing off to video, without treating this as a user-requested exit.
        synchronized (endQueueGate) {
            if (closed.get() || !sameOwner(owner, owner(store)))
                throw new java.io.IOException("会话已经变更，请重新连接。");
            endQueue(context, true).remember(owner, leaseId, false);
        }
    }

    private HubControlClient scopedClient(String destination) throws Exception {
        // Match identity and capture immutable transport trust atomically with
        // binding edits. A later edit cannot substitute the new PC's credentials.
        synchronized (HubStore.class) {
            if (!sameOwner(owner, owner(store)))
                throw new IllegalStateException("Binding changed before lease request");
            return new HubControlClient(destination, store.invitation());
        }
    }

    private static HubSessionEndQueue.Owner owner(HubStore store) {
        return new HubSessionEndQueue.Owner(
                store.get("deviceId", ""), store.clientId(), store.get("bindingRevision", ""));
    }

    private static boolean sameOwner(HubSessionEndQueue.Owner a, HubSessionEndQueue.Owner b) {
        return a.device.equals(b.device)
                && a.client.equals(b.client)
                && a.revision.equals(b.revision);
    }

    private static HubSessionEndQueue endQueue(Context context, boolean live) {
        android.content.SharedPreferences preferences =
                context.getSharedPreferences("streamhub-session-cleanup", Context.MODE_PRIVATE);
        return new HubSessionEndQueue(
                new HubSessionEndQueue.Storage() {
                    @Override
                    public String read() {
                        return live ? preferences.getString("activeRemoteEnd", "") : cleanupRecord(preferences);
                    }

                    @Override
                    public boolean write(String value) {
                        // A late preparation cancellation cannot supersede a pending end.
                        if (live && !preferences.getString("pendingRemoteEnd", "").isEmpty()) return false;
                        android.content.SharedPreferences.Editor edit = preferences.edit()
                                .remove("pendingRemoteEnd").remove("activeRemoteEnd");
                        if (!value.isEmpty())
                            edit.putString(live ? "activeRemoteEnd" : "pendingRemoteEnd", value);
                        return edit.commit();
                    }
                });
    }

    // Only the interrupted end can arm this one-shot retry. BUSY is not proof of ownership.
    static void retryDeferredEnd(Context context, HubControlClient control, JSONObject info,
            HubSessionEndQueue.Cancellation cancellation) throws Exception {
        if (deferredLease == null || info.optBoolean("connectionsPaused") || !supportsBackendRelease(info)) return;
        JSONObject remote = info.optJSONObject("remote");
        if (remote == null || !Boolean.TRUE.equals(remote.opt("healthy"))
                || !Boolean.TRUE.equals(remote.opt("backendBusy"))
                || !Boolean.FALSE.equals(remote.opt("streaming"))
                || !Boolean.FALSE.equals(remote.opt("backendReleasePending"))) return;
        synchronized (endQueueGate) {
            if (deferredLease == null || active() || ending.get() != 0) return;
            cancellation.check();
            HubSessionEndQueue.Owner current = owner(new HubStore(context));
            HubSessionEndQueue queue = endQueue(context, false);
            if (current.revision.isEmpty() || !current.device.equals(info.optString("deviceId"))
                    || !queue.matchesInternalEnd(current, deferredLease)) return;
            deferredLease = null;
            if (queue.retry(current, true, control::requestSessionEnd, cancellation))
                android.util.Log.i("HubConnection", "event=remote-end-receipt source=presence");
        }
    }

    static boolean retryPending(
            Context context,
            HubControlClient control,
            JSONObject info,
            HubSessionEndQueue.Cancellation cancellation)
            throws Exception {
        synchronized (endQueueGate) {
            if (active() || ending.get() != 0)
                throw new java.io.IOException("上次连接尚未结束，请稍后重试。");
            HubSessionEndQueue.Owner current = owner(new HubStore(context));
            if (!current.device.equals(info.optString("deviceId")))
                throw new IllegalStateException("Binding changed before session cleanup");
            deferredLease = null;
            return endQueue(context, false).retry(current, supportsBackendRelease(info),
                    body -> confirmPendingEnd(control, body, cancellation), cancellation);
        }
    }

    private static void confirmPendingEnd(HubControlClient control, JSONObject body,
            HubSessionEndQueue.Cancellation cancellation) throws Exception {
        try {
            control.requestSessionEnd(body);
        } catch (HubFileRetryPolicy.HttpFailure conflict) {
            // Only this response proves close was acknowledged. The host can
            // recheck FREE for this exact lease without closing twice.
            if (conflict.status != 409 || !"串流应用关闭已确认，但电脑仍未确认空闲，请重试结束请求。"
                    .equals(conflict.getMessage())) throw conflict;
            cancellation.check();
            control.requestSessionEnd(body);
        }
    }

    public static void endPrepared(
            Context context, String host, String leaseId, String mode, String requestId) {
        HubSessionLease lease = leases.get(leaseId);
        if (lease == null)
            lease =
                    new HubSessionLease(
                            context, host, leaseId, mode, requestId, SystemClock.elapsedRealtime());
        lease.end();
    }
}
