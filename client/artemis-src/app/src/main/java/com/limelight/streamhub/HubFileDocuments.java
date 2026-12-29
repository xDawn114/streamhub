package com.limelight.streamhub;

import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import androidx.core.content.FileProvider;
import java.io.File;
import java.io.IOException;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Consumer;

/** The file page and the streaming shortcuts share the same persisted SAF destination. */
final class HubFileDocuments {
    private static final int READ = Intent.FLAG_GRANT_READ_URI_PERMISSION;
    private static final int WRITE = Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
    private static final String TREE = "downloadTree";

    private HubFileDocuments() {}

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences("hub_file_preferences", Context.MODE_PRIVATE);
    }

    static Uri savedDestination(Context context) {
        String value = preferences(context).getString(TREE, "");
        if (value.isEmpty()) return null;
        Uri uri = Uri.parse(value);
        return canSaveTo(context, uri) ? uri : null;
    }

    static boolean canSaveTo(Context context, Uri uri) {
        ContentResolver resolver = context.getContentResolver();
        return hasDirectoryGrant(resolver, uri) && supportsCreate(resolver, uri);
    }

    private static boolean hasDirectoryGrant(ContentResolver resolver, Uri uri) {
        try {
            for (UriPermission grant : resolver.getPersistedUriPermissions()) {
                // Publication must list existing names before it can safely create a document.
                if (uri.equals(grant.getUri()) && grant.isReadPermission() && grant.isWritePermission())
                    return true;
            }
        } catch (SecurityException denied) {
            return false;
        }
        return false;
    }

    private static boolean supportsCreate(ContentResolver resolver, Uri uri) {
        if (!ContentResolver.SCHEME_CONTENT.equals(uri.getScheme()) || !DocumentsContract.isTreeUri(uri))
            return false;
        Uri directory = DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri));
        String[] columns = {Document.COLUMN_MIME_TYPE, Document.COLUMN_FLAGS};
        try (Cursor cursor = resolver.query(directory, columns, null, null, null)) {
            if (cursor == null || !cursor.moveToFirst()) return false;
            String type = cursor.getString(cursor.getColumnIndexOrThrow(Document.COLUMN_MIME_TYPE));
            int flags = cursor.getInt(cursor.getColumnIndexOrThrow(Document.COLUMN_FLAGS));
            return Document.MIME_TYPE_DIR.equals(type) && (flags & Document.FLAG_DIR_SUPPORTS_CREATE) != 0;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    static Intent treePicker() {
        return new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .addFlags(READ | WRITE | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
    }

    static void retainDirectoryGrant(Context context, Uri uri, Intent result) {
        int flags = result.getFlags() & (READ | WRITE);
        if (uri == null || flags != (READ | WRITE))
            throw new SecurityException("所选目录缺少读写权限，请重新选择。");
        ContentResolver resolver = context.getContentResolver();
        if (!supportsCreate(resolver, uri))
            throw new SecurityException("所选目录不可用或无法创建文件，请重新选择。");
        try {
            resolver.takePersistableUriPermission(uri, flags);
        } catch (SecurityException denied) {
            throw new SecurityException("无法保留目录读写权限，请重新选择。");
        }
        if (!hasDirectoryGrant(resolver, uri))
            throw new SecurityException("无法保留目录读写权限，请重新选择。");
    }

    static boolean rememberDestination(Context context, Uri uri, Intent result) {
        retainDirectoryGrant(context, uri, result);
        SharedPreferences prefs = preferences(context);
        if (uri.toString().equals(prefs.getString(TREE, ""))) return false;
        // Existing queued transfers may still use an earlier directory; retain those grants.
        prefs.edit().putString(TREE, uri.toString()).apply();
        return true;
    }

    static Intent uploadPicker(boolean images) {
        if (images && Build.VERSION.SDK_INT >= 33) {
            return new Intent(MediaStore.ACTION_PICK_IMAGES).setType("image/*")
                    .putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX,
                            Math.min(HubFileTasks.MAX_TASKS, MediaStore.getPickImagesMaxLimit()));
        }
        return new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                .setType(images ? "image/*" : "*/*")
                .addCategory(Intent.CATEGORY_OPENABLE)
                .addFlags(READ | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
    }

    static Intent camera(Context context, File photo) {
        Uri uri = FileProvider.getUriForFile(context, context.getPackageName() + ".fileprovider", photo);
        Intent intent = new Intent(MediaStore.ACTION_IMAGE_CAPTURE)
                .putExtra(MediaStore.EXTRA_OUTPUT, uri)
                .addFlags(READ | WRITE);
        intent.setClipData(ClipData.newRawUri("InPalm", uri));
        return intent;
    }

    static Set<Uri> selected(Intent data) throws IOException {
        Set<Uri> files = new LinkedHashSet<>();
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri uri = clip.getItemAt(i).getUri();
                if (uri != null) files.add(uri);
            }
        }
        if (files.isEmpty() && data.getData() != null) files.add(data.getData());
        if (files.isEmpty()) throw new IOException("请选择文件。");
        return files;
    }

    static String enqueueUpload(Context context, HubFileTasks tasks, String computer, Uri uri)
            throws Exception {
        return enqueueUpload(context, tasks, computer, uri, null);
    }

    static String enqueueUpload(Context context, HubFileTasks tasks, String computer, Uri uri,
            Consumer<String> onQueued) throws Exception {
        String app = context.getPackageName();
        if (!ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())
                || (app + ".fileprovider").equals(uri.getAuthority())
                || (app + ".updates").equals(uri.getAuthority()))
            throw new IOException("请选择系统文件选择器中的文件。");
        ContentResolver resolver = context.getContentResolver();
        String[] columns = {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        String name;
        long size;
        try (Cursor cursor = resolver.query(uri, columns, null, null, null)) {
            if (cursor == null || !cursor.moveToFirst()) throw new IOException("选中文件不可读，请重新选择。");
            int display = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
            int length = cursor.getColumnIndex(OpenableColumns.SIZE);
            if (display < 0 || length < 0 || cursor.isNull(length))
                throw new IOException("无法读取文件大小，请先将文件保存到本机。");
            name = cursor.getString(display);
            size = cursor.getLong(length);
        }
        return tasks.enqueueUpload(computer, uri.toString(), name, size, onQueued);
    }

    private static UriPermission persistedGrant(ContentResolver resolver, Uri uri) {
        for (UriPermission grant : resolver.getPersistedUriPermissions())
            if (uri.equals(grant.getUri())) return grant;
        return null;
    }

    // Called under the queue lock. Taking an existing grant again changes its persisted time.
    static long takeUploadRead(ContentResolver resolver, Uri uri) {
        UriPermission previous = persistedGrant(resolver, uri);
        if (previous != null && previous.isReadPermission()) return -1;
        resolver.takePersistableUriPermission(uri, READ);
        return previous == null ? uploadReadTime(resolver, uri) : -1;
    }

    static long uploadReadTime(ContentResolver resolver, Uri uri) {
        if (DocumentsContract.isTreeUri(uri)) return -1;
        UriPermission grant;
        try {
            grant = persistedGrant(resolver, uri);
        } catch (SecurityException unavailable) {
            return -1;
        }
        return grant != null && grant.isReadPermission() && !grant.isWritePermission()
                ? grant.getPersistedTime() : -1;
    }
}
