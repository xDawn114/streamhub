package com.limelight.streamhub;

import android.app.Activity;
import android.os.SystemClock;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Desktop observation has its own worker; it cannot stall the streaming/lease heartbeat. */
public final class HubDesktopInput implements AutoCloseable {
    private final Activity activity;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private final String host, lease, deviceId;
    private final AtomicBoolean fillQueued = new AtomicBoolean();
    private volatile boolean closed, connected, filled, unsupported, hostManagedPolicy;
    private volatile boolean inputEnabled = true;

    public void setInputEnabled(boolean value) {
        inputEnabled = value;
    }

    private volatile HubControlClient client;
    private volatile Snapshot snapshot = Snapshot.UNKNOWN;
    private String lastObservation = "";
    private boolean hostFillStoppedNotified;
    private int tracedGestures, observations;

    public HubDesktopInput(Activity activity, String host, String lease) {
        this.activity = activity;
        this.host = host;
        this.lease = lease;
        deviceId = new HubStore(activity).get("deviceId", "");
        worker.scheduleWithFixedDelay(this::observe, 0, 1, TimeUnit.SECONDS);
    }

    public void connected() {
        connected = true;
    }

    private boolean current() {
        return !closed
                && connected
                && !activity.isFinishing()
                && !activity.isDestroyed()
                && deviceId.equals(new HubStore(activity).get("deviceId", ""));
    }

    private HubControlClient client() throws Exception {
        if (client == null) {
            HubControlClient candidate =
                    new HubControlClient(host, new HubStore(activity).invitation());
            JSONObject info = candidate.probeInfo();
            new HubStore(activity).rememberHostPolicy(info);
            JSONObject caps = info.optJSONObject("capabilities");
            hostManagedPolicy = caps != null && caps.optBoolean("hostManagedPolicy");
            if (caps == null || !caps.optBoolean("desktopInputState")) {
                unsupported = true;
                candidate.cancel();
                throw new java.io.IOException("unsupported");
            }
            if (closed) {
                candidate.cancel();
                throw new java.io.IOException("closed");
            }
            client = candidate;
        }
        return client;
    }

    private JSONObject body(String action) throws Exception {
        return new JSONObject()
                .put("leaseId", lease)
                .put("clientId", new HubStore(activity).clientId())
                .put("action", action);
    }

    private void observe() {
        if (!current() || unsupported) return;
        try {
            JSONObject result = client().request("session/desktop", body("status"));
            JSONObject state = result.optJSONObject("state"),
                    desktop = state == null ? null : state.optJSONObject("desktop");
            JSONObject login = state == null ? null : state.optJSONObject("login");
            boolean focused = desktop != null && desktop.optBoolean("passwordFocused");
            String loginState = loginStateForLog(login);
            snapshot = Snapshot.parse(desktop, SystemClock.elapsedRealtime());
            observation(
                    "known="
                            + snapshot.known
                            + " locked="
                            + snapshot.isLocked
                            + " focused="
                            + focused
                            + " loginState="
                            + loginState
                            + " regions="
                            + snapshot.captions.length);
            boolean locked = snapshot.locked(SystemClock.elapsedRealtime());
            if (hostManagedPolicy) {
                if (consumeHostFillStoppedNotice(locked, loginState)) {
                    activity.runOnUiThread(() -> {
                        if (current() && snapshot.locked(SystemClock.elapsedRealtime()))
                            android.widget.Toast.makeText(activity,
                                    "自动填写未完成，请在 Windows 登录界面手动解锁",
                                    android.widget.Toast.LENGTH_LONG).show();
                    });
                }
            } else if (locked && focused) fillPassword();
        } catch (Exception error) {
            observation("query-failed=" + error.getClass().getSimpleName());
        }
    }

    boolean consumeHostFillStoppedNotice(boolean locked, String loginState) {
        if (!locked || !"stopped".equals(loginState) || hostFillStoppedNotified) return false;
        hostFillStoppedNotified = true;
        return true;
    }

    static String loginStateForLog(JSONObject login) {
        if (login == null) return "missing";
        String state = login.optString("state");
        switch (state) {
            case "status":
            case "not-ready":
            case "not-configured":
            case "disabled-on-host":
            case "already-attempted":
            case "filled":
            case "stopped":
            case "unavailable":
            case "unlocked":
                return state;
            default:
                return "unknown";
        }
    }

    private void observation(String value) {
        if (observations < 32 && !value.equals(lastObservation)) {
            observations++;
            lastObservation = value;
            android.util.Log.i("HubDesktopInput", value);
        }
    }

    /** Bounded metadata only; no window titles, credentials or device/session identifiers. */
    public void traceGesture(boolean login, boolean caption, boolean nativeTouch) {
        if (tracedGestures++ >= 24) return;
        Snapshot value = snapshot;
        long now = SystemClock.elapsedRealtime();
        android.util.Log.i(
                "HubDesktopInput",
                "gesture fresh="
                        + value.fresh(now)
                        + " regions="
                        + value.captions.length
                        + " login="
                        + login
                        + " caption="
                        + caption
                        + " route="
                        + (nativeTouch ? "touch" : "mouse"));
    }

    public boolean locked() {
        return current() && snapshot.locked(SystemClock.elapsedRealtime());
    }

    public boolean captionButton(float x, float y) {
        return current() && snapshot.captionButton(x, y, SystemClock.elapsedRealtime());
    }

    public boolean taskbar(float x, float y) {
        return current() && snapshot.taskbar(x, y, SystemClock.elapsedRealtime());
    }

