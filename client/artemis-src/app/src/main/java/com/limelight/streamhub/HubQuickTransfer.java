package com.limelight.streamhub;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.security.GeneralSecurityException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** One instance per remote lease. Only the file queue survives the streaming activity. */
public final class HubQuickTransfer {
    public interface Launcher {
        boolean launch(Intent intent, int requestCode);
    }

    private static final int FIRST_PICKER_CODE = 0x5140;
    private static final String COPY_IMAGE = "复制图片到电脑";
    private static final String ATTACH_MANUALLY = "请从「最近传输」定位文件，再用电脑应用的「添加附件」。";
    private static final String COPY_FROM_RECENT = "请在「最近传输」点「" + COPY_IMAGE + "」，再点回输入框按 Ctrl+V。";
    private static final long INLINE_ACTION_MS = 8_000L;
    private final Activity activity;
    private final String host, leaseId, computer, clientId;
    private final BooleanSupplier active, foreground;
    private final Launcher launcher;
    private final HubStore store;
    private final HubFileClient client;
    private final HubFileTasks tasks;
    private final ExecutorService worker;
    private final Handler main = new Handler(Looper.getMainLooper());
    // A manual resume can report progress for any task, but cannot confer session ownership.
    private final Set<String> pendingUploads = ConcurrentHashMap.newKeySet();
    private final Map<String, Upload> uploads = new ConcurrentHashMap<>();
    private final Map<String, Upload> retries = new ConcurrentHashMap<>();
    private volatile boolean closed;
    private boolean busy;
    private int nextPickerCode = FIRST_PICKER_CODE;
    private Pending pending;
    private Focus lastFocus;
    private volatile Focus automaticFocus;
    private final HubDialogFocus recentFocus;
    private AlertDialog recent;
    private String singleUploadId;
    private final Set<Upload> pendingUploadNotices = new HashSet<>();
    private final Set<String> downloads = ConcurrentHashMap.newKeySet();
    private int savedDownloads, changedDownloads, unfinishedDownloads;
    private int inboxUploads, unfinishedUploads;
    private Button inlineAction;
    private final Runnable expireAction = this::hideInlineAction;
    private boolean interrupted;
    private final ViewTreeObserver.OnWindowFocusChangeListener windowFocus = focused -> {
        if (!focused) onRemoteFocusLost();
    };

    private static final class Focus {
        final String id;
        final long expiresAt;
        volatile boolean retired;
        // The serial worker claims each host task once, even if a completion is delivered twice.
        final Set<String> claimed = new HashSet<>();
        // Keep a desktop rejection or lost reply on this picker batch, even for already queued completions.
        boolean manualOnly;

        Focus(String id, long requestedAt) {
            this.id = id;
            expiresAt = requestedAt + 90_000L;
        }

        boolean valid() { return !retired && SystemClock.elapsedRealtime() < expiresAt; }
    }

    private static final class Upload {
        private final Focus focus;
        private volatile String remoteId;
        private volatile boolean completed;
        private volatile boolean pasteStopped;
        private boolean copyImage;
        private String deliveryNotice;

        Upload(Focus focus, String remoteId) {
            this.focus = focus;
            this.remoteId = remoteId;
        }
    }

    private static final class Pending {
        final String action;
        int code;
        final Focus focus;
        final JSONArray files;
        File photo;
        String resumeId;
        Uri originalTree;

        Pending(String action, Focus focus, JSONArray files) {
            this.action = action;
            this.focus = focus;
            this.files = files;
        }

        boolean isDownload() { return HubQuickBarModel.QUICK_SAVE.equals(action); }

        void cleanup() {
            if (photo != null) photo.delete();
        }
    }

    public HubQuickTransfer(Activity activity, String host, String leaseId,
            BooleanSupplier active, BooleanSupplier foreground, Launcher launcher) {
        this(activity, host, leaseId, active, foreground, launcher, new HubFileClient(activity),
                Executors.newSingleThreadExecutor());
    }

    HubQuickTransfer(Activity activity, String host, String leaseId, BooleanSupplier active,
            BooleanSupplier foreground, Launcher launcher, HubFileClient client, ExecutorService worker) {
        this.activity = activity;
        recentFocus = new HubDialogFocus(activity);
        this.host = host;
        this.leaseId = leaseId;
        this.active = active;
        this.foreground = foreground;
        this.launcher = launcher;
        this.client = client;
        this.worker = worker;
        store = new HubStore(activity);
        computer = store.get("deviceId", "");
        clientId = store.clientId();
        tasks = new HubFileTasks(activity);
        activity.getWindow().getDecorView().getViewTreeObserver().addOnWindowFocusChangeListener(windowFocus);
        HubFileService.transferListeners.add(this);
    }

    private boolean current() {
        return !closed && !activity.isFinishing() && !activity.isDestroyed()
                && host != null && !host.isEmpty() && leaseId != null && !leaseId.isEmpty()
                && leaseId.equals(activity.getIntent().getStringExtra("HubLeaseId"))
                && !computer.isEmpty() && store.bound() && computer.equals(store.get("deviceId", ""))
                && clientId.equals(store.get("clientId", "")) && client.isCurrent()
                && active.getAsBoolean();
    }

