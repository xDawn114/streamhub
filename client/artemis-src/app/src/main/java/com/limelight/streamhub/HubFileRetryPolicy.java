package com.limelight.streamhub;

import java.io.EOFException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import javax.net.ssl.SSLException;
import org.json.JSONException;
import org.json.JSONObject;

/** Retries only transient transport failures and never duplicates an unknown upload task. */
public final class HubFileRetryPolicy {
    private HubFileRetryPolicy() { }
    public static final int MAX_RETRIES = 3;
    public static final class HttpFailure extends IOException {
        public final int status;
        public final boolean canCopyImage, reselect, pasteUnavailable;
        enum PasteIssue { UNKNOWN, PUBLISH, COPY, CLIPBOARD_CHANGED, EDITOR_TIMEOUT, BITMAP_UNSUPPORTED }
        final PasteIssue pasteIssue;

        // Classify only known receipts. Never keep or display arbitrary host text.
        private static PasteIssue pasteIssue(Object message) {
            if (!(message instanceof String)) return PasteIssue.UNKNOWN;
            switch ((String) message) {
                case "无法确认剪贴板写入结果，内容可能已复制。未请求粘贴，请先核对电脑剪贴板，再从接收目录手动添加附件。":
                    return PasteIssue.PUBLISH;
                case "未能确认复制结果，图片可能已复制到电脑剪贴板。请核对剪贴板内容和目标窗口后再手动粘贴。":
                    return PasteIssue.COPY;
                case "无法确认电脑剪贴板仍是本次内容，已停止粘贴。请从接收目录手动添加文件。":
                    return PasteIssue.CLIPBOARD_CHANGED;
                case "编辑框没有响应，请先检查附件是否出现，再手动选择文件。":
                    return PasteIssue.EDITOR_TIMEOUT;
                case "图片已复制，编辑框未确认支持位图。请核对图片后手动粘贴或从接收目录添加附件。":
                    return PasteIssue.BITMAP_UNSUPPORTED;
                default:
                    return PasteIssue.UNKNOWN;
            }
        }

        public HttpFailure(int status, String message) { this(status, message, null); }

        public HttpFailure(int status, String message, String text) {
            super(message);
            this.status = status;
            JSONObject conflict = null;
            if ((status == 409 || status == 504) && text != null) {
                try {
                    conflict = new JSONObject(text);
                } catch (JSONException ignored) {
                    // A plain error message cannot authorize another action.
                }
            }
            pasteUnavailable = conflict != null && Boolean.TRUE.equals(conflict.opt("pasteUnavailable"));
            pasteIssue = status == 409 && pasteUnavailable && Boolean.FALSE.equals(conflict.opt("success"))
                    ? pasteIssue(conflict.opt("message")) : PasteIssue.UNKNOWN;
            boolean actionable = status == 409 && conflict != null && !pasteUnavailable;
            canCopyImage = actionable && Boolean.TRUE.equals(conflict.opt("canCopyImage"));
            reselect = actionable && Boolean.TRUE.equals(conflict.opt("reselect"));
        }
    }
    public static final class DiscoveryFailure extends IOException {
        public DiscoveryFailure(IOException cause) { super(cause.getMessage(), cause); }
    }
    public static boolean shouldRetry(Exception error, int retryCount, boolean hasRemoteTask) {
        if (retryCount >= MAX_RETRIES || retryCount < 0) return false;
        boolean transientHttp = false;
        ArrayDeque<Throwable> pending = new ArrayDeque<>();
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        pending.add(error);
        while (!pending.isEmpty()) {
            Throwable cause = pending.removeFirst();
            if (!visited.add(cause)) continue;
            if (cause instanceof SSLException) return false;
            if (cause instanceof HttpFailure) {
                if (!isTransientHttpStatus(((HttpFailure) cause).status)) return false;
                transientHttp = true;
            }
            if (cause.getCause() != null) pending.addLast(cause.getCause());
            for (Throwable suppressed : cause.getSuppressed()) pending.addLast(suppressed);
        }
        if (transientHttp) {
            // Discovery is safe to repeat only for transient server responses;
            // authentication and conflict errors need an explicit user action.
            if (error instanceof DiscoveryFailure) return true;
            if (!hasRemoteTask) return false;
            return true;
        }
        if (error instanceof DiscoveryFailure) return true;
        if (!hasRemoteTask) return false;
        return error instanceof SocketTimeoutException || error instanceof SocketException ||
                error instanceof ConnectException || error instanceof UnknownHostException || error instanceof EOFException;
    }
    private static boolean isTransientHttpStatus(int status) {
        return status == 408 || status == 429 || status == 500 || status == 502 || status == 503 || status == 504;
    }
    public static long delayMs(int retryCount) {
        if (retryCount < 0) throw new IllegalArgumentException("retryCount");
        return Math.min(8000L, 1000L << Math.min(retryCount, 3));
    }
}