    /** Native-touch release gives LogonUI a moment to focus the selected password control. */
    public void touchedLoginField() {
        if (hostManagedPolicy || !locked() || !fillQueued.compareAndSet(false, true)) return;
        try {
            worker.schedule(
                    () -> {
                        try {
                            fillPassword();
                        } finally {
                            fillQueued.set(false);
                        }
                    },
                    250,
                    TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            fillQueued.set(false);
        }
    }

    private void fillPassword() {
        if (hostManagedPolicy || !inputEnabled) return;
        HubLoginSecrets secrets = new HubLoginSecrets(activity);
        if (!current() || filled || !locked() || !secrets.enabled()) return;
        try {
            // Only an explicit not-ready reply permits retry. An uncertain result must
            // never repeat a password submission or risk locking the Windows account.
            filled = true;
            JSONObject request =
                    body("login-fill")
                            .put("password", secrets.password())
                            .put("submit", secrets.submit());
            JSONObject result;
            try {
                if (!inputEnabled) return;
                result = client().request("session/desktop", request);
            } finally {
                request.remove("password");
            }
            JSONObject state = result.optJSONObject("state"),
                    login = state == null ? null : state.optJSONObject("login");
            if (login != null && "not-ready".equals(login.optString("state"))) {
                filled = false;
                return;
            }
            boolean success = login != null && login.optBoolean("filled");
            if (!success) secrets.setEnabled(false);
            activity.runOnUiThread(
                    () -> {
                        if (current())
                            android.widget.Toast.makeText(
                                            activity,
                                            success ? "密码已填写，请确认电脑登录结果" : "自动填写已暂停，请手动输入或重新设置密码",
                                            android.widget.Toast.LENGTH_LONG)
                                    .show();
                    });
        } catch (Exception ignored) {
            secrets.setEnabled(false);
            activity.runOnUiThread(
                    () -> {
                        if (current())
                            android.widget.Toast.makeText(
                                            activity,
                                            "自动填写未完成，已暂停；请手动输入密码",
                                            android.widget.Toast.LENGTH_LONG)
                                    .show();
                    });
        }
    }

    @Override
    public void close() {
        closed = true;
        snapshot = Snapshot.UNKNOWN;
        worker.shutdownNow();
        HubControlClient control = client;
        if (control != null) control.cancel();
    }

    static final class Snapshot {
        static final Snapshot UNKNOWN =
                new Snapshot(false, false, new float[0][], new float[0][], 0);
        final boolean known, isLocked;
        final float[][] captions, taskbars;
        final long observed;

        Snapshot(
                boolean known,
                boolean locked,
                float[][] captions,
                float[][] taskbars,
                long observed) {
            this.known = known;
            isLocked = locked;
            this.captions = captions;
            this.taskbars = taskbars;
            this.observed = observed;
        }

        static Snapshot parse(JSONObject data, long now) {
            if (data == null || !data.optBoolean("known")) return UNKNOWN;
            JSONArray rects = data.optJSONArray("captionButtons");
            java.util.ArrayList<float[]> valid = new java.util.ArrayList<>();
            // The host may report several visible windows. Keep enough fresh
            // regions for custom-framed apps such as Codex while retaining a
            // bounded response from the desktop helper.
            for (int i = 0; rects != null && i < Math.min(32, rects.length()); i++) {
                JSONObject rect = rects.optJSONObject(i);
                if (rect == null) continue;
                float l = (float) rect.optDouble("left", -1),
                        t = (float) rect.optDouble("top", -1),
                        r = (float) rect.optDouble("right", -1),
                        b = (float) rect.optDouble("bottom", -1);
                if (l >= 0 && t >= 0 && r <= 1 && b <= 1 && r > l && b > t && r - l < 0.5f
                        && b - t < 0.2f) valid.add(new float[] {l, t, r, b});
            }
            java.util.ArrayList<float[]> bars = new java.util.ArrayList<>();
            JSONArray taskbars = data.optJSONArray("taskbars");
            for (int i = 0; taskbars != null && i < Math.min(4, taskbars.length()); i++) {
                JSONObject rect = taskbars.optJSONObject(i);
                if (rect == null) continue;
                float l = (float) rect.optDouble("left", -1),
                        t = (float) rect.optDouble("top", -1),
                        r = (float) rect.optDouble("right", -1),
                        b = (float) rect.optDouble("bottom", -1);
                if (l >= 0
                        && t >= 0
                        && r <= 1
                        && b <= 1
                        && r > l
                        && b > t
                        && ((l == 0 || r == 1) && r - l < 0.2f
                                || (t == 0 || b == 1) && b - t < 0.2f))
                    bars.add(new float[] {l, t, r, b});
            }
            return new Snapshot(
                    true,
                    data.optBoolean("locked"),
                    valid.toArray(new float[0][]),
                    bars.toArray(new float[0][]),
                    now);
        }

        boolean fresh(long now) {
            return known && now >= observed && now - observed <= 3500;
        }

        boolean locked(long now) {
            return fresh(now) && isLocked;
        }

        boolean captionButton(float x, float y, long now) {
            if (!fresh(now) || isLocked) return false;
            for (float[] r : captions)
                if (x >= r[0] && x < r[2] && y >= r[1] && y < r[3]) return true;
            return false;
        }

        boolean taskbar(float x, float y, long now) {
            if (!fresh(now) || isLocked) return false;
            for (float[] r : taskbars)
                if (x >= r[0] && x < r[2] && y >= r[1] && y < r[3]) return true;
            return false;
        }
    }
}
