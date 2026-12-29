package com.limelight.streamhub;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import com.limelight.Game;
import org.json.JSONArray;
import org.json.JSONObject;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** User-enabled receiver. Background requests use notifications, never unsolicited activity launches. */
public final class HubReceiverService extends Service {
    public interface Listener {
        void requestChanged(JSONObject request);
    }

    public interface Completion {
        void complete(Exception error);
    }

    public static final String EXTRA_REQUEST = "HubPcRequest";
    private static final String CHANNEL = "hub-display-receiver";
    private static final int NOTIFICATION = 18410;
    private static volatile HubReceiverService instance;
    private static volatile Listener listener;
    private static volatile JSONObject currentRequest;
    private static volatile String requestBindingRevision = "";
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private HubStore store;
    private HubControlClient control;
    private String selectedHost = "", suppressedId = "", acceptedId = "";
    private String notifiedId = "";
    private PendingIntent review;
    private volatile boolean stopped;
    private long nextDiscoveryAt;

    static boolean streamBusy() {
        Game game = Game.instance;
        return HubSessionLease.active() || Game.isHubConnectionStopping()
                || (game != null && !game.isDestroyed());
    }

    public static void listen(Listener value) {
        listener = value;
        HubReceiverService service = instance;
        if (service == null) {
            if (value != null) value.requestChanged(null);
        } else if (value == null) {
            // Home pauses after the lease is prepared. Revoke the old review before Game resumes.
            service.refreshNotification();
        } else {
            service.main.post(() -> {
                if (listener == value && !service.stopped && !service.refreshNotification())
                    value.requestChanged(streamBusy() ? null : current(service));
            });
        }
    }

    public static void enable(Context context, boolean enabled) {
        new HubStore(context).put("receiverEnabled", Boolean.toString(enabled));
        Intent intent = new Intent(context, HubReceiverService.class);
        if (!enabled) context.stopService(intent);
        else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            context.startForegroundService(intent);
        else context.startService(intent);
    }