    // Recheck after network waits, immediately before queueing or asking the host to paste.
    private void checkSession() throws Exception {
        checkSession(false);
    }

    private void checkSession(boolean requireFocus) throws Exception {
        if (closed) throw new CancellationException();
        client.check();
        if (!sessionCurrent(requireFocus)) throw new CancellationException();
    }

    private boolean sessionCurrent(boolean requireFocus) throws Exception {
        // A confirmed picker result can precede onResume. Unconfirmed actions need uninterrupted focus.
        FutureTask<Boolean> check = new FutureTask<>(() -> current()
                && (!requireFocus || (canDeliver() && !(busy && interrupted))));
        activity.runOnUiThread(check);
        return check.get() && !closed;
    }

    private JSONObject identity() throws Exception {
        return new JSONObject().put("mode", "remote").put("leaseId", leaseId).put("clientId", clientId);
    }

    private static int failureStatus(Exception error) {
        if (error instanceof InterruptedIOException) return 408;
        return error instanceof HubFileRetryPolicy.HttpFailure ? ((HubFileRetryPolicy.HttpFailure) error).status : 0;
    }

    private static IOException fileRequestFailure(boolean selection, Exception error) {
        String message;
        switch (failureStatus(error)) {
            case 401:
            case 403:
                message = selection ? "请检查当前远控的文件权限，只选取电脑已授权共享目录中的普通文件。"
                        : "请在电脑端检查此设备的文件权限。";
                break;
            case 404:
                message = selection ? "请检查电脑端版本，并确认选中的文件仍可访问。" : "请检查电脑端版本和文件服务。";
                break;
            case 409:
                message = selection ? "请解锁电脑，在前台资源管理器中选中 1 至 64 个普通文件后重试。"
                        : "请在电脑端确认文件服务和设备授权后重试。";
                break;
            case 408:
            case 504:
                message = selection ? "读取选区超时，请确认电脑已解锁并重新选中文件。"
                        : "检查文件权限超时，请检查网络和电脑文件服务。";
                break;
            default:
                message = selection ? "无法读取选中的文件，请检查电脑文件服务和资源管理器选区。"
                        : "无法确认文件权限，请检查网络和电脑文件服务。";
        }
        return new IOException(message);
    }

    private void authorize(boolean upload) throws Exception {
        JSONObject access;
        try {
            client.connectSession(host);
            access = client.register();
        } catch (IOException | JSONException | GeneralSecurityException error) {
            throw fileRequestFailure(false, error);
        }
        if (!access.optBoolean("allowed") || !access.optBoolean("enabled"))
            throw new IOException("请先在电脑端允许此设备访问文件。");
        if (upload && !access.optBoolean("uploadAllowed", true))
            throw new IOException("电脑未允许此设备上传文件。");
        checkSession(true);
    }

    private interface Work {
        Runnable prepare() throws Exception;
    }

    private void submit(Work work) {
        interrupted = false;
        busy = true;
        worker.execute(() -> {
            Runnable done;
            try {
                done = work.prepare();
            } catch (CancellationException cancelled) {
                done = () -> {};
            } catch (Exception error) {
                done = () -> toast(error.getMessage() == null ? "文件操作未完成。" : error.getMessage());
            }
            Runnable update = done;
            main.post(() -> {
                busy = false;
                if (current()) update.run();
            });
        });
    }

    public void run(String action) {
        if (!current() || busy || !canDeliver() || recent != null) return;
        recentFocus.cancel();
        hideInlineAction();
        if (HubQuickBarModel.RECENT.equals(action)) {
            pendingUploadNotices.clear();
            clearTransferSummary();
            submit(() -> {
                List<JSONObject> list = tasks.list();
                list.removeIf(task -> !computer.equals(task.optString("computer")));
                retries.values().removeIf(upload -> !upload.focus.valid());
                Map<String, Upload> retry = new HashMap<>(retries);
                return () -> {
                    if (!interrupted && canDeliver()) showRecent(list, retry);
                };
            });
        } else if (HubQuickBarModel.QUICK_SAVE.equals(action)) {
            submit(this::selection);
        } else if (HubQuickBarModel.IMAGE.equals(action) || HubQuickBarModel.FILE.equals(action)
                || HubQuickBarModel.CAMERA.equals(action)) {
            singleUploadId = null;
            submit(() -> {
                authorize(true);
                Focus focus;
                try {
                    focus = captureFocus();
                } catch (IOException unavailable) {
                    // The user can still transfer files to the inbox without a paste target.
                    focus = null;
                }
                Pending upload = new Pending(action, focus, null);
                return () -> launch(upload);
            });
        }
    }

