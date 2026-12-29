package com.limelight.streamhub;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.util.AtomicFile;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.*;
import java.util.function.Consumer;

/** Private task records contain document URIs and progress, never binding secrets. */
public final class HubFileTasks {
    public static final long MAX_BYTES = 2L * 1024 * 1024 * 1024;
    static final int MAX_TASKS = 64;
    private static final String UPLOAD_READ = "uploadReadTakenAt";
    // Activity and Service have separate stores in the same process (no android:process).
    // AtomicFile readers also recover/delete journals, so they must share the writers' lock.
    private static final Map<File, Object> LOCKS = new HashMap<>();
    private final ContentResolver resolver;
    private final File root;
    private final Object lock;

    public HubFileTasks(Context context) {
        resolver = context.getContentResolver();
        try {
            root = new File(context.getFilesDir(), "file-transfer").getCanonicalFile();
        } catch (IOException error) {
            throw new IllegalStateException("无法定位文件暂存目录。", error);
        }
        synchronized (LOCKS) {
            lock = LOCKS.computeIfAbsent(root, ignored -> new Object());
        }
        synchronized (lock) {
            if (!root.isDirectory() && !root.mkdirs() && !root.isDirectory())
                throw new IllegalStateException("无法创建文件暂存目录。");
        }
    }

    public static boolean isSizeAllowed(long size) {
        return size >= 0 && size <= MAX_BYTES;
    }

    private File record(String id) {
        if (!id.matches("[a-f0-9]{32}")) throw new IllegalArgumentException("文件任务标识无效。");
        return new File(root, id + ".json");
    }

    public File data(String id) {
        record(id);
        return new File(root, id + ".part");
    }

    public static boolean safeName(String name) {
        if (name == null
                || name.isEmpty()
                || name.length() > 180
                || name.endsWith(".")
                || name.endsWith(" ")
                || name.matches("(?s).*[\\x00-\\x1f<>:\"/\\\\|?*].*")) return false;
        String stem = name.split("\\.", 2)[0].toUpperCase(Locale.ROOT);
        return !stem.matches("CON|PRN|AUX|NUL|COM[1-9¹²³]|LPT[1-9¹²³]");
    }

    public JSONObject read(String id) throws Exception {
        synchronized (lock) {
            return readLocked(id);
        }
    }