    public static boolean isEnabled(Context context) {
        return "true".equals(new HubStore(context).get("receiverEnabled", "false"));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        store = new HubStore(this);
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            manager.createNotificationChannel(
                    new NotificationChannel(
                            CHANNEL, "电脑副屏请求", NotificationManager.IMPORTANCE_DEFAULT));
        startForeground(NOTIFICATION, notification(null, false));
        worker.scheduleWithFixedDelay(this::poll, 0, 2500, TimeUnit.MILLISECONDS);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!isEnabled(this) || !store.bound()) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (intent != null && "reject".equals(intent.getAction())) {
            String id = intent.getStringExtra("requestId");
            if (id != null) respond(this, id, "reject", error -> {});
        }
        return START_STICKY;
    }

    private String transportRevision = "";
    private String bindingRevision = "";

    private HubControlClient connectCandidate(String host, String revision) throws Exception {
        String expected, binding;
        HubControlClient candidate;
        synchronized (HubStore.class) {
            expected = store.get("deviceId", "");
            binding = store.get("bindingRevision", "");
            candidate = new HubControlClient(host, store.invitation());
        }
        try {
            JSONObject info = candidate.probeInfo();
            if (!expected.isEmpty() && !expected.equals(info.optString("deviceId"))) {
                candidate.cancel();
                return null;
            }
            synchronized (HubStore.class) {
                if (!revision.equals(store.get("transportRevision", ""))
                        || !binding.equals(store.get("bindingRevision", "")))
                    throw new java.util.concurrent.CancellationException("连接电脑或通道已改变。");
                store.mergeAddresses(info.optJSONArray("addresses"), host);
                JSONObject capabilities = info.optJSONObject("capabilities");
                store.put(
                    "hostDeviceMetadata",
                    capabilities != null && capabilities.optBoolean("deviceMetadata")
                            ? "true"
                            : "false");
                store.put(
                    "hostPcRequestAutoOrientation",
                    capabilities != null && capabilities.optBoolean("pcRequestAutoOrientation")
                            ? "true"
                            : "false");
            }
            return candidate;
        } catch (Exception error) {
            candidate.cancel();
            throw error;
        }
    }

    /** Recover a changed LAN/USB address without waiting for the user to reopen the binding page. */
    private List<String> discoverLanHosts() {
        long now = SystemClock.elapsedRealtime();
        if (now < nextDiscoveryAt || stopped || "manual".equals(store.transport().provider))
            return Collections.emptyList();
        nextDiscoveryAt = now + 10000;
        CountDownLatch found = new CountDownLatch(1);
        Set<String> addresses = Collections.synchronizedSet(new LinkedHashSet<>());
        HubLanDiscovery discovery = new HubLanDiscovery(this);
        try {
            main.post(
                    () -> {
                        if (stopped || Thread.currentThread().isInterrupted()) return;
                        discovery.start(
                                (devices, message) -> {
                                    for (HubLanDiscovery.Device device : devices)
                                        if (device != null
                                                && HubRoutes.isUsableIpv4(device.address))
                                            addresses.add(device.address);
                                    if (!addresses.isEmpty()) found.countDown();
                                });
                    });
            found.await(2500, TimeUnit.MILLISECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        } finally {
            main.post(discovery::stop);
        }
        synchronized (addresses) {
            return new ArrayList<>(addresses);
        }
    }

    private HubControlClient connect() throws Exception {
        String revision = store.get("transportRevision", "");
        String binding = store.get("bindingRevision", "");
        if (!revision.equals(transportRevision) || !binding.equals(bindingRevision)) {
            if (control != null) control.cancel();
            control = null;
            selectedHost = "";
            transportRevision = revision;
            bindingRevision = binding;
            suppressedId = acceptedId = "";
            currentRequest = null;
            main.post(this::refreshNotification);
        }
        if (control != null) return control;
        List<String> candidates = store.candidates("auto");
        Exception failure = null;
        for (String host : candidates) {
            if (stopped) return null;
            try {
                HubControlClient candidate = connectCandidate(host, revision);
                if (candidate != null) {
                    selectedHost = host;
                    control = candidate;
                    return control;
                }
            } catch (java.util.concurrent.CancellationException e) {
                throw e;
            } catch (Exception e) {
                failure = e;
            }
        }
        for (String host : discoverLanHosts()) {
            if (candidates.contains(host) || stopped) continue;
            try {
                HubControlClient candidate = connectCandidate(host, revision);
                if (candidate != null) {
                    selectedHost = host;
                    control = candidate;
                    return control;
                }
            } catch (java.util.concurrent.CancellationException e) {
                throw e;
            } catch (Exception e) {
                failure = e;
            }
        }
        if (failure != null) throw failure;
        throw new java.io.IOException("电脑尚未在线");
    }

    private void poll() {
        if (stopped || !store.bound()) return;
        try {
            HubControlClient client = connect();
            if (client == null) return;
            JSONObject body =
                    HubDisplayCapabilities.describeTablet(this, 0, "auto")
                            .put("clientId", store.clientId())
                            .put("name", Build.MODEL)
                            .put("orientations", new JSONArray(new int[] {0, 90, 180, 270}));
            // Older hosts reject unknown JSON fields. Only newer hosts advertise this field.
            if (store.get("hostDeviceMetadata", "false").equals("true"))
                body.put(
                        "deviceType",
                        getResources().getConfiguration().smallestScreenWidthDp >= 600
                                ? "tablet"
                                : "phone");
            if (store.get("hostPcRequestAutoOrientation", "false").equals("true"))
                body.put("automaticOrientation", true);
            JSONObject request = client.request("receiver/poll", body).optJSONObject("request");
            if (stopped || !transportRevision.equals(store.get("transportRevision", ""))
                    || !bindingRevision.equals(store.get("bindingRevision", ""))) return;
            if (request == null || !acceptedId.equals(request.optString("id"))
                    || !"accepted".equals(request.optString("state"))) acceptedId = "";
            if (request != null && suppressedId.equals(request.optString("id"))) request = null;
            synchronized (HubStore.class) {
                if (!bindingRevision.equals(store.get("bindingRevision", ""))) return;
                currentRequest = request;
                requestBindingRevision = bindingRevision;
            }
        } catch (Exception ignored) {
            HubControlClient failed = control;
            control = null;
            if (failed != null) failed.cancel();
        } finally {
            main.post(this::refreshNotification);
        }
    }

    private boolean refreshNotification() {
        if (stopped) return false;
        JSONObject request = current(this);
        String id = request == null ? "" : request.optString("id");
        boolean canReview = request != null && !streamBusy();
        if (id.equals(notifiedId) && canReview == (review != null)) return false;
        notifiedId = id;
        if (review != null) review.cancel();
        review = null;
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE))
                .notify(NOTIFICATION, notification(request, canReview));
        if (listener != null) listener.requestChanged(canReview ? request : null);
        return true;
    }

    static JSONObject current(Context context) {
        synchronized (HubStore.class) {
            JSONObject request = currentRequest;
            if (request == null || !"waiting".equals(request.optString("state"))
                    || request.optString("id").isEmpty()
                    || !requestBindingRevision.equals(new HubStore(context).get("bindingRevision", "")))
                return null;
            String expires = request.optString("expiresAt");
            if (!expires.isEmpty()) {
                try {
                    if (!OffsetDateTime.parse(expires).isAfter(OffsetDateTime.now())) return null;
                } catch (DateTimeParseException invalid) {
                    return null;
                }
            }
            return request;
        }
    }

    private void checkRequest(String binding, String id, String action) {
        JSONObject request = current(this);
        // Acceptance removes the waiting notification before the connecting acknowledgement.
        boolean matches = "connecting".equals(action)
                ? !acceptedId.isEmpty() && acceptedId.equals(id) && binding.equals(bindingRevision)
                : request != null && id.equals(request.optString("id"));
        if (!binding.equals(store.get("bindingRevision", "")) || !matches)
            throw new java.util.concurrent.CancellationException("电脑或副屏请求已改变。");
    }

    private Notification notification(JSONObject request, boolean canReview) {
        int immutable = PendingIntent.FLAG_CANCEL_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        Notification.Builder builder =
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                        ? new Notification.Builder(this, CHANNEL)
                        : new Notification.Builder(this);
        builder.setSmallIcon(android.R.drawable.ic_menu_share)
                .setContentTitle(request == null ? "InPalm · 等待电脑副屏请求" : "电脑请求使用此设备作为副屏")
                .setContentText(request == null ? "可在连接页关闭接收"
                        : canReview ? "点按查看请求，或选择拒绝" : "正在串流，请先结束当前串流再接受请求")
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE);
        if (request != null) {
            if (canReview) {
                // A tap racing with Game launch should resume the task with its current top intact.
                Intent open = Intent.makeMainActivity(new ComponentName(this, HubActivity.class))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        .putExtra(EXTRA_REQUEST, request.optString("id"));
                review = PendingIntent.getActivity(this, NOTIFICATION, open, immutable);
                builder.setContentIntent(review).addAction(0, "查看请求", review);
            }
            Intent reject =
                    new Intent(this, HubReceiverService.class)
                            .setAction("reject")
                            .putExtra("requestId", request.optString("id"));
            builder.addAction(0, "拒绝", PendingIntent.getService(this, 2, reject, immutable));
        }
        return builder.build();
    }

    public static void respond(Context context, String id, String action, Completion completion) {
        HubReceiverService service = instance;
        if (service == null || service.stopped) {
            completion.complete(new java.io.IOException("请先开启接收电脑副屏请求。"));
            return;
        }
        if (!"reject".equals(action) && streamBusy()) {
            completion.complete(new java.io.IOException("请先结束当前串流，再接受电脑请求。"));
            return;
        }
        String binding = service.store.get("bindingRevision", "");
        service.worker.execute(
                () -> {
                    Exception failure = null;
                    try {
                        service.checkRequest(binding, id, action);
                        HubControlClient client = service.connect();
                        // connect() may rediscover after a switch; never send an old request to it.
                        service.checkRequest(binding, id, action);
                        JSONObject answer =
                                client.request(
                                                "requests/" + id + "/respond",
                                                new JSONObject()
                                                        .put("clientId", service.store.clientId())
                                                        .put("action", action));
                        JSONObject request = answer.optJSONObject("request");
                        String expected =
                                "accept".equals(action)
                                        ? "accepted"
                                        : "reject".equals(action) ? "rejected" : action;
                        if (request == null || !id.equals(request.optString("id"))
                                || !expected.equals(request.optString("state")))
                            throw new java.io.IOException(
                                    request == null
                                            ? "电脑没有返回请求状态。"
                                            : request.optString("message", "请求已取消或过期。"));
                        synchronized (HubStore.class) {
                            if (!binding.equals(service.store.get("bindingRevision", "")))
                                throw new java.util.concurrent.CancellationException("电脑绑定已改变。");
                            service.suppressedId = id;
                            service.acceptedId = "accept".equals(action) ? id : "";
                            currentRequest = null;
                            service.store.put("lastHost", service.selectedHost);
                        }
                        service.main.post(service::refreshNotification);
                    } catch (Exception e) {
                        failure = e;
                    }
                    Exception result = failure;
                    service.main.post(() -> completion.complete(result));
                });
    }

    @Override
    public void onDestroy() {
        stopped = true;
        instance = null;
        currentRequest = null;
        if (review != null) review.cancel();
        if (control != null) control.cancel();
        worker.shutdownNow();
        Listener target = listener;
        if (target != null) target.requestChanged(null);
        stopForeground(true);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