    private Runnable selection() throws Exception {
        authorize(false);
        JSONArray files;
        try {
            files = client.json("selection", identity()).getJSONArray("files");
        } catch (IOException | JSONException | GeneralSecurityException error) {
            throw fileRequestFailure(true, error);
        }
        if (files.length() == 0) throw new IOException("请先在电脑资源管理器中选中文件。");
        if (files.length() > HubFileTasks.MAX_TASKS) throw new IOException("一次最多选择 64 个文件。");
        for (int i = 0; i < files.length(); i++) {
            JSONObject file = files.optJSONObject(i);
            if (file == null || !validSelection(file))
                throw new IOException("第 " + (i + 1) + " 个文件信息无效，请重新选择。");
            if (!(file.opt("selectionVersion") instanceof String)
                    || !file.getString("selectionVersion").matches("[0-9A-F]{64}"))
                throw new IOException("无法核对第 " + (i + 1) + " 个文件的版本，请更新电脑端后重新选择。");
            if (file.getLong("size") > HubFileTasks.MAX_BYTES)
                throw new IOException("第 " + (i + 1) + " 个文件超过 2 GiB，请重新选择。");
        }
        Pending download = new Pending(HubQuickBarModel.QUICK_SAVE, null, files);
        Uri destination = HubFileDocuments.savedDestination(activity);
        if (destination == null) return () -> launch(download);
        return enqueue(download, null, destination);
    }

    private static boolean validSelection(JSONObject file) {
        Object size = file.opt("size");
        if (!(file.opt("rootId") instanceof String) || file.optString("rootId").isEmpty()
                || !(file.opt("path") instanceof String) || !(file.opt("name") instanceof String)
                || !(size instanceof Integer || size instanceof Long) || ((Number) size).longValue() < 0)
            return false;
        String[] parts = file.optString("path").replace('\\', '/').split("/", -1);
        for (String part : parts) if (!HubFileTasks.safeName(part)) return false;
        return parts[parts.length - 1].equals(file.optString("name"));
    }

