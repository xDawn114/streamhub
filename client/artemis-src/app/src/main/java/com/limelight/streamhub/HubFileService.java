package com.limelight.streamhub;

import android.app.*;
import android.content.*;
import android.net.Uri;
import android.os.*;
import org.json.JSONObject;
import java.io.*;
import java.security.MessageDigest;
import java.util.concurrent.*;

/** User-started transfer foreground service, independent of any video session. */
public final class HubFileService extends Service {
    private static final String CHANNEL = "streamhub-files";
    private static final int NOTICE = 7403;
    private static final String DESTINATION_UNAVAILABLE =
            "原保存目录不可用，请在远控「最近传输」点此任务或在文件页重新授权原目录后继续。";
    private static volatile HubFileService instance;
    static final CopyOnWriteArraySet<HubQuickTransfer> transferListeners =
            new CopyOnWriteArraySet<>();
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private volatile boolean paused, active;
    private volatile HubFileClient client;
    private volatile String runningTask;
    private volatile InputStream sourceInput;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Notification transferNotice;
    private int lastStartId;
    private boolean quickQueueRequested;
    private HubFileTasks tasks;
    private long lastNotice, runStartedAt, previousElapsed, initialOffset;

    public static boolean busy() {
        HubFileService current = instance;
        return current != null && current.active;
    }

    public static void start(Context context, String id, boolean discard) {
        Intent intent =
                new Intent(context, HubFileService.class)
                        .putExtra("id", id)
                        .putExtra("discard", discard);
        context.startForegroundService(intent);
    }

    // Picker callbacks and finishTransfer run on the main thread. Never schedule a second consumer.
    static void startQueued(Context context, String id) {
        HubFileService current = instance;
        if (current != null && current.active) {
            current.quickQueueRequested = true;
            return;
        }
        context.startForegroundService(new Intent(context, HubFileService.class)
                .putExtra("id", id).putExtra("queued", true));
    }