    private TaskSnapshot readLocked(String id) throws Exception {
        try (InputStream input = new AtomicFile(record(id)).openRead();
                ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[2048];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (bytes.size() + count > 16384) throw new IOException("文件任务记录过大。");
                bytes.write(buffer, 0, count);
            }
            return new TaskSnapshot(root, bytes.toString("UTF-8"));
        }
    }

    /** Save a snapshot returned by create/read/list; conflicting edits require a fresh read. */
    public void save(JSONObject task) throws Exception {
        synchronized (lock) {
            // A detached JSON copy has no read baseline and cannot safely replace an existing task.
            if (!(task instanceof TaskSnapshot) || !root.equals(((TaskSnapshot) task).root))
                throw new IOException("请重新读取文件任务后再保存。");
            TaskSnapshot snapshot = (TaskSnapshot) task;
            JSONObject before = new JSONObject(snapshot.baseline);
            String id = before.getString("id");
            if (!id.equals(task.getString("id"))) throw new IOException("文件任务标识不能更改。");
            JSONObject proposed = new JSONObject(task.toString());
            // This read must succeed: an old callback must never recreate cleared history.
            JSONObject merged = readLocked(id);
            Set<String> keys = keys(before);
            keys.addAll(keys(proposed));
            for (String key : keys) {
                Object previous = before.opt(key),
                        next = proposed.opt(key),
                        current = merged.opt(key);
                if (same(previous, next)) continue;
                if (UPLOAD_READ.equals(key) || (merged.has(UPLOAD_READ) && "uri".equals(key)))
                    throw new IOException("上传文件授权不能更改。");
                if (!same(previous, current) && !same(next, current))
                    throw new IOException("文件任务已被更新，请重新读取后重试。");
                if (proposed.has(key)) merged.put(key, next);
                else merged.remove(key);
            }
            long takenAt = merged.optLong(UPLOAD_READ, -1);
            boolean finishedReading = takenAt >= 0 && !needsUploadSource(merged);
            if (finishedReading) merged.remove(UPLOAD_READ);
            writeLocked(merged);
            if (finishedReading) retireUploadReadLocked(merged.getString("uri"), takenAt);
            // Advance both the caller's view and its baseline, including other instances' edits.
            for (String key : keys(task)) task.remove(key);
            for (String key : keys(merged)) task.put(key, merged.get(key));
            snapshot.baseline = merged.toString();
        }
    }

    private static boolean needsUploadSource(JSONObject task) {
        return "upload".equals(task.optString("direction")) && !task.optBoolean("staged")
                && !"completed".equals(task.optString("state"))
                && !"cancelled".equals(task.optString("state"));
    }

    private JSONObject remainingUploadReaderLocked(String uri) throws Exception {
        // listLocked() skips unreadable records. A missing reader would break its next resume.
        File[] files = root.listFiles((dir, name) -> name.endsWith(".json") || name.endsWith(".json.bak"));
        if (files == null) throw new IOException("无法读取文件任务列表。");
        for (File file : files) {
            String name = file.getName();
            String id = name.substring(0, name.indexOf('.'));
            JSONObject other = readLocked(id);
            if (!id.equals(other.getString("id"))) throw new IOException("文件任务标识无效。");
            if (uri.equals(other.getString("uri")) && needsUploadSource(other)) return other;
        }
        return null;
    }

    private void retireUploadReadLocked(String uri, long takenAt) {
        try {
            JSONObject reader = remainingUploadReaderLocked(uri);
            Uri source = Uri.parse(uri);
            if (HubFileDocuments.uploadReadTime(resolver, source) != takenAt) return;
            if (reader == null) {
                resolver.releasePersistableUriPermission(source, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } else if (reader.optLong(UPLOAD_READ, -1) != takenAt) {
                // Transfer only the current grant. The reader may predate a revocation.
                writeLocked(reader.put(UPLOAD_READ, takenAt));
            }
        } catch (Exception unavailable) {
            // Keep the grant on uncertain ownership. Cleanup must not fail a committed transfer.
        }
    }

    private void writeLocked(JSONObject task) throws Exception {
        byte[] bytes = task.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (bytes.length > 16384) throw new IOException("文件任务记录过大。");
        AtomicFile file = new AtomicFile(record(task.getString("id")));
        FileOutputStream output = file.startWrite();
        try {
            output.write(bytes);
            file.finishWrite(output);
        } catch (Exception error) {
            file.failWrite(output);
            throw error;
        }
    }

    private static Set<String> keys(JSONObject object) {
        Set<String> keys = new HashSet<>();
        Iterator<String> iterator = object.keys();
        while (iterator.hasNext()) keys.add(iterator.next());
        return keys;
    }

    private static boolean same(Object left, Object right) throws Exception {
        if (left == right) return true;
        if (left == null || right == null) return false; // Missing and explicit JSON null differ.
        if (left instanceof JSONObject && right instanceof JSONObject) {
            JSONObject a = (JSONObject) left, b = (JSONObject) right;
            if (!keys(a).equals(keys(b))) return false;
            for (String key : keys(a)) if (!same(a.opt(key), b.opt(key))) return false;
            return true;
        }
        if (left instanceof JSONArray && right instanceof JSONArray) {
            JSONArray a = (JSONArray) left, b = (JSONArray) right;
            if (a.length() != b.length()) return false;
            for (int i = 0; i < a.length(); i++) if (!same(a.opt(i), b.opt(i))) return false;
            return true;
        }
        if (left instanceof Number && right instanceof Number)
            return JSONObject.numberToString((Number) left)
                    .equals(JSONObject.numberToString((Number) right));
        return left.equals(right);
    }

    // The baseline stays private and is never persisted or exposed as a task field.
    private static final class TaskSnapshot extends JSONObject {
        final File root;
        String baseline;

        TaskSnapshot(File root, String json) throws org.json.JSONException {
            super(json);
            this.root = root;
            baseline = json;
        }
    }

    public List<JSONObject> list() {
        synchronized (lock) {
            return listLocked();
        }
    }

    static boolean isQueued(JSONObject task, String computer) {
        return computer.equals(task.optString("computer")) && task.optBoolean("autoQueued")
                && !task.optBoolean("attempted") && "paused".equals(task.optString("state"));
    }

    public JSONObject nextQueued(String computer) {
        synchronized (lock) {
            return listLocked().stream()
                    .filter(task -> isQueued(task, computer))
                    .min(java.util.Comparator.comparingLong(task -> task.optLong("created")))
                    .orElse(null);
        }
    }

    private List<JSONObject> listLocked() {
        List<JSONObject> tasks = new ArrayList<>();
        File[] files = root.listFiles((directory, name) -> name.endsWith(".json"));
        if (files != null)
            for (File file : files)
                try {
                    tasks.add(readLocked(file.getName().replace(".json", "")));
                } catch (Exception ignored) {
                }
        tasks.sort((a, b) -> Long.compare(b.optLong("created"), a.optLong("created")));
        return tasks;
    }

    public JSONObject create(
            String computer,
            String direction,
            String uri,
            String name,
            long size,
            String remoteId,
            String sha256)
            throws Exception {
        return create(computer, direction, uri, name, size,
                new JSONObject().put("remoteId", remoteId).put("sha256", sha256), null);
    }

    private static JSONObject queued() throws Exception {
        return new JSONObject().put("remoteId", "").put("sha256", "").put("autoQueued", true);
    }

    String enqueueDownload(String computer, String tree, String rootId, JSONObject entry)
            throws Exception {
        return enqueueDownload(computer, tree, rootId, entry, null);
    }

    String enqueueDownload(String computer, String tree, String rootId, JSONObject entry,
            Consumer<String> onQueued) throws Exception {
        JSONObject task = queued().put("browseRootId", rootId).put("browsePath", entry.getString("path"))
                .putOpt("selectionVersion", entry.opt("selectionVersion"));
        return queue(computer, "download", tree, entry.getString("name"), entry.getLong("size"),
                task, null, onQueued);
    }

    String enqueueUpload(String computer, String uri, String name, long size) throws Exception {
        return enqueueUpload(computer, uri, name, size, null);
    }

    String enqueueUpload(String computer, String uri, String name, long size, Consumer<String> onQueued)
            throws Exception {
        return queue(computer, "upload", uri, name, size, queued(), null, onQueued);
    }

    String enqueuePhoto(String computer, File photo, Consumer<String> onQueued) throws Exception {
        long size = photo.length();
        if (size == 0 || !isSizeAllowed(size)) throw new IOException("没有收到可用的照片，请重新拍摄。");
        JSONObject task = queued().put("staged", true).put("sha256", sha256(photo, () -> {}));
        return queue(computer, "upload", "", photo.getName(), size, task, photo, onQueued);
    }

    private String queue(String computer, String direction, String uri, String name, long size, JSONObject task,
            File photo, Consumer<String> onQueued) throws Exception {
        synchronized (lock) {
            String id = create(computer, direction, uri, name, size, task, photo).getString("id");
            // A running service can read this record as soon as the shared store lock is released.
            if (onQueued != null) onQueued.accept(id);
            return id;
        }
    }

    static String sha256(File file, Runnable check) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = new FileInputStream(file)) {
            byte[] bytes = new byte[256 * 1024];
            int count;
            while ((count = input.read(bytes)) != -1) {
                check.run();
                digest.update(bytes, 0, count);
            }
        }
        return HubControlClient.hex(digest.digest());
    }

    // A running service can pick up a task as soon as its first record becomes visible.
    private JSONObject create(String computer, String direction, String uri, String name, long size,
            JSONObject task, File photo) throws Exception {
        synchronized (lock) {
            List<JSONObject> existing = listLocked();
            if (!safeName(name)) throw new IOException("文件名无效，请重命名后重新选择。");
            if (!isSizeAllowed(size)) throw new IOException("文件大小无效，单文件最多 2 GiB。");
            if (existing.size() >= MAX_TASKS)
                throw new IOException("传输记录已达 64 项，请清理已结束的记录后重试。");
            long reserved = size;
            for (JSONObject previous : existing)
                if (!"completed".equals(previous.optString("state"))
                        && !"cancelled".equals(previous.optString("state")))
                    reserved += previous.optLong("size");
            if (reserved > 4L * 1024 * 1024 * 1024)
                throw new IOException("未完成任务总大小超过 4 GiB，请等待传输完成后重试。");
            if (root.getUsableSpace() < size + 64L * 1024 * 1024)
                throw new IOException("本机暂存空间不足，请释放空间后重试。");
            long created =
                    Math.max(
                            System.currentTimeMillis(),
                            existing.stream()
                                            .mapToLong(previous -> previous.optLong("created"))
                                            .max()
                                            .orElse(0)
                                    + 1);
            String id = UUID.randomUUID().toString().replace("-", "");
            task.put("id", id)
                    .put("computer", computer)
                    .put("direction", direction)
                    .put("uri", uri)
                    .put("name", name)
                    .put("size", size)
                    .put("offset", 0)
                    .put("created", created)
                    .put("state", "paused")
                    .put("message", "等待传输");
            if (photo != null) Files.move(photo.toPath(), data(id).toPath());
            long takenAt = task.optBoolean("autoQueued") && needsUploadSource(task)
                    ? HubFileDocuments.takeUploadRead(resolver, Uri.parse(uri)) : -1;
            try {
                if (takenAt >= 0) task.put(UPLOAD_READ, takenAt);
                writeLocked(task);
                if (takenAt >= 0 && !record(id).isFile()) throw new IOException("无法保存上传任务。");
            } catch (Exception error) {
                if (photo != null) data(id).delete();
                if (takenAt >= 0) retireUploadReadLocked(uri, takenAt);
                throw error;
            }
            return new TaskSnapshot(root, task.toString());
        }
    }

    public void clearFinished() {
        synchronized (lock) {
            for (JSONObject task : listLocked())
                if ("completed".equals(task.optString("state"))
                        || ("cancelled".equals(task.optString("state"))
                                && !task.optBoolean("remoteCancelPending"))) {
                    String id = task.optString("id");
                    if (data(id).exists()) data(id).delete();
                    new AtomicFile(record(id)).delete();
                }
        }
    }
}