    private void launch(Pending request) {
        if (interrupted || !canDeliver()) return;
        pending = request;
        try {
            Intent intent;
            if (request.isDownload()) {
                intent = HubFileDocuments.treePicker();
                if (request.originalTree != null) {
                    intent.putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI, request.originalTree);
                    toast("请重新授权原保存目录，已下载的进度会保留。");
                }
            } else if (HubQuickBarModel.CAMERA.equals(request.action)) {
                request.photo = File.createTempFile("InPalm-", ".jpg", activity.getCacheDir());
                intent = HubFileDocuments.camera(activity, request.photo);
            } else intent = HubFileDocuments.uploadPicker(HubQuickBarModel.IMAGE.equals(request.action));
            // A cancelled picker may still deliver a result after another launch of the same action.
            request.code = nextPickerCode;
            nextPickerCode = nextPickerCode == 0xffff ? FIRST_PICKER_CODE : nextPickerCode + 1;
            if (launcher.launch(intent, request.code)) return;
        } catch (IOException | RuntimeException error) {
            toast("无法打开系统选择器或相机。");
        }
        pending = null;
        request.cleanup();
    }

    public void result(int requestCode, int resultCode, Intent data) {
        Pending request = pending;
        if (request == null || request.code != requestCode) return;
        pending = null;
        onRemoteForeground();
        if (!current() || resultCode != Activity.RESULT_OK || (data == null && !HubQuickBarModel.CAMERA.equals(request.action))) {
            request.cleanup();
            return;
        }
        // The picker itself takes focus. Only its accepted result starts a new automatic delivery window.
        if (!request.isDownload()) automaticFocus = request.focus;
        if (request.resumeId != null) resumeTransfer(request.resumeId, request.originalTree, data);
        else submit(() -> enqueue(request, data, null));
    }

    private Runnable enqueue(Pending request, Intent data, Uri destination) throws Exception {
        int count = 0;
        String first = null;
        String warning = "";
        try {
            checkSession(destination != null);
            if (request.isDownload()) {
                if (destination == null) {
                    destination = data.getData();
                    HubFileDocuments.rememberDestination(activity, destination, data);
                    checkSession();
                }
                // Once accepted, the entire selection belongs to the background queue.
                for (int i = 0; i < request.files.length(); i++) {
                    JSONObject file = request.files.getJSONObject(i);
                    String id = tasks.enqueueDownload(computer, destination.toString(),
                            file.getString("rootId"), file, downloads::add);
                    if (first == null) first = id;
                    count++;
                }
            } else if (HubQuickBarModel.CAMERA.equals(request.action)) {
                first = tasks.enqueuePhoto(computer, request.photo, id -> track(id, request.focus));
                count++;
            } else {
                for (Uri uri : HubFileDocuments.selected(data)) {
                    client.check();
                    String id = HubFileDocuments.enqueueUpload(activity, tasks, computer, uri,
                            queued -> track(queued, request.focus));
                    if (first == null) first = id;
                    count++;
                }
            }
        } catch (Exception error) {
            if (first == null) throw error;
            warning = "，其余未加入：" + error.getMessage();
        } finally {
            request.cleanup();
            if (first != null) {
                String id = first;
                main.post(() -> startQueue(id, true));
            }
        }
        if (warning.isEmpty() && !request.isDownload() && (request.focus == null || !request.focus.valid()))
            warning = "，编辑框授权不可用，仅上传到电脑接收目录";
        String message = "已将 " + count + " 个文件加入传输队列" + warning;
        // Never choose an arbitrary file from a batch, including a partially queued selection.
        String single = count == 1 && warning.isEmpty() ? first : null;
        return () -> {
            if (!request.isDownload()) singleUploadId = single;
            toast(message);
        };
    }

    private void startQueue(String id) {
        startQueue(id, false);
    }

    private void startQueue(String id, boolean newlyQueued) {
        try {
            if (newlyQueued) HubFileService.startQueued(activity.getApplicationContext(), id);
            else HubFileService.start(activity.getApplicationContext(), id, false);
        } catch (IllegalStateException | SecurityException unavailable) {
            if (current()) toast("未能启动后台传输，请从最近传输继续。");
        }
    }

    private Focus captureFocus() throws Exception {
        // The host keeps one grant. Finish any in-flight task creation before replacing it.
        if (lastFocus != null) {
            synchronized (lastFocus) { lastFocus.retired = true; }
        }
        long requestedAt = SystemClock.elapsedRealtime();
        Object focus = client.json("focus", identity()).opt("focusId");
        if (!(focus instanceof String) || ((String) focus).isEmpty())
            throw new IOException("请先在电脑上选中粘贴位置。");
        lastFocus = new Focus((String) focus, requestedAt);
        return lastFocus;
    }

    private void track(String id, Focus focus) {
        if (closed) return;
        uploads.put(id, new Upload(focus != null && focus.valid() ? focus : null, ""));
        pendingUploads.add(id);
    }

    // Called by the file service. The activity's active supplier is checked only on the UI thread.
    String createPendingUpload(String id, String device, HubFileClient files, JSONObject body) throws Exception {
        Upload upload = uploads.get(id);
        if (upload == null || !pendingUploads.contains(id) || !computer.equals(device)
                || !sessionCurrent(false)) return null;
        synchronized (upload.focus != null ? upload.focus : upload) {
            if (closed || uploads.get(id) != upload || !client.isCurrent()) return null;
            if (upload.focus != null && upload.focus.valid()) body.put("focusId", upload.focus.id);
            else body.put("leaseId", leaseId);
            upload.remoteId = HubFileService.requestUpload(files, body);
            return upload.remoteId;
        }
    }

    private boolean completedUpload(JSONObject task, Upload upload) {
        return upload != null && upload.completed && computer.equals(task.optString("computer"))
                && "upload".equals(task.optString("direction")) && "completed".equals(task.optString("state"))
                && !upload.remoteId.isEmpty() && upload.remoteId.equals(task.opt("remoteId"));
    }

    private boolean canPaste(JSONObject task, Upload upload) {
        return completedUpload(task, upload) && !upload.pasteStopped && upload.focus != null && upload.focus.valid();
    }

    private boolean canDeliver() {
        return pending == null && foreground.getAsBoolean();
    }

    private static String deliveryFailure(boolean copy, Exception error) {
        String action = copy ? "复制图片" : "粘贴";
        String check = copy ? "请先核对电脑剪贴板。" : "请先核对输入框里的附件或路径，避免重复粘贴。";
        if (error instanceof HubFileRetryPolicy.HttpFailure) {
            HubFileRetryPolicy.HttpFailure failure = (HubFileRetryPolicy.HttpFailure) error;
            if (failure.pasteUnavailable) {
                if (failure.status == 504) return action + "响应超时，" + check + ATTACH_MANUALLY;
                if (copy) {
                    if (failure.pasteIssue == HubFileRetryPolicy.HttpFailure.PasteIssue.COPY)
                        return "图片可能已复制，请先核对电脑剪贴板和目标输入框。" + ATTACH_MANUALLY;
                } else {
                    switch (failure.pasteIssue) {
                        case PUBLISH: return "内容可能已复制到剪贴板，未请求粘贴。请先核对剪贴板。" + ATTACH_MANUALLY;
                        case CLIPBOARD_CHANGED: return "剪贴板内容无法确认，已停止粘贴。" + ATTACH_MANUALLY;
                        case EDITOR_TIMEOUT: return "编辑框未响应，" + check + ATTACH_MANUALLY;
                        case BITMAP_UNSUPPORTED: return "图片已复制，未请求粘贴。请先核对剪贴板和目标输入框。" + ATTACH_MANUALLY;
                    }
                }
                return check + ATTACH_MANUALLY;
            }
        }
        switch (failureStatus(error)) {
            case 401:
            case 403:
                return "请在电脑端检查此设备的远控、文件和剪贴板权限。";
            case 404:
                return "请检查电脑端版本，并在接收目录确认文件。";
            case 409:
                return copy ? "请确认电脑已解锁，接收目录中的图片仍可用。"
                        : "请检查电脑是否已解锁、原输入框是否可编辑，以及接收的文件是否有变化。";
            case 503:
                return "电脑文件服务暂不可用，请在电脑端检查服务状态。";
            case 408:
            case 504:
                return action + "响应超时，" + check;
            default:
                return "电脑未确认" + action + "结果，" + check;
        }
    }

    private Runnable paste(String id, Upload upload, long deadline, boolean manual) throws Exception {
        if (!canPaste(tasks.read(id), upload)) throw new IOException("文件或编辑框授权已变化。");
        checkSession(true);
        if (SystemClock.elapsedRealtime() >= deadline) throw new IOException(upload.focus.valid()
                ? "操作已超时，请查看最近传输。" : "编辑框授权已过期，请在电脑接收目录查看文件。");
        if (!manual && upload.focus.manualOnly) {
            retries.put(id, upload);
            return () -> notifyUpload(upload);
        }
        JSONObject body = identity().put("focusId", upload.focus.id).put("taskId", upload.remoteId);
        if (upload.pasteStopped || (!manual && (automaticFocus != upload.focus || !upload.focus.valid())))
            throw new CancellationException();
        try {
            client.json(upload.copyImage ? "copy-image" : "paste", body);
        } catch (IOException | JSONException | GeneralSecurityException error) {
            upload.focus.manualOnly = true;
            HubFileRetryPolicy.HttpFailure failure = error instanceof HubFileRetryPolicy.HttpFailure
                    ? (HubFileRetryPolicy.HttpFailure) error : null;
            boolean copyOffered = !upload.copyImage && failure != null && failure.canCopyImage;
            if (copyOffered) upload.copyImage = true;
            if (failure != null && failure.pasteUnavailable) retries.remove(id, upload);
            else if (!closed && upload.focus.valid()) retries.put(id, upload);
            if (copyOffered) {
                return () -> {
                    upload.deliveryNotice = null;
                    if (manual ? interrupted : automaticFocus != upload.focus) notifyUpload(upload);
                    else offerCopy(id, upload);
                };
            }
            // Even if the grant expires while waiting, a lost reply may follow a successful paste.
            String notice = deliveryFailure(upload.copyImage, error);
            return () -> {
                upload.deliveryNotice = notice;
                notifyUpload(upload);
            };
        }
        retries.remove(id);
        return () -> {
            upload.deliveryNotice = null;
            boolean lostFocus = manual ? interrupted : automaticFocus != upload.focus;
            if (lostFocus || !canDeliver()) {
                // The host confirmed an earlier action, not the current clipboard or editor.
                upload.deliveryNotice = upload.copyImage
                        ? "电脑已确认复制图片。请先核对剪贴板和目标输入框，再决定是否粘贴。"
                        : "已请求粘贴。请先核对电脑输入框里的路径或附件，避免重复操作。";
                notifyUpload(upload);
                return;
            }
            upload.deliveryNotice = upload.copyImage
                    ? "电脑已确认复制图片。请先核对剪贴板，再决定是否粘贴。"
                    : "已请求粘贴，请核对路径或附件后手动发送。";
            if (!manual) return;
            toast(upload.copyImage
                    ? "图片已复制到电脑剪贴板，请点回输入框手动粘贴。"
                    : upload.deliveryNotice);
        };
    }

    void downloadFinished(String id, boolean saved, boolean reselect) {
        if (!downloads.remove(id)) return;
        main.post(() -> {
            if (!current()) return;
            if (saved) savedDownloads++;
            else if (reselect) changedDownloads++;
            else unfinishedDownloads++;
        });
    }

    private void clearTransferSummary() {
        savedDownloads = changedDownloads = unfinishedDownloads = 0;
        inboxUploads = unfinishedUploads = 0;
    }

    void showTransferSummary() {
        if (savedDownloads + changedDownloads + unfinishedDownloads + inboxUploads + unfinishedUploads == 0
                || !current() || !canDeliver()
                || HubFileService.busy()) return;
        StringBuilder summary = new StringBuilder();
        if (savedDownloads > 0) summary.append("已保存到本机 ").append(savedDownloads).append(" 个文件。");
        if (changedDownloads > 0) summary.append(changedDownloads).append(" 个文件已变化或不可读，请在电脑上重新选择。");
        if (unfinishedDownloads > 0) summary.append(unfinishedDownloads).append(" 个文件未保存，请查看「最近传输」。");
        if (inboxUploads > 0) summary.append(inboxUploads).append(" 个文件已上传到电脑接收目录，未粘贴。").append(ATTACH_MANUALLY);
        if (unfinishedUploads > 0) summary.append(unfinishedUploads).append(" 个文件上传未完成，请查看「最近传输」。");
        if (unfinishedDownloads + inboxUploads + unfinishedUploads > 0) offerRecent();
        clearTransferSummary();
        toast(summary.toString());
    }

    public void onRemoteFocusLost() {
        automaticFocus = null;
        if (busy) interrupted = true;
        hideInlineAction();
    }

    private void notifyUpload(Upload upload) {
        if (!current()) return;
        pendingUploadNotices.add(upload);
        onRemoteForeground();
    }

    // Returning to the stream may surface a notice, never replay an input action.
    public void onRemoteForeground() {
        showTransferSummary();
        if (pendingUploadNotices.isEmpty() || !current() || !canDeliver()) return;
        int count = pendingUploadNotices.size();
        Upload upload = pendingUploadNotices.iterator().next();
        pendingUploadNotices.clear();
        offerRecent();
        if (count > 1) {
            // A later completion cannot establish whether a previous paste timed out after delivery.
            toast(count + " 个文件已上传。请先核对电脑上的路径、附件和剪贴板，避免重复操作。详情见「最近传输」。");
        } else if (upload.deliveryNotice != null) {
            toast("文件已上传。" + upload.deliveryNotice);
        } else if (!upload.focus.valid()) {
            toast("文件已上传到电脑接收目录，原编辑框授权已失效，未粘贴。" + ATTACH_MANUALLY);
        } else if (upload.copyImage) {
            toast(COPY_FROM_RECENT);
        } else {
            toast("文件已上传，已停止自动粘贴。请先核对路径或附件，再从「最近传输」手动粘贴。");
        }
    }

    void stopPendingPaste(String id) {
        Upload upload = uploads.get(id);
        if (upload != null) upload.pasteStopped = true;
    }

    void uploadFinished(String id, String state) {
        if (!pendingUploads.remove(id)) return;
        if ("cancelled".equals(state)) {
            uploads.remove(id);
            return;
        }
        Upload upload = uploads.get(id);
        main.post(() -> {
            if (!current()) return;
            if (!"completed".equals(state)) {
                unfinishedUploads++;
                return;
            }
            if (upload != null) upload.completed = true;
            if (upload == null || upload.focus == null || upload.pasteStopped) {
                inboxUploads++;
                return;
            }
            if (!upload.focus.valid()) {
                notifyUpload(upload);
                return;
            }
            if (upload.remoteId.isEmpty()) return;
            if (!canDeliver() || automaticFocus != upload.focus) {
                retries.put(id, upload);
                notifyUpload(upload);
                return;
            }
            worker.execute(() -> {
                if (closed || !upload.focus.claimed.add(upload.remoteId)) return;
                try {
                    Runnable result = paste(id, upload, upload.focus.expiresAt, false);
                    main.post(() -> {
                        if (current()) result.run();
                    });
                } catch (Exception error) {
                    if (closed) return;
                    if (upload.pasteStopped) {
                        main.post(() -> {
                            if (!current()) return;
                            inboxUploads++;
                            showTransferSummary();
                        });
                        return;
                    }
                    upload.focus.manualOnly = true;
                    if (upload.focus.valid()) retries.put(id, upload);
                    main.post(() -> notifyUpload(upload));
                }
            });
        });
    }

    private void offerCopy(String id, Upload upload) {
        if (!current()) return;
        if (!upload.focus.valid() || !canDeliver()) {
            notifyUpload(upload);
            return;
        }
        if (retries.get(id) != upload) return;
        if (!id.equals(singleUploadId) || busy || (recent != null && recent.isShowing())) {
            toast(COPY_FROM_RECENT);
            offerRecent();
            return;
        }
        long deadline = Math.min(SystemClock.elapsedRealtime() + INLINE_ACTION_MS, upload.focus.expiresAt);
        showInlineAction(COPY_IMAGE, deadline, () -> retryPaste(id, upload, deadline));
        toast("未自动粘贴。点「" + COPY_IMAGE + "」后，点回输入框按 Ctrl+V。");
    }

    private void offerRecent() {
        // Opening the list never retries an input action or replaces a pending image offer.
        if (inlineAction != null || busy || recent != null || !canDeliver()) return;
        showInlineAction("最近传输", SystemClock.elapsedRealtime() + INLINE_ACTION_MS,
                () -> run(HubQuickBarModel.RECENT));
    }

    private void showInlineAction(String label, long deadline, Runnable action) {
        hideInlineAction();
        Button button = new Button(activity);
        button.setText(label);
        button.setFocusable(false);
        button.setTextColor(HubStreamUi.TEXT);
        button.setBackground(HubUiKit.rounded(activity, HubStreamUi.PRIMARY, 24));
        button.setMinHeight(HubUiKit.dp(activity, 48));
        int padding = HubUiKit.dp(activity, 20);
        button.setPadding(padding, 0, padding, 0);
        HubStreamUi.keepColors(button);
        button.setOnClickListener(view -> {
            if (view != inlineAction) return;
            hideInlineAction();
            if (!busy && recent == null && current() && canDeliver() && SystemClock.elapsedRealtime() < deadline)
                action.run();
        });
        FrameLayout.LayoutParams layout = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        layout.topMargin = HubUiKit.dp(activity, 64);
        ViewGroup content = activity.findViewById(android.R.id.content);
        content.addView(button, layout);
        inlineAction = button;
        main.postDelayed(expireAction, deadline - SystemClock.elapsedRealtime());
    }

    private void hideInlineAction() {
        if (inlineAction == null) return;
        main.removeCallbacks(expireAction);
        var parent = inlineAction.getParent();
        if (parent instanceof ViewGroup) ((ViewGroup) parent).removeView(inlineAction);
        inlineAction = null;
    }

    private void retryPaste(String id, Upload upload, long deadline) {
        submit(() -> {
            if (retries.get(id) != upload) throw new IOException("请检查电脑中的附件。");
            authorize(true);
            return paste(id, upload, deadline, true);
        });
    }

    private boolean canResume(JSONObject task) {
        String state = task.optString("state");
        return computer.equals(task.optString("computer"))
                && ("paused".equals(state) || "running".equals(state));
    }

    private void resumeTransfer(String id, Uri originalTree, Intent grant) {
        submit(() -> {
            // The task may have finished or been cancelled while the list or picker was open.
            JSONObject task = tasks.read(id);
            if (!canResume(task)) return () -> toast("任务状态已变化，请重新查看最近传输。");
            if (HubFileService.busy()) return () -> toast("已有文件正在传输，请稍后再试。");
            if ("download".equals(task.optString("direction")) && !task.optBoolean("saved")) {
                Uri tree = Uri.parse(task.getString("uri"));
                if (grant != null) {
                    // A partially published document belongs to its original tree, not today's default.
                    if (!tree.equals(originalTree) || !tree.equals(grant.getData()))
                        throw new IOException("请选择原保存目录，下载进度已保留。");
                    checkSession();
                    HubFileDocuments.retainDirectoryGrant(activity, tree, grant);
                } else if (!HubFileDocuments.canSaveTo(activity, tree)) {
                    Pending request = new Pending(HubQuickBarModel.QUICK_SAVE, null, null);
                    request.resumeId = id;
                    request.originalTree = tree;
                    return () -> launch(request);
                }
            }
            return () -> {
                if (grant == null && (interrupted || !canDeliver())) return;
                if (HubFileService.busy()) toast("已有文件正在传输，请稍后再试。");
                else {
                    if ("download".equals(task.optString("direction"))) downloads.add(id);
                    else {
                        // Drop paste even for unattempted entries. Never adopt a persisted host ID.
                        retries.remove(id);
                        uploads.computeIfPresent(id, (key, upload) -> upload.remoteId.equals(task.opt("remoteId"))
                                ? new Upload(null, upload.remoteId) : null);
                        pendingUploads.add(id);
                    }
                    startQueue(id);
                }
            };
        });
    }

    private void afterRecentDismiss(AlertDialog dialog, Runnable action) {
        if (busy || recent != dialog || !dialog.isShowing() || !current()) return;
        recentFocus.dismiss(dialog, () -> {
            if (!busy && recent == null && current() && canDeliver()) action.run();
        });
    }

    private void locationAction(AlertDialog dialog, String id, Upload upload, String action) {
        afterRecentDismiss(dialog, () -> submit(() -> {
            authorize(true);
            if (uploads.get(id) != upload || !completedUpload(tasks.read(id), upload))
                throw new IOException("上传记录已变化，请重新查看最近传输。");
            checkSession(true);
            String message = requestLocation(action, upload.remoteId);
            return () -> toast(message);
        }));
    }

    private String requestLocation(String action, String remoteId) throws Exception {
        JSONObject body = identity().put("taskId", remoteId);
        boolean copy = "copy-path".equals(action);
        String operation = copy ? "复制路径" : "定位文件";
        String timeout = operation + "响应超时，请先在电脑上确认结果。";
        String failure = "电脑未确认" + operation + "，请检查接收目录。";
        // Desktop actions are never replayed. Even a successful reply could echo private data.
        try {
            JSONObject result = client.json(action, body);
            if (!Boolean.TRUE.equals(result.opt("success"))) return failure;
            return copy ? "文件路径已复制到电脑剪贴板。" : "已请求电脑在资源管理器中选中文件。";
        } catch (HubFileRetryPolicy.HttpFailure error) {
            switch (error.status) {
                case 401:
                case 403:
                    return copy ? "复制路径被拒绝，请核对当前远控的文件和剪贴板权限。"
                            : "定位文件被拒绝，请核对当前远控的文件权限。";
                case 404:
                    return "未找到上传记录或电脑端不支持此操作，请在接收目录查看文件。";
                case 409:
                    return operation + "未完成，请解锁电脑并检查接收目录中的文件是否有变化。";
                case 503:
                    return "电脑文件服务暂不可用，请稍后再试。";
                case 408:
                case 504:
                    return timeout;
                default:
                    return failure;
            }
        } catch (InterruptedIOException error) {
            return timeout;
        } catch (Exception error) {
            return failure;
        }
    }

    private static final class RecentRow extends LinearLayout {
        final TextView name, detail;
        final Button primary, locate, path;
        final LinearLayout locations;

        RecentRow(android.content.Context context) {
            super(context);
            setOrientation(VERTICAL);
            int side = HubUiKit.dp(context, 20);
            setPadding(side, HubUiKit.dp(context, 12), side, HubUiKit.dp(context, 8));
            name = HubUiKit.label(context, "", 16, HubStreamUi.TEXT, 2);
            name.setTypeface(null, android.graphics.Typeface.BOLD);
            name.setMaxLines(1);
            name.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
            addView(name, -1, -2);
            detail = HubUiKit.label(context, "", 14, HubStreamUi.MUTED, 3);
            detail.setPadding(0, HubUiKit.dp(context, 4), 0, HubUiKit.dp(context, 4));
            addView(detail, -1, -2);
            primary = action("");
            primary.setBackground(HubUiKit.rounded(context, HubStreamUi.SELECTED, 12));
            addView(primary, -1, -2);
            locations = new HubWindowLayout.ActionRow(context, 120, 4);
            locate = action("在电脑上定位");
            path = action("复制路径到电脑");
            locations.addView(locate);
            locations.addView(path);
            addView(locations, -1, -2);
        }

        private Button action(String label) {
            Button button = new Button(getContext(), null, android.R.attr.borderlessButtonStyle);
            button.setText(label);
            button.setTextColor(HubStreamUi.ACCENT);
            button.setTextSize(14);
            button.setMinHeight(HubUiKit.dp(getContext(), 48));
            button.setSingleLine(false);
            button.setPadding(0, HubUiKit.dp(getContext(), 6), 0, HubUiKit.dp(getContext(), 6));
            return button;
        }
    }

    private void showRecent(List<JSONObject> list, Map<String, Upload> retry) {
        if (list.isEmpty()) {
            toast("这台电脑暂无传输记录。");
            return;
        }
        boolean idle = !HubFileService.busy();
        BaseAdapter adapter = new BaseAdapter() {
            @Override public int getCount() { return list.size(); }
            @Override public String getItem(int position) { return list.get(position).optString("name"); }
            @Override public long getItemId(int position) { return position; }

            @Override public View getView(int position, View recycled, ViewGroup parent) {
                RecentRow row = recycled == null ? new RecentRow(parent.getContext()) : (RecentRow) recycled;
                AlertDialog dialog = recent;
                JSONObject task = list.get(position);
                String id = task.optString("id");
                Upload upload = uploads.get(id);
                boolean completed = completedUpload(task, upload);
                String direction = "upload".equals(task.optString("direction")) ? "上传" : "下载";
                if ("completed".equals(task.optString("state"))) direction = "已" + direction;
                String message = task.optString("message");
                String suffix = " · " + getItem(position);
                if (message.endsWith(suffix)) message = message.substring(0, message.length() - suffix.length());
                if (completed && upload.deliveryNotice != null) message = upload.deliveryNotice;
                else if (completed && (upload.focus == null || upload.pasteStopped || !upload.focus.valid()))
                    message = "已保存到电脑接收目录";
                row.name.setText(getItem(position));
                row.detail.setText(message.isEmpty() || "传输完成".equals(message)
                        ? direction : direction + " · " + message);
                row.locations.setVisibility(completed ? View.VISIBLE : View.GONE);
                row.locate.setOnClickListener(completed ? v -> locationAction(dialog, id, upload, "reveal") : null);
                row.path.setOnClickListener(completed ? v -> locationAction(dialog, id, upload, "copy-path") : null);
                boolean resume = idle && canResume(task);
                boolean paste = retry.get(id) == upload && retries.get(id) == upload && canPaste(task, upload);
                row.primary.setVisibility(resume || paste ? View.VISIBLE : View.GONE);
                if (resume) {
                    row.primary.setText("继续传输");
                    row.primary.setOnClickListener(v -> afterRecentDismiss(dialog, () -> resumeTransfer(id, null, null)));
                } else if (paste) {
                    row.primary.setText(upload.copyImage ? COPY_IMAGE : "手动粘贴");
                    row.primary.setOnClickListener(v -> afterRecentDismiss(dialog, () -> {
                        if (canPaste(task, upload) && retries.get(id) == upload)
                            retryPaste(id, upload, upload.focus.expiresAt);
                        else toast("原输入框授权已失效，请在电脑接收目录查看文件。");
                    }));
                } else {
                    row.primary.setText("");
                    row.primary.setOnClickListener(null);
                }
                return row;
            }
        };
        recent = HubStreamUi.dialog(activity).setTitle("最近传输")
                .setAdapter(adapter, null)
                .setNegativeButton("关闭", null).create();
        recent.setOnDismissListener(dialog -> recent = null);
        // Upload completion can beat the window focus callback when this dialog opens.
        onRemoteFocusLost();
        recent.show();
        recent.getListView().setItemsCanFocus(true);
    }

    private void toast(String text) {
        Toast.makeText(activity, text, Toast.LENGTH_SHORT).show();
    }

    public void close() {
        if (closed) return;
        closed = true;
        recentFocus.cancel();
        hideInlineAction();
        ViewTreeObserver observer = activity.getWindow().getDecorView().getViewTreeObserver();
        if (observer.isAlive()) observer.removeOnWindowFocusChangeListener(windowFocus);
        HubFileService.transferListeners.remove(this);
        pendingUploads.clear();
        uploads.clear();
        downloads.clear();
        retries.clear();
        pendingUploadNotices.clear();
        if (pending != null) pending.cleanup();
        pending = null;
        if (recent != null) recent.dismiss();
        client.cancel();
        worker.shutdown();
    }
}