    public static void pause() {
        HubFileService current = instance;
        if (current != null) {
            current.paused = true;
            String id = current.runningTask;
            if (id != null) {
                for (HubQuickTransfer listener : transferListeners) listener.stopPendingPaste(id);
            }
            HubFileClient running = current.client;
            if (running != null) running.cancel();
            InputStream input = current.sourceInput;
            try {
                if (input != null) input.close();
            } catch (IOException ignored) {
            }
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        tasks = new HubFileTasks(this);
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE))
                .createNotificationChannel(
                        new NotificationChannel(
                                CHANNEL, "文件传输", NotificationManager.IMPORTANCE_LOW));
        transferNotice = notice("正在准备文件传输", 0, true);
        startForeground(NOTICE, transferNotice);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // Even a pause from a notification supersedes the previous Android start ID.
        lastStartId = startId;
        if (intent == null || "pause".equals(intent.getAction())) {
            if (intent != null) pause();
            if (!active) stopIfCurrent();
        } else if (intent.getBooleanExtra("queued", false)) {
            quickQueueRequested = true;
            if (!active) {
                String id = intent.getStringExtra("id");
                // The previous worker may already have attempted this file before intent delivery.
                String computer = new HubStore(this).get("deviceId", "");
                if (tasks.list().stream().anyMatch(task -> task.optString("id").equals(id)
                        && HubFileTasks.isQueued(task, computer))) startTransfer(id, false);
                else stopIfCurrent();
            }
        } else if (!active) {
            startTransfer(intent.getStringExtra("id"), intent.getBooleanExtra("discard", false));
        }
        return START_NOT_STICKY; // Persisted tasks resume explicitly after process death.
    }

    private void startTransfer(String id, boolean discard) {
        active = true;
        paused = false;
        worker.execute(() -> {
            String currentId = id;
            runTask(currentId, discard);
            while (!paused && !discard) {
                JSONObject next = tasks.nextQueued(new HubStore(this).get("deviceId", ""));
                if (next == null || next.optString("id").equals(currentId)) break;
                currentId = next.optString("id");
                runTask(currentId, false);
            }
            String lastId = currentId;
            main.post(() -> finishTransfer(lastId, discard));
        });
    }

    private void finishTransfer(String lastId, boolean discard) {
        if (instance != this) return;
        runningTask = null;
        // A picker may have queued another file between the final lookup and this callback.
        JSONObject next = paused || discard ? null : tasks.nextQueued(new HubStore(this).get("deviceId", ""));
        // If saving the first progress record failed, the same task still looks unattempted.
        if (next != null && !next.optString("id").equals(lastId)) {
            startTransfer(next.optString("id"), false);
            return;
        }
        active = false;
        for (HubQuickTransfer listener : transferListeners) listener.showTransferSummary();
        stopIfCurrent();
    }

    private void stopIfCurrent() {
        if (quickQueueRequested && tasks.nextQueued(new HubStore(this).get("deviceId", "")) != null)
            android.widget.Toast.makeText(this, "仍有文件等待传输，请在「最近传输」点选文件继续传输。",
                    android.widget.Toast.LENGTH_LONG).show();
        quickQueueRequested = false;
        if (stopSelfResult(lastStartId)) {
            if (transferNotice != null && transferNotice.contentIntent != null) transferNotice.contentIntent.cancel();
            transferNotice = null;
            stopForeground(true);
        }
    }

    // Opening a full-screen file page would stop the current Game activity.
    static void sessionChanged() {
        HubFileService service = instance;
        if (service == null) return;
        service.main.post(() -> {
            Notification previous = service.transferNotice;
            if (instance != service || previous == null) return;
            boolean canOpen = !HubSessionLease.active();
            if (canOpen == (previous.contentIntent != null)) return;
            Notification updated = previous.clone();
            updated.contentIntent = service.openFiles();
            service.updateNotice(updated);
        });
    }

    private PendingIntent openFiles() {
        if (HubSessionLease.active()) return null;
        return PendingIntent.getActivity(this, 0, new Intent(this, HubFilesActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private void updateNotice(Notification notification) {
        // A progress callback may reach the main thread before the session-change callback.
        if (notification.contentIntent == null && transferNotice.contentIntent != null)
            transferNotice.contentIntent.cancel();
        transferNotice = notification;
        getSystemService(NotificationManager.class).notify(NOTICE, notification);
    }

    private Notification notice(String message, int percent, boolean indeterminate) {
        PendingIntent pause =
                PendingIntent.getService(
                        this,
                        1,
                        new Intent(this, HubFileService.class).setAction("pause"),
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle("InPalm · 文件传输")
                .setContentText(message)
                .setContentIntent(openFiles())
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setProgress(100, percent, indeterminate)
                .addAction(0, "暂停", pause)
                .build();
    }

    private void check() {
        if (paused || Thread.currentThread().isInterrupted())
            throw new CancellationException("已暂停，可以继续传输。");
        if (client != null) client.check();
    }

    private void paceBlock(long bytes) throws Exception {
        long delay = HubMediaBudget.SHARED.fileDelay(SystemClock.elapsedRealtime(), bytes);
        try {
            if (delay > 0) {
                check();
                do {
                    HubMediaBudget.SHARED.awaitFileSlot(SystemClock.elapsedRealtime());
                    check();
                } while (!HubMediaBudget.SHARED.fileSlotReady(SystemClock.elapsedRealtime(), bytes));
            }
        } catch (Exception failure) {
            HubMediaBudget.SHARED.cancelFileWait();
            throw failure;
        }
    }

    private void waitForRetry(long delayMs) throws Exception {
        long until = SystemClock.elapsedRealtime() + delayMs;
        while (SystemClock.elapsedRealtime() < until) {
            check();
            Thread.sleep(Math.min(200, Math.max(1, until - SystemClock.elapsedRealtime())));
        }
        check();
    }

    private void progress(JSONObject task, String message) throws Exception {
        if (runStartedAt > 0) {
            long elapsed = Math.max(1, SystemClock.elapsedRealtime() - runStartedAt);
            task.put("elapsedMs", previousElapsed + elapsed);
            task.put(
                    "bytesPerSecond",
                    "running".equals(task.optString("state"))
                            ? Math.max(0, task.optLong("offset") - initialOffset) * 1000 / elapsed
                            : 0);
        }
        task.put("message", message);
        tasks.save(task);
        long now = SystemClock.elapsedRealtime();
        if (now - lastNotice > 800) {
            lastNotice = now;
            long size = task.optLong("size", 0);
            int percent =
                    (int)
                            Math.min(
                                    100,
                                    Math.max(
                                            0,
                                            task.optLong("offset", 0) * 100 / Math.max(1, size)));
            main.post(() -> {
                if (instance == this && transferNotice != null) updateNotice(notice(message, percent, size == 0));
            });
        }
    }

    void runTask(String id, boolean discard) {
        // Keep the task identifiable until the main thread processes its completion.
        runningTask = id;
        JSONObject task = null;
        boolean reselect = false;
        try {
            task = tasks.read(id);
            if ("completed".equals(task.optString("state"))
                    || ("cancelled".equals(task.optString("state"))
                            && !(discard && task.optBoolean("remoteCancelPending")))) return;
            task.put("attempted", true);
            tasks.save(task);
            runStartedAt = SystemClock.elapsedRealtime();
            previousElapsed = task.optLong("elapsedMs");
            initialOffset = task.optLong("offset");
            if (discard) {
                String message =
                        task.has("publicationPhase") && !task.optBoolean("saved")
                                ? "已取消本机传输；保存阶段可能留有文件，请检查接收文件夹。"
                                : "已取消，本机暂存文件已清理。";
                boolean remotePending = false;
                if (!task.optString("remoteId").isEmpty())
                    try {
                        if (!new HubStore(this)
                                .get("deviceId", "")
                                .equals(task.getString("computer"))) throw new IOException("绑定已改变");
                        client = new HubFileClient(this);
                        check();
                        client.connect();
                        client.json(
                                "tasks/" + task.getString("remoteId") + "/cancel",
                                new JSONObject());
                    } catch (Exception unavailable) {
                        remotePending = true;
                        message += " 电脑未确认取消，可重试或在电脑文件页取消。";
                    }
                task.put("state", "cancelled").put("remoteCancelPending", remotePending);
                tasks.data(id).delete();
                progress(task, message);
                return;
            }
            task.put("state", "running");
            progress(task, "正在准备文件");
            HubFileRetryWindow retries = new HubFileRetryWindow();
            for (; ; ) {
                check();
                long startOffset = task.optLong("offset");
                try {
                    if ("download".equals(task.getString("direction")) && !task.optBoolean("saved")) {
                        requireDestination(task);
                        check();
                    }
                    client = new HubFileClient(this);
                    // Each retry captures a fresh binding, including changes during backoff.
                    if (!new HubStore(this).get("deviceId", "").equals(task.getString("computer")))
                        throw new IOException("电脑绑定已改变，旧任务不会发给新电脑。");
                    client.connect();
                    if ("upload".equals(task.getString("direction"))) upload(task);
                    else download(task);
                    break;
                } catch (Exception error) {
                    check();
                    HubFileRetryWindow.Next next =
                            retries.afterFailure(
                                    error,
                                    !task.optString("remoteId").isEmpty(),
                                    startOffset,
                                    task.optLong("offset"),
                                    SystemClock.elapsedRealtime());
                    if (next == null) throw error;
                    progress(
                            task,
                            next.waitingForNetwork()
                                    ? "正在等待网络恢复，可随时暂停…"
                                    : "连接中断，正在重试（"
                                            + next.fastRetry
                                            + "/"
                                            + HubFileRetryPolicy.MAX_RETRIES
                                            + "）…");
                    if (client != null) client.cancel();
                    client = null;
                    waitForRetry(next.delayMs);
                }
            }
            task.put("state", "completed").put("offset", task.getLong("size"));
            progress(task, "传输完成");
            tasks.data(id).delete();
        } catch (Exception error) {
            if (task != null)
                try {
                    if (error instanceof DownloadCancelled) {
                        reselect = ((DownloadCancelled) error).reselect;
                        task.put("state", "cancelled");
                        tasks.data(id).delete();
                        progress(task, error.getMessage());
                    } else {
                        task.put("state", "paused");
                        String reason = error.getMessage() == null ? "请刷新或重试" : error.getMessage();
                        progress(task, reason.startsWith("已暂停") ? reason : "已暂停：" + reason);
                    }
                } catch (Exception ignored) {
                }
        } finally {
            runStartedAt = 0;
            if (client != null) client.cancel();
            client = null;
            // A pause or cancellation also retires the original one-shot paste request.
            if (task != null && "upload".equals(task.optString("direction"))) {
                for (HubQuickTransfer listener : transferListeners)
                    listener.uploadFinished(id, task.optString("state"));
            } else if (!discard && task != null && "download".equals(task.optString("direction"))) {
                boolean saved = task.optBoolean("saved");
                for (HubQuickTransfer listener : transferListeners)
                    listener.downloadFinished(id, saved, reselect);
            }
        }
    }

    static String createUpload(HubFileClient client, JSONObject task) throws Exception {
        JSONObject body = new JSONObject()
                .put("name", task.getString("name"))
                .put("size", task.getLong("size"))
                .put("sha256", task.getString("sha256"));
        for (HubQuickTransfer listener : transferListeners) {
            String id = listener.createPendingUpload(task.getString("id"), task.getString("computer"), client, body);
            if (id != null) return id;
        }
        return requestUpload(client, body);
    }

    static String requestUpload(HubFileClient client, JSONObject body) throws Exception {
        Object value;
        try {
            value = client.json("tasks", body).getJSONObject("task").opt("id");
        } catch (HubFileRetryPolicy.HttpFailure error) {
            if (!body.has("focusId") && !body.has("leaseId")) throw error;
            // The queue persists the failure message. Never save an echoed shortcut request.
            throw new HubFileRetryPolicy.HttpFailure(error.status,
                    "电脑未接受快捷上传（" + error.status + "），请检查授权后重新选择文件。");
        } catch (org.json.JSONException malformed) {
            throw new IOException("电脑返回的上传任务无效。");
        } catch (Exception error) {
            if (!body.has("leaseId")) throw error;
            throw new IOException("未能在电脑创建上传任务，请检查连接后重试。");
        }
        if (!(value instanceof String) || !((String) value).matches("[A-Za-z0-9_-]{8,128}")
                || value.equals(body.opt("focusId")) || value.equals(body.opt("leaseId")))
            throw new IOException("电脑返回的上传任务标识无效。");
        return (String) value;
    }

    private void upload(JSONObject task) throws Exception {
        String id = task.getString("id");
        File spool = tasks.data(id);
        if (!task.optBoolean("staged")) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long size = 0;
            try (InputStream input =
                            getContentResolver().openInputStream(Uri.parse(task.getString("uri")));
                    FileOutputStream output = new FileOutputStream(spool)) {
                if (input == null) throw new IOException("选中文件不可读，请重新选择。");
                sourceInput = input;
                long shownAt = 0;
                byte[] buffer = new byte[256 * 1024];
                int read;
                while ((read = input.read(buffer)) != -1) {
                    check();
                    size += read;
                    if (size > task.getLong("size")) throw new IOException("源文件大小已改变。");
                    output.write(buffer, 0, read);
                    digest.update(buffer, 0, read);
                    if (SystemClock.elapsedRealtime() - shownAt > 1000) {
                        shownAt = SystemClock.elapsedRealtime();
                        progress(
                                task,
                                "正在读取文件 " + size * 100 / Math.max(1, task.getLong("size")) + "%");
                    }
                }
                output.getFD().sync();
            } finally {
                sourceInput = null;
            }
            if (size != task.getLong("size")) throw new IOException("源文件大小已改变，请重新选择。");
            task.put("sha256", HubControlClient.hex(digest.digest())).put("staged", true);
            tasks.save(task);
        }
        if (task.optString("remoteId").isEmpty()) {
            task.put("remoteId", createUpload(client, task));
            tasks.save(task);
        }
        String remoteId = task.getString("remoteId");
        JSONObject remote = client.json("tasks/" + remoteId, null).getJSONObject("task");
        if ("completed".equals(remote.optString("state"))) return;
        if (!"receiving".equals(remote.optString("state"))
                && !"copying".equals(remote.optString("state"))
                && !"publishing".equals(remote.optString("state")))
            throw new IOException("电脑任务已结束，请取消记录后重新选择文件。");
        long offset = remote.getLong("offset"), size = task.getLong("size");
        if (offset < 0 || offset > size) throw new IOException("电脑返回的进度无效。");
        try (RandomAccessFile input = new RandomAccessFile(spool, "r")) {
            input.seek(offset);
            while (offset < size) {
                check();
                byte[] bytes = new byte[(int) Math.min(256 * 1024, size - offset)];
                input.readFully(bytes);
                paceBlock(bytes.length);
                client.data(remoteId, offset, bytes);
                offset += bytes.length;
                task.put("offset", offset);
                progress(
                        task,
                        "发送 " + offset * 100 / Math.max(1, size) + "% · " + task.getString("name"));
            }
        }
        check();
        JSONObject completion = client.json("tasks/" + remoteId + "/complete", new JSONObject());
        if ("failed".equals(completion.optString("completionState")))
            throw new IOException(completion.optString("completionMessage", "电脑保存失败，请继续重试。"));
        if (!"running".equals(completion.optString("completionState"))) {
            JSONObject finished = completion.optJSONObject("task");
            if (finished == null) finished = client.json("tasks/" + remoteId, null).getJSONObject("task");
            if (!"completed".equals(finished.optString("state")))
                throw new IOException("电脑保存未完成，请继续重试。");
            return;
        }
        progress(task, "已发送，电脑正在校验并保存文件…");
        while (true) {
            check();
            Thread.sleep(1500);
            check();
            JSONObject status = client.json("tasks/" + remoteId, null);
            String state = status.optString("completionState");
            if ("failed".equals(state))
                throw new IOException(status.optString("completionMessage", "电脑保存失败，请继续重试。"));
            if ("completed".equals(status.getJSONObject("task").optString("state"))) return;
            if (!"running".equals(state)) throw new IOException("电脑保存未完成，请继续重试。");
        }
    }

    private Uri requireDestination(JSONObject task) throws Exception {
        Uri tree = Uri.parse(task.getString("uri"));
        if (!HubFileDocuments.canSaveTo(this, tree)) throw new IOException(DESTINATION_UNAVAILABLE);
        return tree;
    }

    private static final class DownloadCancelled extends IOException {
        final boolean reselect;

        DownloadCancelled() {
            super("所选文件已变化或无法读取，请在电脑上重新选择，再点「保存到本机」。");
            reselect = true;
        }

        DownloadCancelled(JSONObject task) {
            super(task.optBoolean("saved") ? "电脑端已取消，文件已保存到本机。"
                    : task.has("publicationPhase") ? "电脑端已取消，请检查原保存目录中的文件。"
                    : "电脑端已取消下载。");
            reselect = false;
        }
    }

    private static void requireDownloadFile(JSONObject task, JSONObject remote) throws Exception {
        if (!"download".equals(remote.opt("direction"))
                || !task.getString("name").equals(remote.opt("name")))
            throw new IOException("电脑返回的下载任务不匹配，请重新选择文件。");
    }

    private void requireReady(JSONObject task, JSONObject remote) throws Exception {
        check();
        requireDownloadFile(task, remote);
        if (!task.getString("remoteId").equals(remote.opt("id")))
            throw new IOException("电脑返回的下载任务不匹配，请重新选择文件。");
        String state = remote.optString("state");
        if ("cancelled".equals(state)) throw new DownloadCancelled(task);
        if ("failed".equals(state)) throw new IOException("电脑准备文件失败，请检查源文件后重新选择。");
        if (!"ready".equals(state) && !(task.optBoolean("saved") && "completed".equals(state)))
            throw new IOException("电脑端下载任务未就绪或已结束，请检查后重试。");
        if (remote.getLong("size") != task.getLong("size"))
            throw new IOException("文件大小已改变，请重新选择。");
        if (!task.has("browsePath") || task.optBoolean("browseReady")) {
            if (!remote.getString("sha256").equalsIgnoreCase(task.getString("sha256")))
                throw new IOException("电脑文件信息已改变，请重新选择。");
        }
    }

    private void download(JSONObject task) throws Exception {
        check();
        if (task.has("browsePath") && !task.optBoolean("browseReady")) {
            JSONObject remote;
            if (task.optString("remoteId").isEmpty()) {
                JSONObject request = new JSONObject()
                        .put("rootId", task.optString("browseRootId"))
                        .put("path", task.getString("browsePath"))
                        .putOpt("selectionVersion", task.opt("selectionVersion"));
                try {
                    remote = client.json("fetch", request).getJSONObject("task");
                } catch (HubFileRetryPolicy.HttpFailure error) {
                    // Retrying this immutable selection would request the same stale version forever.
                    if (error.reselect && request.has("selectionVersion"))
                        throw new DownloadCancelled();
                    throw error;
                }
                if (!(remote.opt("id") instanceof String)
                        || !remote.getString("id").matches("[A-Za-z0-9_-]{8,128}"))
                    throw new IOException("电脑返回的下载任务无效。");
                requireDownloadFile(task, remote);
                task.put("remoteId", remote.getString("id"));
                tasks.save(task);
            } else
                remote =
                        client.json("tasks/" + task.getString("remoteId"), null)
                                .getJSONObject("task");
            long deadline = SystemClock.elapsedRealtime() + 180000;
            while ("staging".equals(remote.optString("state"))) {
                check();
                if (SystemClock.elapsedRealtime() >= deadline)
                    throw new IOException("电脑准备文件超时，请稍后继续传输。");
                progress(task, "电脑正在准备下载文件…");
                waitForRetry(500);
                remote =
                        client.json("tasks/" + task.getString("remoteId"), null)
                                .getJSONObject("task");
            }
            requireReady(task, remote);
            task.put("sha256", remote.getString("sha256")).put("browseReady", true);
            tasks.save(task);
        }
        String id = task.getString("id"), remoteId = task.getString("remoteId");
        File spool = tasks.data(id);
        long size = task.getLong("size"), offset = task.optLong("offset");
        JSONObject remote = client.json("tasks/" + remoteId, null).getJSONObject("task");
        requireReady(task, remote);
        if (task.optBoolean("saved")) {
            if (!"completed".equals(remote.optString("state")))
                client.json("tasks/" + remoteId + "/complete", new JSONObject());
            return;
        }
        if (offset < 0 || offset > size || spool.length() < offset) {
            offset = 0;
            task.put("offset", 0);
        }
        try (RandomAccessFile output = new RandomAccessFile(spool, "rw")) {
            output.setLength(offset);
            output.seek(offset);
            while (offset < size) {
                check();
                paceBlock(Math.min(256 * 1024, size - offset));
                byte[] bytes = client.data(remoteId, offset, null);
                check();
                if (bytes.length == 0 || bytes.length > size - offset)
                    throw new IOException("接收文件块长度不符。");
                output.write(bytes);
                output.getFD().sync();
                offset += bytes.length;
                task.put("offset", offset);
                progress(
                        task,
                        "接收 " + offset * 100 / Math.max(1, size) + "% · " + task.getString("name"));
            }
        }
        if (!HubFileTasks.sha256(spool, this::check).equalsIgnoreCase(task.getString("sha256"))) {
            task.put("offset", 0);
            tasks.save(task);
            throw new IOException("文件校验失败，尚未保存到接收文件夹。");
        }
        check();
        // The host can cancel while the last block is in flight or while we verify the spool.
        requireReady(task, client.json("tasks/" + remoteId, null).getJSONObject("task"));
        Uri destination = requireDestination(task);
        progress(task, "校验通过，正在保存到所选文件夹…");
        try {
            HubFilePublication.publish(
                    task,
                    spool,
                    tasks::save,
                    new HubSafDocuments(getContentResolver(), destination),
                    this::check);
        } catch (SecurityException denied) {
            throw new IOException(DESTINATION_UNAVAILABLE);
        }
        check();
        client.json("tasks/" + remoteId + "/complete", new JSONObject());
    }

    @Override
    public void onDestroy() {
        pause();
        worker.shutdownNow();
        instance = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
