package com.limelight.streamhub;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Intent;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Looper;
import android.provider.DocumentsContract.Document;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.view.View;
import android.widget.Button;
import android.widget.ListView;
import androidx.core.content.FileProvider;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowAlertDialog;
import org.robolectric.shadows.ShadowContentResolver;
import org.robolectric.shadows.ShadowSystemClock;
import org.robolectric.shadows.ShadowToast;
import org.robolectric.shadows.ShadowViewRootImpl;
import org.robolectric.util.ReflectionHelpers;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
// AtomicFile must replace the existing queued record on Windows just as it does on Android.
@Config(sdk = 34, application = android.app.Application.class,
        shadows = HubFileTasksConcurrencyTest.PausingAtomicFile.class)
public class HubQuickTransferTest {
    private static final Uri TREE = Uri.parse("content://quick.documents/tree/receives");
    private static final Uri ONE = Uri.parse("content://quick.documents/document/one.jpg");
    private static final Uri TWO = Uri.parse("content://quick.documents/document/two.jpg");
    private static final int READ = Intent.FLAG_GRANT_READ_URI_PERMISSION;
    private static final int WRITE = Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
    private static final List<String> TRANSFERS = List.of(
            HubQuickBarModel.IMAGE, HubQuickBarModel.FILE, HubQuickBarModel.QUICK_SAVE);
    private ActivityController<Activity> controller;
    private Activity activity;
    private HubFileClient client;
    private HubFileTasks tasks;
    private HubQuickTransfer transfer;
    private final List<Intent> launched = new ArrayList<>();
    private final List<String> events = new ArrayList<>();
    private boolean active = true, foreground = true, canLaunch = true;
    private int code;

    @Before public void setUp() throws Exception {
        controller = Robolectric.buildActivity(Activity.class).setup();
        controller.windowFocusChanged(true);
        activity = controller.get();
        HubStore store = new HubStore(activity);
        store.put("invitation", "fixture");
        store.put("deviceId", "pc");
        store.put("clientId", "phone");
        tasks = new HubFileTasks(activity);
        ShadowContentResolver.registerProviderInternal("quick.documents", new Documents());
        client = mock(HubFileClient.class);
        when(client.isCurrent()).thenReturn(true);
        when(client.register()).thenReturn(new JSONObject().put("enabled", true).put("allowed", true));
        when(client.json(eq("focus"), any(JSONObject.class))).thenAnswer(call -> {
            events.add("focus");
            return new JSONObject().put("focusId", "original");
        });
        when(client.json(eq("paste"), any(JSONObject.class))).thenReturn(new JSONObject().put("success", true));
        when(client.json(eq("copy-image"), any(JSONObject.class))).thenReturn(new JSONObject().put("success", true));
        startTransfer("lease");
    }

    private void startTransfer(String lease) {
        activity.getIntent().putExtra("HubLeaseId", lease);
        ExecutorService worker = mock(ExecutorService.class);
        doAnswer(call -> {
            call.<Runnable>getArgument(0).run();
            return null;
        }).when(worker).execute(any(Runnable.class));
        transfer = new HubQuickTransfer(activity, "stream-host", lease, () -> active, () -> foreground, (intent, request) -> {
            events.add("launch");
            code = request;
            launched.add(intent);
            return canLaunch;
        }, client, worker);
    }

    @After public void tearDown() {
        transfer.close();
        idle();
        controller.pause().stop().destroy();
    }

    private static void idle() {
        shadowOf(Looper.getMainLooper()).idle();
    }

    private void run(String action) {
        transfer.run(action);
        idle();
    }

    private void result(Intent data) {
        transfer.result(code, Activity.RESULT_OK, data);
        idle();
    }

    private static JSONObject entry(String root, String path, String name) throws Exception {
        return new JSONObject().put("rootId", root).put("path", path).put("name", name).put("size", 3)
                .put("selectionVersion", ("desk".equals(root) ? "A" : "B").repeat(64));
    }

    private void selection(JSONArray files) throws Exception {
        when(client.json(eq("selection"), any(JSONObject.class)))
                .thenReturn(new JSONObject().put("success", true).put("files", files));
    }

    private void assertIdentity(JSONObject body) throws Exception {
        assertEquals("remote", body.getString("mode"));
        assertEquals("lease", body.getString("leaseId"));
        assertEquals("phone", body.getString("clientId"));
    }

    private void assertOnlySessionRequest(String expected) throws Exception {
        verify(client).connectSession("stream-host");
        verify(client, never()).connect();
        verify(client).register();
        ArgumentCaptor<String> action = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<JSONObject> body = ArgumentCaptor.forClass(JSONObject.class);
        verify(client).json(action.capture(), body.capture());
        assertEquals(expected, action.getValue());
        assertIdentity(body.getValue());
        assertEquals(3, body.getValue().length());
    }

    private String upload() throws Exception {
        run(HubQuickBarModel.FILE);
        result(new Intent().setData(ONE));
        return tasks.list().get(0).getString("id");
    }

    private void saveUploadState(String id, String state, String remoteId) throws Exception {
        JSONObject task = tasks.read(id);
        task.put("state", state).put("remoteId", remoteId);
        tasks.save(task);
        JSONObject saved = tasks.read(id);
        assertEquals(state, saved.getString("state"));
        assertEquals(remoteId, saved.getString("remoteId"));
        assertFalse(saved.has("focusId"));
        assertFalse(saved.has("leaseId"));
    }

    private JSONObject createRemote(String id, String remoteId) throws Exception {
        HubFileClient files = mock(HubFileClient.class);
        when(files.json(eq("tasks"), any(JSONObject.class)))
                .thenReturn(new JSONObject().put("task", new JSONObject().put("id", remoteId)));
        JSONObject task = tasks.read(id);
        assertEquals(remoteId, HubFileService.createUpload(files, task));
        ArgumentCaptor<JSONObject> created = ArgumentCaptor.forClass(JSONObject.class);
        verify(files).json(eq("tasks"), created.capture());
        JSONObject body = created.getValue();
        assertEquals(task.getString("name"), body.getString("name"));
        assertEquals(task.getLong("size"), body.getLong("size"));
        assertEquals(task.getString("sha256"), body.getString("sha256"));
        assertEquals(body.has("focusId") || body.has("leaseId") ? 4 : 3, body.length());
        assertFalse(body.has("focusId") && body.has("leaseId"));
        assertFalse(task.has("focusId"));
        assertFalse(task.has("leaseId"));
        saveUploadState(id, "running", remoteId);
        return body;
    }

    private void finish(String id, boolean completed) throws Exception {
        if (tasks.read(id).getString("remoteId").isEmpty()) createRemote(id, "pc-" + id);
        saveUploadState(id, completed ? "completed" : "paused", tasks.read(id).getString("remoteId"));
        HubFileService.transferListeners.forEach(listener -> listener.uploadFinished(id, completed ? "completed" : "paused"));
        idle();
    }

    @Test public void inactiveOrUnfocusedPlayerDropsAllThreeActionsWithoutAuthorization() throws Exception {
        active = false;
        for (String action : TRANSFERS) run(action);
        active = true;
        foreground = false;
        for (String action : TRANSFERS) run(action);
        foreground = true;
        transfer.onRemoteForeground();
        idle();
        verify(client, never()).connectSession(any());
        verify(client, never()).register();
        verify(client, never()).json(anyString(), any());
        assertTrue(launched.isEmpty());
        assertTrue(tasks.list().isEmpty());
        assertNull(shadowOf(activity.getApplication()).getNextStartedService());
    }

    @Test public void switchingToViewOnlyAndBackBeforeCompletionShouldRetireOriginalPaste() throws Exception {
        com.limelight.Game game = Robolectric.buildActivity(com.limelight.Game.class,
                new Intent().putExtra("HubManaged", true)).get();
        var conn = mock(com.limelight.nvstream.NvConnection.class);
        when(conn.isInputEnabled()).thenAnswer(call -> active);
        doAnswer(call -> active = call.getArgument(0)).when(conn).setInputEnabled(anyBoolean());
        var lease = mock(HubSessionLease.class);
        var trace = mock(HubStartupTrace.class);
        when(lease.setViewOnly(eq(trace), anyBoolean())).thenReturn(true);
        when(lease.isActiveVideo(trace)).thenReturn(true);
        when(trace.acceptsMedia()).thenReturn(true);
        ReflectionHelpers.setField(game, "conn", conn);
        ReflectionHelpers.setField(game, "connected", true);
        ReflectionHelpers.setField(game, "hubTransfer", transfer);
        ReflectionHelpers.setField(game, "hubSessionLease", lease);
        ReflectionHelpers.setField(game, "hubStartupTrace", trace);
        String id = upload();
        createRemote(id, "pc-" + id);
        ReflectionHelpers.callInstanceMethod(game, "toggleHubViewOnly");
        assertFalse(active);
        assertFalse(ReflectionHelpers.callInstanceMethod(game, "canTransfer"));
        ReflectionHelpers.callInstanceMethod(game, "toggleHubViewOnly");
        assertTrue(active);
        assertTrue(ReflectionHelpers.callInstanceMethod(game, "canTransfer"));
        finish(id, true);
        verify(client, never()).json(eq("paste"), any());
    }

    @Test public void inactivePickerResultsCannotQueueOrRetainGrantsAfterInputReturns() throws Exception {
        selection(new JSONArray().put(entry("desk", "one.txt", "one.txt")));
        for (String action : TRANSFERS) {
            run(action);
            Intent data = HubQuickBarModel.QUICK_SAVE.equals(action)
                    ? new Intent().setData(TREE).addFlags(READ | WRITE) : new Intent().setData(ONE);
            active = false;
            result(data);
            active = true;
            transfer.onRemoteForeground();
            result(data);
            assertTrue(action, tasks.list().isEmpty());
            assertTrue(action, activity.getContentResolver().getPersistedUriPermissions().isEmpty());
        }
        assertEquals(3, launched.size());
        assertNull(HubFileDocuments.savedDestination(activity));
        assertNull(shadowOf(activity.getApplication()).getNextStartedService());
    }

    @Test public void selectionNeverStartsAfterWindowChangesDuringAuthorization() throws Exception {
        when(client.register()).thenAnswer(call -> {
            controller.windowFocusChanged(false);
            controller.windowFocusChanged(true);
            return new JSONObject().put("enabled", true).put("allowed", true);
        });
        for (String action : TRANSFERS) run(action);
        verify(client, times(3)).register();
        verify(client, never()).json(eq("selection"), any());
        verify(client, never()).json(eq("focus"), any());
        assertTrue(launched.isEmpty());
    }

    @Test public void selectionReplyAfterFocusLossCannotStartSavedDownload() throws Exception {
        HubFileDocuments.rememberDestination(activity, TREE, new Intent().addFlags(READ | WRITE));
        JSONArray files = new JSONArray().put(entry("desk", "one.txt", "one.txt"));
        doAnswer(call -> {
            controller.windowFocusChanged(false);
            controller.windowFocusChanged(true);
            return new JSONObject().put("files", files);
        }).when(client).json(eq("selection"), any());
        run(HubQuickBarModel.QUICK_SAVE);
        transfer.onRemoteForeground();
        idle();
        assertTrue(tasks.list().isEmpty());
        assertNull(shadowOf(activity.getApplication()).getNextStartedService());
        doReturn(new JSONObject().put("files", files)).when(client).json(eq("selection"), any());
        run(HubQuickBarModel.QUICK_SAVE);
        assertEquals(1, tasks.list().size());
        assertNotNull(shadowOf(activity.getApplication()).getNextStartedService());
    }

    @Test public void preparedPickerDoesNotLaunchOverANewWindowOrOnReturn() throws Exception {
        selection(new JSONArray().put(entry("desk", "one.txt", "one.txt")));
        for (String action : List.of(HubQuickBarModel.QUICK_SAVE, HubQuickBarModel.CAMERA,
                HubQuickBarModel.IMAGE, HubQuickBarModel.FILE)) {
            transfer.run(action);
            foreground = false;
            idle();
            foreground = true;
            transfer.onRemoteForeground();
            idle();
            assertTrue(action, launched.isEmpty());
        }
        run(HubQuickBarModel.FILE);
        assertEquals(1, launched.size());
    }

    private void brieflyLoseFocusBeforeMainCallback() {
        // ActivityController.windowFocusChanged drains the pending launch before notifying listeners.
        for (boolean focused : new boolean[]{false, true}) {
            ReflectionHelpers.callInstanceMethod(activity.getWindow().getDecorView().getViewTreeObserver(),
                    "dispatchOnWindowFocusChange", ReflectionHelpers.ClassParameter.from(boolean.class, focused));
        }
        idle();
    }

    @Test public void pendingPickerDiscardedEvenAfterBriefFocusLoss() {
        transfer.run(HubQuickBarModel.IMAGE);
        assertTrue(launched.isEmpty());
        brieflyLoseFocusBeforeMainCallback();
        assertTrue(launched.isEmpty());
        run(HubQuickBarModel.IMAGE);
        assertEquals(1, launched.size());
    }

    @Test public void recentDialogBlocksNewTransfersBeforeWindowFocusChanges() throws Exception {
        tasks.enqueueUpload("pc", ONE.toString(), "one.jpg", 3);
        AlertDialog dialog = recent();
        assertTrue(dialog.isShowing());
        for (String action : TRANSFERS) run(action);
        dialog.dismiss();
        idle();
        transfer.onRemoteForeground();
        idle();
        verify(client, never()).register();
        verify(client, never()).json(anyString(), any());
        assertTrue(launched.isEmpty());
        assertEquals(1, tasks.list().size());
        assertNull(shadowOf(activity.getApplication()).getNextStartedService());
    }

    @Test public void uploadCompletingUnderRecentDialogCannotAutoPasteBeforeFocusCallback() throws Exception {
        String id = upload();
        createRemote(id, "pc-" + id);
        AlertDialog dialog = recent();
        assertTrue(dialog.isShowing());
        // The dialog is already visible, but the player has not received window focus loss yet.
        assertTrue(activity.hasWindowFocus());
        finish(id, true);
        dialog.dismiss();
        idle();
        transfer.onRemoteForeground();
        idle();
        verify(client, never()).json(eq("paste"), any());
        verify(client, never()).json(eq("copy-image"), any());
        assertEquals("completed", tasks.read(id).getString("state"));
        assertTrue(recentButton(recent(), 0, "手动粘贴").performClick());
        idle();
        ArgumentCaptor<JSONObject> paste = ArgumentCaptor.forClass(JSONObject.class);
        verify(client).json(eq("paste"), paste.capture());
        assertEquals("pc-" + id, paste.getValue().getString("taskId"));
        assertEquals("original", paste.getValue().getString("focusId"));
    }

    @Test public void recentListDoesNotReopenAfterBriefFocusLoss() throws Exception {
        upload();
        transfer.run(HubQuickBarModel.RECENT);
        brieflyLoseFocusBeforeMainCallback();
        transfer.onRemoteForeground();
        idle();
        assertNull(ShadowAlertDialog.getLatestAlertDialog());
        assertTrue(recent().isShowing());
    }

    @Test public void recentResumeAfterDismissalChecksTheCurrentWindow() throws Exception {
        String id = upload();
        shadowOf(activity.getApplication()).getNextStartedService();
        finish(id, false);
        AlertDialog dialog = recent();
        assertTrue(recentButton(dialog, 0, "继续传输").performClick());
        foreground = false;
        idle();
        foreground = true;
        transfer.onRemoteForeground();
        idle();
        assertNull(shadowOf(activity.getApplication()).getNextStartedService());
        selectFirst(recent());
        assertEquals(id, shadowOf(activity.getApplication()).getNextStartedService().getStringExtra("id"));
    }

    @Test public void firstSaveUsesOriginalSelectionAndReusesTheFilePageDirectory() throws Exception {
        selection(new JSONArray().put(entry("desk", "中文 目录/one.txt", "one.txt"))
                .put(entry("work", "two.txt", "two.txt")));
        run(HubQuickBarModel.QUICK_SAVE);
        assertEquals(1, launched.size());
        Intent picker = launched.get(0);
        assertEquals(Intent.ACTION_OPEN_DOCUMENT_TREE, picker.getAction());
        assertEquals(READ | WRITE | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION, picker.getFlags());
        assertTrue(tasks.list().isEmpty());
        assertOnlySessionRequest("selection");
        result(new Intent().setData(TREE).addFlags(READ | WRITE));
        result(new Intent().setData(TREE).addFlags(READ | WRITE));
        verify(client, times(1)).json(eq("selection"), any());
        assertEquals(2, tasks.list().size());
        JSONObject first = tasks.nextQueued("pc"), second = tasks.list().get(0);
        assertEquals("download", first.getString("direction"));
        assertEquals(TREE.toString(), first.getString("uri"));
        assertEquals("desk", first.getString("browseRootId"));
        assertEquals("中文 目录/one.txt", first.getString("browsePath"));
        assertEquals("work", second.getString("browseRootId"));
        assertEquals("two.txt", second.getString("browsePath"));
        assertEquals("A".repeat(64), first.getString("selectionVersion"));
        assertEquals("B".repeat(64), second.getString("selectionVersion"));
        assertEquals("", first.getString("remoteId"));
        assertEquals(TREE, HubFileDocuments.savedDestination(activity));
        Intent service = shadowOf(activity.getApplication()).getNextStartedService();
        assertEquals(HubFileService.class.getName(), service.getComponent().getClassName());
        assertEquals(first.getString("id"), service.getStringExtra("id"));
        assertNull(shadowOf(activity.getApplication()).getNextStartedService());
        run(HubQuickBarModel.QUICK_SAVE);
        assertEquals(1, launched.size());
        assertEquals(4, tasks.list().size());
        verify(client, times(2)).json(eq("selection"), any());
        verify(client, never()).json(eq("focus"), any());
        verify(client, never()).json(eq("paste"), any());
        verify(client, never()).json(eq("copy-image"), any());
    }

    @Test public void quickSaveDistinguishesSharingSelectionTimeoutAndBadRepliesBeforeQueueing() throws Exception {
        String detail = "original /private/path";
        doThrow(new HubFileRetryPolicy.HttpFailure(403, detail))
                .doThrow(new HubFileRetryPolicy.HttpFailure(409, detail))
                .doThrow(new HubFileRetryPolicy.HttpFailure(504, detail))
                .doThrow(new java.net.SocketTimeoutException(detail))
                .doReturn(new JSONObject().put("files", detail))
                .when(client).json(eq("selection"), any());
        for (String hint : List.of("共享目录", "资源管理器", "超时", "超时", "选中")) {
            run(HubQuickBarModel.QUICK_SAVE);
            String message = ShadowToast.getTextOfLatestToast();
            assertTrue(message, message.contains(hint));
            assertFalse(message.contains(detail));
        }
        assertTrue(launched.isEmpty());
        assertTrue(tasks.list().isEmpty());
        verify(client, times(5)).json(eq("selection"), any());
    }

    @Test public void accessFailureIsSeparateFromDesktopActionAndCannotLeakItsResponse() throws Exception {
        String detail = "original /private/path";
        doThrow(new HubFileRetryPolicy.HttpFailure(403, detail))
                .doThrow(new java.io.InterruptedIOException(detail))
                .doThrow(new org.json.JSONException(detail)).when(client).register();
        for (String hint : List.of("文件权限", "超时", "文件服务")) {
            run(HubQuickBarModel.IMAGE);
            String message = ShadowToast.getTextOfLatestToast();
            assertTrue(message, message.contains(hint));
            assertFalse(message.contains(detail));
        }
        assertTrue(launched.isEmpty());
        verify(client, never()).json(anyString(), any());
    }

    @Test public void emptySelectionReadOnlyTreeAndCancelledPickerNeverQueue() throws Exception {
        selection(new JSONArray());
        run(HubQuickBarModel.QUICK_SAVE);
        assertTrue(launched.isEmpty());
        selection(new JSONArray().put(entry("desk", "one.txt", "one.txt")));
        run(HubQuickBarModel.QUICK_SAVE);
        result(new Intent().setData(TREE).addFlags(READ));
        assertNull(HubFileDocuments.savedDestination(activity));
        run(HubQuickBarModel.QUICK_SAVE);
        transfer.result(code, Activity.RESULT_CANCELED, null);
        result(new Intent().setData(TREE).addFlags(READ | WRITE));
        assertTrue(tasks.list().isEmpty());
        assertEquals(2, launched.size());
        assertNull(shadowOf(activity.getApplication()).getNextStartedService());
    }

    @Test public void missingOrInvalidSelectionVersionCannotPromptOrQueueAnyFile() throws Exception {
        for (Object version : new Object[] {null, JSONObject.NULL, "F".repeat(63), "G".repeat(64), 123}) {
            selection(new JSONArray().put(entry("desk", "one.txt", "one.txt"))
                    .put(entry("work", "two.txt", "two.txt").put("selectionVersion", version)));
            run(HubQuickBarModel.QUICK_SAVE);
            assertTrue(ShadowToast.getTextOfLatestToast().contains("第 2 个"));
        }
        assertTrue(launched.isEmpty());
        assertTrue(tasks.list().isEmpty());
    }

    @Test public void cancelledTreeResultCannotClaimTheNextSelection() throws Exception {
        selection(new JSONArray().put(entry("desk", "old.txt", "old.txt")));
        run(HubQuickBarModel.QUICK_SAVE);
        int cancelled = code;
        transfer.result(cancelled, Activity.RESULT_CANCELED, null);
        selection(new JSONArray().put(entry("work", "new.txt", "new.txt")));
        run(HubQuickBarModel.QUICK_SAVE);
        Uri old = Uri.parse("content://quick.documents/tree/old");
        transfer.result(cancelled, Activity.RESULT_OK, new Intent().setData(old).addFlags(READ | WRITE));
        idle();
        assertNull(HubFileDocuments.savedDestination(activity));
        assertTrue(tasks.list().isEmpty());
        assertNull(shadowOf(activity.getApplication()).getNextStartedService());

        foreground = false; // onActivityResult can precede onResume.
        result(new Intent().setData(TREE).addFlags(READ | WRITE));
        assertEquals(1, tasks.list().size());
        assertEquals("new.txt", tasks.nextQueued("pc").getString("browsePath"));
        assertEquals(TREE.toString(), tasks.nextQueued("pc").getString("uri"));
    }

    @Test public void leavingStreamAfterFirstRecordDoesNotSplitAnAcceptedSelection() throws Exception {
        JSONArray files = spy(new JSONArray().put(entry("desk", "one.txt", "one.txt"))
                .put(entry("work", "two.txt", "two.txt")).put(entry("work", "three.txt", "three.txt")));
        selection(files);
        run(HubQuickBarModel.QUICK_SAVE);
        doAnswer(call -> {
            assertEquals(1, tasks.list().size());
            active = false;
            transfer.close();
            return call.callRealMethod();
        }).when(files).getJSONObject(1);
        result(new Intent().setData(TREE).addFlags(READ | WRITE));
        assertFalse(active);
        assertEquals(3, tasks.list().size());
        assertEquals("one.txt", tasks.nextQueued("pc").getString("name"));
        assertEquals("two.txt", tasks.list().get(1).getString("name"));
        assertEquals("three.txt", tasks.list().get(0).getString("name"));
        assertNotNull(shadowOf(activity.getApplication()).getNextStartedService());
        assertNull(shadowOf(activity.getApplication()).getNextStartedService());
    }

    @Test public void sameNameFromDifferentRootsKeepsBothSelectionsAndTheirOrder() throws Exception {
        selection(new JSONArray().put(entry("desk", "one/photo.jpg", "photo.jpg"))
                .put(entry("work", "two/photo.jpg", "photo.jpg")));
        run(HubQuickBarModel.QUICK_SAVE);
        result(new Intent().setData(TREE).addFlags(READ | WRITE));
        assertEquals(2, tasks.list().size());
        JSONObject first = tasks.nextQueued("pc"), second = tasks.list().get(0);
        assertEquals("desk", first.getString("browseRootId"));
        assertEquals("one/photo.jpg", first.getString("browsePath"));
        assertEquals("work", second.getString("browseRootId"));
        assertEquals("two/photo.jpg", second.getString("browsePath"));
        assertNotEquals(tasks.data(first.getString("id")), tasks.data(second.getString("id")));
        assertEquals(first.getString("id"), shadowOf(activity.getApplication())
                .getNextStartedService().getStringExtra("id"));
        assertNull(shadowOf(activity.getApplication()).getNextStartedService());
    }

    @Test public void unusableReplacementCannotDisplaceTheOldDirectoryOrStartDownloads() throws Exception {
        Intent grant = new Intent().addFlags(READ | WRITE);
        HubFileDocuments.rememberDestination(activity, TREE, grant);
        Uri unusable = Uri.parse("content://quick.documents/tree/no-create");
        assertThrows(SecurityException.class,
                () -> HubFileDocuments.rememberDestination(activity, unusable, grant));
        assertFalse(activity.getContentResolver().getPersistedUriPermissions().stream()
                .anyMatch(permission -> unusable.equals(permission.getUri())));
        assertEquals(TREE, HubFileDocuments.savedDestination(activity));
        activity.getContentResolver().releasePersistableUriPermission(TREE, READ);
        assertNull(HubFileDocuments.savedDestination(activity));
        selection(new JSONArray().put(entry("desk", "one.txt", "one.txt")));
        run(HubQuickBarModel.QUICK_SAVE);
        assertEquals(Intent.ACTION_OPEN_DOCUMENT_TREE, launched.get(0).getAction());
        result(new Intent().setData(TREE).addFlags(WRITE));
        assertTrue(tasks.list().isEmpty());
        assertNull(shadowOf(activity.getApplication()).getNextStartedService());
    }

    @Test public void badSelectionMetadataRejectsTheWholeSnapshotBeforeRequestingATree() throws Exception {
        JSONObject valid = entry("desk", "one.txt", "one.txt");
        for (JSONObject invalid : List.of(entry("", "two.txt", "two.txt"),
                entry("desk", "../two.txt", "two.txt"), entry("desk", "two.txt", "other.txt"),
                entry("desk", "two\n\n.txt", "two\n\n.txt"),
                entry("desk", "two.txt", "two.txt").put("size", -0.5),
                entry("desk", "two.txt", "two.txt").put("size", 3.5),
                entry("desk", "two.txt", "two.txt").put("size", HubFileTasks.MAX_BYTES + 1))) {
            selection(new JSONArray().put(valid).put(invalid));
            run(HubQuickBarModel.QUICK_SAVE);
            assertTrue(ShadowToast.getTextOfLatestToast().contains("第 2 个"));
        }
        assertTrue(launched.isEmpty());
        assertTrue(tasks.list().isEmpty());
    }

    @Test public void fileAccessAndUploadPermissionPrecedeAnyShortcutOrPicker() throws Exception {
        when(client.register()).thenReturn(new JSONObject().put("enabled", false).put("allowed", true),
                new JSONObject().put("enabled", true).put("allowed", false),
                new JSONObject().put("enabled", true).put("allowed", true).put("uploadAllowed", false));
        run(HubQuickBarModel.QUICK_SAVE);
        run(HubQuickBarModel.CAMERA);
        run(HubQuickBarModel.IMAGE);
        run(HubQuickBarModel.CLIPBOARD);
        verify(client, times(3)).register();
        verify(client, never()).json(anyString(), any());
        assertTrue(launched.isEmpty());
    }

    @Test public void uploadPermissionDenialBlocksBothPickersButNotAuthorizedDownloads() throws Exception {
        when(client.register()).thenReturn(new JSONObject().put("enabled", true).put("allowed", true)
                .put("uploadAllowed", false));
        selection(new JSONArray().put(entry("desk", "one.txt", "one.txt")));
        run(HubQuickBarModel.IMAGE);
        run(HubQuickBarModel.FILE);
        verify(client, never()).json(anyString(), any());
        assertTrue(launched.isEmpty());
        run(HubQuickBarModel.QUICK_SAVE);
        assertEquals(1, launched.size());
        assertEquals(Intent.ACTION_OPEN_DOCUMENT_TREE, launched.get(0).getAction());
        result(new Intent().setData(TREE).addFlags(READ | WRITE));
        verify(client, times(3)).register();
        verify(client).json(eq("selection"), any());
        verify(client, never()).json(eq("focus"), any());
        assertEquals(1, tasks.list().size());
        assertEquals("download", tasks.nextQueued("pc").getString("direction"));
    }

    @Test public void filePickerOwnsOneReadOnlyRequestAndQueuesOnlyTheFirstResult() throws Exception {
        transfer.run(HubQuickBarModel.FILE);
        transfer.run(HubQuickBarModel.IMAGE); // Still preparing the first picker.
        idle();
        run(HubQuickBarModel.QUICK_SAVE); // Already waiting for its result.
        assertEquals(List.of("focus", "launch"), events);
        Intent picker = launched.get(0);
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, picker.getAction());
        assertEquals("*/*", picker.getType());
        assertTrue(picker.hasCategory(Intent.CATEGORY_OPENABLE));
        assertTrue(picker.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false));
        assertEquals(READ | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION, picker.getFlags());
        assertTrue(tasks.list().isEmpty());
        assertNull(shadowOf(activity.getApplication()).getNextStartedService());
        result(new Intent().setData(ONE));
        result(new Intent().setData(TWO));
        assertOnlySessionRequest("focus");
        assertEquals(1, tasks.list().size());
        JSONObject task = tasks.nextQueued("pc");
        assertEquals("upload", task.getString("direction"));
        assertEquals(ONE.toString(), task.getString("uri"));
        Intent service = shadowOf(activity.getApplication()).getNextStartedService();
        assertEquals(task.getString("id"), service.getStringExtra("id"));
        assertNull(shadowOf(activity.getApplication()).getNextStartedService());
    }

    @Test public void photoPickerKeepsOrderDeduplicatesAndPastesOnlyCompletedRemoteIds() throws Exception {
        run(HubQuickBarModel.IMAGE);
        assertEquals(List.of("focus", "launch"), events);
        Intent picker = launched.get(0);
        assertEquals(MediaStore.ACTION_PICK_IMAGES, picker.getAction());
        assertEquals("image/*", picker.getType());
        assertEquals(0, picker.getFlags() & WRITE);
        int limit = picker.getIntExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, 0);
        assertTrue(limit > 1 && limit <= HubFileTasks.MAX_TASKS);
        ClipData clip = ClipData.newRawUri("one", ONE);
        clip.addItem(new ClipData.Item(TWO));
        clip.addItem(new ClipData.Item(ONE));
        Intent data = new Intent().setData(ONE);
        data.setClipData(clip);
        transfer.result(code + 1, Activity.RESULT_OK, data);
        assertTrue(tasks.list().isEmpty());
        result(data);
        result(data);
        assertOnlySessionRequest("focus");
        assertEquals(2, tasks.list().size());
        JSONObject first = tasks.nextQueued("pc"), second = tasks.list().get(0);
        assertEquals("upload", first.getString("direction"));
        assertEquals("upload", second.getString("direction"));
        assertEquals(ONE.toString(), first.getString("uri"));
        assertEquals(TWO.toString(), second.getString("uri"));
        assertFalse(first.has("leaseId"));
        assertFalse(first.has("focusId"));
        verify(client, never()).json(eq("paste"), any());
        String id = first.getString("id");
        assertEquals("original", createRemote(id, "pc-" + id).getString("focusId"));
        String secondId = second.getString("id");
        assertEquals("original", createRemote(secondId, "pc-" + secondId).getString("focusId"));
        finish(id, true);
        finish(id, true);
        finish(second.getString("id"), true);
        ArgumentCaptor<JSONObject> pasted = ArgumentCaptor.forClass(JSONObject.class);
        verify(client, times(2)).json(eq("paste"), pasted.capture());
        assertEquals("pc-" + id, pasted.getAllValues().get(0).getString("taskId"));
        assertEquals("pc-" + second.getString("id"), pasted.getAllValues().get(1).getString("taskId"));
        for (JSONObject body : pasted.getAllValues()) {
            assertIdentity(body);
            assertEquals(5, body.length());
            assertEquals("original", body.getString("focusId"));
        }
        verify(client).json(eq("focus"), any());
    }

    @Test @Config(sdk = 28) public void olderAndroidUsesOpenableImageDocuments() {
        run(HubQuickBarModel.IMAGE);
        Intent picker = launched.get(0);
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, picker.getAction());
        assertEquals("image/*", picker.getType());
        assertTrue(picker.hasCategory(Intent.CATEGORY_OPENABLE));
        assertTrue(picker.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false));
        assertTrue((picker.getFlags() & Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION) != 0);
    }

    @Test public void badSecondUriDoesNotStrandTheFirstUploadOrExposePrivateFiles() throws Exception {
        run(HubQuickBarModel.FILE);
        ClipData clip = ClipData.newRawUri("one", ONE);
        Uri privateFile = Uri.parse("content://" + activity.getPackageName() + ".fileprovider/files/internal");
        clip.addItem(new ClipData.Item(privateFile));
        Intent data = new Intent();
        data.setClipData(clip);
        result(data);
        assertEquals(1, tasks.list().size());
        JSONObject task = tasks.nextQueued("pc");
        assertEquals(ONE.toString(), task.getString("uri"));
        Intent service = shadowOf(activity.getApplication()).getNextStartedService();
        assertEquals(task.getString("id"), service.getStringExtra("id"));
        assertThrows(IOException.class, () -> HubFileDocuments.enqueueUpload(activity, tasks, "pc",
                Uri.parse("file:///private/file.bin")));
    }

    @Test public void cancelledAndRejectedLaunchesReleaseTheSlotAndIgnoreLateResults() {
        canLaunch = false;
        run(HubQuickBarModel.FILE);
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, launched.get(0).getAction());
        assertEquals("*/*", launched.get(0).getType());
        result(new Intent().setData(ONE));
        canLaunch = true;
        run(HubQuickBarModel.FILE);
        run(HubQuickBarModel.IMAGE);
        assertEquals(2, launched.size());
        transfer.result(code, Activity.RESULT_CANCELED, null);
        result(new Intent().setData(ONE));
        run(HubQuickBarModel.FILE);
        active = false;
        result(new Intent().setData(ONE));
        active = true;
        run(HubQuickBarModel.FILE);
        assertEquals(4, launched.size());
        assertTrue(tasks.list().isEmpty());
    }

    @Test public void cancelledFileCannotClaimTheNextFileRequest() throws Exception {
        verifyCancelledUpload(HubQuickBarModel.FILE);
    }

    @Test public void cancelledImageCannotClaimTheNextImageRequest() throws Exception {
        verifyCancelledUpload(HubQuickBarModel.IMAGE);
    }

    private void verifyCancelledUpload(String action) throws Exception {
        run(action);
        int cancelled = code;
        transfer.result(cancelled, Activity.RESULT_CANCELED, null);
        run(action);
        transfer.result(cancelled, Activity.RESULT_OK, new Intent().setData(ONE));
        idle();
        assertTrue(tasks.list().isEmpty());
        result(new Intent().setData(TWO));
        assertEquals(1, tasks.list().size());
        assertEquals(TWO.toString(), tasks.nextQueued("pc").getString("uri"));
    }

    @Test public void cameraUsesOnlyItsGrantedOutputAndCleansUpOnFailureCancelAndClose() throws Exception {
        // FileProvider's Android path separator differs from the Windows Robolectric host.
        try (MockedStatic<FileProvider> provider = mockStatic(FileProvider.class)) {
            List<File> outputs = new ArrayList<>();
            String authority = activity.getPackageName() + ".fileprovider";
            provider.when(() -> FileProvider.getUriForFile(eq(activity), eq(authority), any(File.class)))
                    .thenAnswer(call -> {
                        File file = call.getArgument(2);
                        outputs.add(file);
                        return Uri.parse("content://" + authority + "/cache/" + file.getName());
                    });
            canLaunch = false;
            run(HubQuickBarModel.CAMERA);
            assertFalse(outputs.get(0).exists());
            canLaunch = true;
            run(HubQuickBarModel.CAMERA);
            int cancelled = code;
            transfer.result(cancelled, Activity.RESULT_CANCELED, null);
            assertFalse(outputs.get(1).exists());
            run(HubQuickBarModel.CAMERA);
            Intent camera = launched.get(2);
            assertEquals(MediaStore.ACTION_IMAGE_CAPTURE, camera.getAction());
            assertEquals(READ | WRITE, camera.getFlags() & (READ | WRITE));
            assertEquals(camera.getClipData().getItemAt(0).getUri(), camera.getParcelableExtra(MediaStore.EXTRA_OUTPUT));
            byte[] photo = {1, 2, 3};
            Files.write(outputs.get(2).toPath(), photo);
            transfer.result(cancelled, Activity.RESULT_OK, null);
            idle();
            assertTrue(tasks.list().isEmpty());
            assertTrue(outputs.get(2).exists());
            result(null);
            assertFalse(outputs.get(2).exists());
            JSONObject task = tasks.nextQueued("pc");
            assertTrue(task.getBoolean("staged"));
            assertEquals(3, task.getLong("size"));
            assertEquals("039058C6F2C0CB492C533B0A4D14EF77CC0F78ABCCCED5287D84A1A2011CFB81", task.getString("sha256"));
            assertArrayEquals(photo, Files.readAllBytes(tasks.data(task.getString("id")).toPath()));
            assertEquals("original", createRemote(task.getString("id"), "pc-camera").getString("focusId"));
            run(HubQuickBarModel.CAMERA);
            transfer.close();
            assertFalse(outputs.get(3).exists());
        }
    }

    private void completeAcrossPause(boolean pauseAtReply, boolean pauseBeforeUi, boolean loseFocus) throws Exception {
        String id = upload();
        String remote = "pc-pause-reply";
        assertEquals("original", createRemote(id, remote).getString("focusId"));
        tasks.save(tasks.read(id).put("staged", true));
        ServiceController<HubFileService> service = Robolectric.buildService(HubFileService.class).create();
        try (MockedConstruction<HubFileClient> clients = mockConstruction(HubFileClient.class, (files, context) ->
                when(files.json(eq("tasks/" + remote), isNull())).thenAnswer(call -> {
                    JSONObject reply = new JSONObject().put("task", new JSONObject().put("state", "completed"));
                    if (pauseAtReply) HubFileService.pause();
                    return reply;
                }))) {
            service.get().runTask(id, false);
            assertEquals(1, clients.constructed().size());
            assertEquals("completed", tasks.read(id).getString("state"));
            verify(client, never()).json(eq("paste"), any());
            if (pauseBeforeUi) HubFileService.pause();
            if (loseFocus) {
                transfer.onRemoteFocusLost();
                transfer.onRemoteForeground();
            }
            transfer.uploadFinished(id, "completed");
            idle();
            transfer.onRemoteForeground();
            int expected = pauseAtReply || pauseBeforeUi || loseFocus ? 0 : 1;
            verify(client, times(expected)).json(eq("paste"), any());
            verify(client, never()).json(eq("copy-image"), any());
            assertNull(copyAction());
            if (pauseAtReply || pauseBeforeUi) {
                assertTrue(ShadowToast.getTextOfLatestToast().contains("未粘贴"));
                AlertDialog dialog = recent();
                assertLocationActions(dialog, 0, true);
                assertFalse(firstRow(dialog).contains("手动粘贴"));
                assertFalse(firstRow(dialog).contains("复制图片到电脑"));
                selectFirst(dialog);
                verify(client, never()).json(eq("paste"), any());
            }
        } finally {
            service.destroy();
        }
    }

    @Test public void pauseAsCompletedUploadReplyReturnsRetiresPaste() throws Exception {
        completeAcrossPause(true, false, false);
    }

    @Test public void pauseBetweenCompletedUploadAndUiRetiresPaste() throws Exception {
        completeAcrossPause(false, true, false);
    }

    @Test public void pauseAndBriefFocusLossDoNotRestoreManualDelivery() throws Exception {
        completeAcrossPause(true, false, true);
    }

    @Test public void ordinaryCompletedReplyIsDeliveredOnlyOnce() throws Exception {
        completeAcrossPause(false, false, false);
    }

    @Test public void pauseDuringSessionCheckAfterUploadCannotStartPaste() throws Exception {
        String id = upload();
        String remote = "pc-pause-worker";
        createRemote(id, remote);
        tasks.save(tasks.read(id).put("staged", true));
        ServiceController<HubFileService> service = Robolectric.buildService(HubFileService.class).create();
        try (MockedConstruction<HubFileClient> clients = mockConstruction(HubFileClient.class, (files, context) ->
                when(files.json(eq("tasks/" + remote), isNull())).thenReturn(
                        new JSONObject().put("task", new JSONObject().put("state", "completed"))))) {
            service.get().runTask(id, false);
            assertEquals("completed", tasks.read(id).getString("state"));
            verify(client, never()).json(eq("paste"), any());
            doAnswer(call -> {
                HubFileService.pause();
                return null;
            }).when(client).check();
            idle();
            transfer.onRemoteForeground();
            verify(client, never()).json(eq("paste"), any());
            verify(client, never()).json(eq("copy-image"), any());
            assertTrue(ShadowToast.getTextOfLatestToast().contains("未粘贴"));
        } finally {
            service.destroy();
        }
    }

    @Test public void pauseInactiveSessionAndCloseRetireAutomaticPasteEvenOnDuplicateCompletion() throws Exception {
        String paused = upload();
        finish(paused, false);
        finish(paused, true);
        String inactive = upload();
        active = false;
        finish(inactive, true);
        active = true;
        finish(inactive, true);
        String closed = upload();
        createRemote(closed, "pc-closed");
        transfer.close();
        finish(closed, true);
        verify(client, never()).json(eq("paste"), any());
        verify(client).cancel();
        assertEquals(3, tasks.list().size());
    }

    @Test public void interruptionAfterSelectionRequiresExplicitPasteEvenIfFocusReturnsBeforeUploadEnds() throws Exception {
        String id = upload();
        createRemote(id, "pc-after-selection");
        controller.windowFocusChanged(false);
        controller.windowFocusChanged(true);
        transfer.onRemoteForeground();
        finish(id, true);
        finish(id, true);
        verify(client, never()).json(eq("paste"), any());
        verify(client, never()).json(eq("copy-image"), any());
        assertEquals("completed", tasks.read(id).getString("state"));
        assertTrue(ShadowToast.getTextOfLatestToast().contains("手动粘贴"));
        AlertDialog dialog = recent();
        assertTrue(firstRow(dialog).contains("手动粘贴"));
        selectFirst(dialog);
        ArgumentCaptor<JSONObject> sent = ArgumentCaptor.forClass(JSONObject.class);
        verify(client).json(eq("paste"), sent.capture());
        assertEquals("original", sent.getValue().getString("focusId"));
        assertEquals("pc-after-selection", sent.getValue().getString("taskId"));
    }

    @Test public void pauseDuringFinalSessionCheckCannotRearmAnUploadOnReturn() throws Exception {
        String id = upload();
        createRemote(id, "pc-between-checks");
        doAnswer(call -> {
            transfer.onRemoteFocusLost();
            transfer.onRemoteForeground();
            return null;
        }).when(client).check();
        finish(id, true);
        verify(client, never()).json(eq("paste"), any());
        verify(client, never()).json(eq("copy-image"), any());
        assertTrue(ShadowToast.getTextOfLatestToast().contains("手动粘贴"));
    }

    @Test public void interruptionRetiresTheWholeBatchButNotTheNextPickerResult() throws Exception {
        run(HubQuickBarModel.IMAGE);
        ClipData clip = ClipData.newRawUri("one", ONE);
        clip.addItem(new ClipData.Item(TWO));
        Intent data = new Intent();
        data.setClipData(clip);
        result(data);
        assertEquals(2, tasks.list().size());
        transfer.onRemoteFocusLost();
        transfer.onRemoteForeground();
        for (JSONObject task : tasks.list()) finish(task.getString("id"), true);
        verify(client, never()).json(eq("paste"), any());
        verify(client, never()).json(eq("copy-image"), any());
        AlertDialog dialog = recent();
        assertTrue(firstRow(dialog).contains("手动粘贴"));
        assertTrue(recentText(dialog, 1).contains("手动粘贴"));
        dialog.dismiss();
        idle();
        String next = upload();
        createRemote(next, "pc-next-selection");
        finish(next, true);
        ArgumentCaptor<JSONObject> sent = ArgumentCaptor.forClass(JSONObject.class);
        verify(client).json(eq("paste"), sent.capture());
        assertEquals("pc-next-selection", sent.getValue().getString("taskId"));
    }

    @Test public void focusLossDuringThePickerDoesNotBlockTheAcceptedSelection() throws Exception {
        run(HubQuickBarModel.IMAGE);
        controller.windowFocusChanged(false);
        result(new Intent().setData(ONE));
        controller.windowFocusChanged(true);
        transfer.onRemoteForeground();
        String id = tasks.list().get(0).getString("id");
        finish(id, true);
        verify(client).json(eq("paste"), any());
    }

    @Test public void earlyPickerResultQueuesButUnfocusedCompletionOnlyOffersManualPaste() throws Exception {
        run(HubQuickBarModel.FILE);
        foreground = false;
        result(new Intent().setData(ONE));
        String id = tasks.list().get(0).getString("id");
        finish(id, true);
        int before = ShadowToast.shownToastCount();
        transfer.onRemoteForeground();
        assertEquals(before, ShadowToast.shownToastCount());
        foreground = true;
        transfer.onRemoteForeground();
        assertTrue(ShadowToast.getTextOfLatestToast().contains("最近传输"));
        transfer.onRemoteForeground();
        assertEquals(before + 1, ShadowToast.shownToastCount());
        finish(id, true);
        verify(client, never()).json(eq("paste"), any());
        run(HubQuickBarModel.RECENT);
        AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
        assertTrue(recentButton(dialog, 0, "手动粘贴").performClick());
        idle();
        verify(client).json(eq("paste"), any());
    }

    @Test public void returningAfterGrantExpiresOnlyReportsTheSavedFile() throws Exception {
        String id = upload();
        foreground = false;
        finish(id, true);
        ShadowSystemClock.advanceBy(Duration.ofSeconds(91));
        foreground = true;
        transfer.onRemoteForeground();
        assertTrue(ShadowToast.getTextOfLatestToast().contains("接收目录"));
        assertFalse(firstRow(recent()).contains("手动粘贴"));
        verify(client, never()).json(eq("paste"), any());
        verify(client, never()).json(eq("copy-image"), any());
    }

    @Test public void focusReturnAfterCloseCannotShowOrDeliverPendingUpload() throws Exception {
        String id = upload();
        foreground = false;
        finish(id, true);
        int before = ShadowToast.shownToastCount();
        transfer.close();
        foreground = true;
        transfer.onRemoteForeground();
        assertEquals(before, ShadowToast.shownToastCount());
        verify(client, never()).json(eq("paste"), any());
    }

    @Test public void anotherPickerCannotReceiveAPreviousAutomaticPaste() throws Exception {
        String id = upload();
        run(HubQuickBarModel.IMAGE);
        finish(id, true);
        transfer.result(code, Activity.RESULT_CANCELED, null);
        idle();
        verify(client, never()).json(eq("paste"), any());
        assertEquals("completed", tasks.read(id).getString("state"));
    }

    @Test public void changedBindingRejectsPickerResultsAndCompletion() throws Exception {
        String id = upload();
        createRemote(id, "pc-original");
        run(HubQuickBarModel.FILE);
        new HubStore(activity).put("deviceId", "other-pc");
        result(new Intent().setData(TWO));
        finish(id, true);
        assertEquals(1, tasks.list().size());
        verify(client, never()).json(eq("paste"), any());
    }

    @Test public void completionRequiresBothTheSessionTicketAndACompletedRemoteUpload() throws Exception {
        String running = upload();
        createRemote(running, "pc-partial");
        String noRemote = upload();
        createRemote(noRemote, "pc-missing");
        saveUploadState(noRemote, "completed", "");
        HubFileService.transferListeners.forEach(listener -> {
            listener.uploadFinished(running, "completed");
            listener.uploadFinished(noRemote, "completed");
        });
        idle();
        String ordinary = tasks.enqueueUpload("pc", ONE.toString(), "one.jpg", 3);
        assertEquals(3, createRemote(ordinary, "pc-ordinary").length());
        finish(ordinary, true);
        AlertDialog dialog = recent();
        for (int row = 0; row < 3; row++) assertLocationActions(dialog, row, false);
        verify(client, never()).json(eq("paste"), any());
    }

    @Test public void missingFocusStillTransfersToInboxWithoutPasting() throws Exception {
        doThrow(new IOException("no target")).when(client).json(eq("focus"), any());
        String id = upload();
        assertEquals("lease", createRemote(id, "pc-inbox").getString("leaseId"));
        finish(id, true);
        verify(client, never()).json(eq("paste"), any());
    }

    @Test public void recentRetryMustDismissItsDialogBeforeSendingPasteOrCopy() throws Exception {
        for (boolean image : new boolean[]{false, true}) {
            ShadowSystemClock.advanceBy(Duration.ofSeconds(1));
            doThrow(image ? copyOffered() : new IOException("focus changed"))
                    .doReturn(new JSONObject().put("success", true)).when(client).json(eq("paste"), any());
            String id = upload();
            finish(id, true);
            AlertDialog dialog = recent();
            String action = image ? "copy-image" : "paste";
            String label = image ? "复制图片到电脑" : "手动粘贴";
            assertTrue(firstRow(dialog).contains(label));
            doAnswer(call -> {
                assertFalse(dialog.isShowing());
                return new JSONObject().put("success", true);
            }).when(client).json(eq(action), any());
            selectFirst(dialog);
            assertFalse(dialog.isShowing());
            assertTrue(ShadowToast.getTextOfLatestToast().contains(image ? "已复制" : "已请求粘贴"));
        }
    }

    @Test public void manualCopyCancelledDuringDismissalIsNotSentWhenFocusReturns() throws Exception {
        offerSingleImage();
        AlertDialog dialog = recent();
        assertTrue(recentButton(dialog, 0, "复制图片到电脑").performClick());
        foreground = false;
        idle();
        foreground = true;
        transfer.onRemoteForeground();
        idle();
        verify(client, never()).json(eq("copy-image"), any());
        assertTrue(firstRow(recent()).contains("复制图片到电脑"));
    }

    @Test public void manualRetryAfterHostRejectionUsesOriginalFocusAndNeverAnotherComputer() throws Exception {
        doThrow(new IOException("focus changed")).doReturn(new JSONObject().put("success", true))
                .when(client).json(eq("paste"), any());
        String id = upload();
        finish(id, true);
        tasks.create("other", "upload", "", "private.txt", 1, "other-task", "");
        run(HubQuickBarModel.RECENT);
        AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
        assertEquals(1, dialog.getListView().getCount());
        assertNotNull(recentButton(dialog, 0, "手动粘贴"));
        verify(client).json(eq("paste"), any());
        assertTrue(recentButton(dialog, 0, "手动粘贴").performClick());
        idle();
        ArgumentCaptor<JSONObject> pasted = ArgumentCaptor.forClass(JSONObject.class);
        verify(client, times(2)).json(eq("paste"), pasted.capture());
        verify(client).json(eq("focus"), any());
        for (JSONObject body : pasted.getAllValues()) {
            assertEquals("original", body.getString("focusId"));
            assertEquals("pc-" + id, body.getString("taskId"));
        }
    }

    private static HubFileRetryPolicy.HttpFailure copyOffered() {
        return assertThrows(HubFileRetryPolicy.HttpFailure.class, () -> HubFileClient.pasteResult(
                409, "{\"success\":false,\"canCopyImage\":true,\"message\":\"private-data\"}"));
    }

    private View copyAction() {
        ArrayList<View> matches = new ArrayList<>();
        activity.findViewById(android.R.id.content).findViewsWithText(matches, "复制图片到电脑", View.FIND_VIEWS_WITH_TEXT);
        assertTrue(matches.size() <= 1);
        return matches.isEmpty() ? null : matches.get(0);
    }

    private View offerSingleImage() throws Exception {
        doThrow(copyOffered()).when(client).json(eq("paste"), any());
        finish(upload(), true);
        View action = copyAction();
        assertNotNull(action);
        return action;
    }

    private AlertDialog recent() {
        run(HubQuickBarModel.RECENT);
        return ShadowAlertDialog.getLatestAlertDialog();
    }

    private AlertDialog focusedRecent() {
        AlertDialog dialog = recent();
        controller.windowFocusChanged(false);
        foreground = false;
        View decor = dialog.getWindow().getDecorView();
        ShadowViewRootImpl window = Shadow.extract(decor.getParent());
        window.callWindowFocusChanged(true);
        idle();
        assertTrue(decor.hasWindowFocus());
        assertFalse(activity.hasWindowFocus());
        return dialog;
    }

    private static String firstRow(AlertDialog dialog) {
        return recentText(dialog, 0);
    }

    private static String recentText(AlertDialog dialog, int row) {
        return visibleText(dialog.getListView().getAdapter().getView(row, null, dialog.getListView()));
    }

    private static String visibleText(View view) {
        if (view.getVisibility() != View.VISIBLE) return "";
        if (view instanceof android.widget.TextView) return ((android.widget.TextView) view).getText().toString();
        StringBuilder result = new StringBuilder();
        if (view instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) result.append(visibleText(group.getChildAt(i))).append('\n');
        }
        return result.toString();
    }

    private static void selectFirst(AlertDialog dialog) {
        for (String label : List.of("手动粘贴", "复制图片到电脑", "继续传输")) {
            View action = recentButton(dialog, 0, label);
            if (action == null) continue;
            assertTrue(action.performClick());
            idle();
            return;
        }
        assertFalse(dialog.getListView().performItemClick(null, 0, 0));
        dialog.dismiss();
        idle();
    }

    private static View recentButton(AlertDialog dialog, int row, String label) {
        View item = dialog.getListView().getAdapter().getView(row, null, dialog.getListView());
        return recentButton(item, label);
    }

    private static View recentButton(View item, String label) {
        ArrayList<View> matches = new ArrayList<>();
        item.findViewsWithText(matches, label, View.FIND_VIEWS_WITH_TEXT);
        matches.removeIf(view -> !(view instanceof Button));
        assertTrue(matches.size() <= 1);
        return matches.isEmpty() ? null : matches.get(0);
    }

    private static void assertLocationActions(AlertDialog dialog, int row, boolean visible) {
        for (String label : List.of("定位", "复制路径")) {
            View button = recentButton(dialog, row, label);
            assertEquals(label, visible, button != null);
            if (visible) assertTrue(button.isEnabled() && button.isClickable());
        }
    }

    private void assertLocationRequest(String action, String remoteId) throws Exception {
        ArgumentCaptor<JSONObject> sent = ArgumentCaptor.forClass(JSONObject.class);
        verify(client).json(eq(action), sent.capture());
        JSONObject body = sent.getValue();
        assertIdentity(body);
        assertEquals(remoteId, body.getString("taskId"));
        assertEquals(4, body.length());
    }

    @Test public void locationActionsRequireTheOneShotSessionClient() throws Exception {
        HubFileClient unconnected = new HubFileClient(activity);
        for (String path : List.of("reveal", "copy-path")) {
            IOException error = assertThrows(IOException.class, () -> unconnected.json(path, new JSONObject()));
            assertTrue(error.getMessage().contains("原远控会话"));
        }
    }

    @Test public void onlyTheExplicitRetryButtonCanPasteAndItCannotRepeat() throws Exception {
        doThrow(new HubFileRetryPolicy.HttpFailure(409, "rejected"))
                .doReturn(new JSONObject().put("success", true)).when(client).json(eq("paste"), any());
        finish(upload(), true);
        View recent = recentButton(activity.findViewById(android.R.id.content), "最近传输");
        assertNotNull(recent);
        assertFalse(recent.isFocusable());
        assertTrue(recent.performClick());
        idle();
        AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
        assertFalse(dialog.getListView().performItemClick(null, 0, 0));
        idle();
        assertTrue(dialog.isShowing());
        verify(client).json(eq("paste"), any());
        View retry = recentButton(dialog, 0, "手动粘贴");
        assertTrue(retry.performClick());
        retry.performClick();
        idle();
        verify(client, times(2)).json(eq("paste"), any());
        verify(client).json(eq("focus"), any());
        String delivered = firstRow(recent());
        assertTrue(delivered, delivered.contains("已请求粘贴") && !delivered.contains("已粘贴"));
        assertFalse(delivered.contains("手动粘贴"));
    }

    @Test public void recentShortcutExpiresAndCannotFollowTheUserOutOfTheStream() throws Exception {
        doThrow(new HubFileRetryPolicy.HttpFailure(409, "rejected")).when(client).json(eq("paste"), any());
        View content = activity.findViewById(android.R.id.content);
        for (boolean leave : new boolean[]{false, true}) {
            finish(upload(), true);
            View shortcut = recentButton(content, "最近传输");
            assertNotNull(shortcut);
            if (leave) transfer.onRemoteFocusLost();
            else shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(8));
            assertNull(recentButton(content, "最近传输"));
            shortcut.performClick();
            idle();
            assertNull(ShadowAlertDialog.getLatestAlertDialog());
        }
        verify(client, times(2)).json(eq("paste"), any());
        verify(client, never()).json(eq("copy-image"), any());
    }

    @Test public void alreadyDetachedInlineActionExpiresWithoutReopeningTheTransfer() throws Exception {
        doThrow(new HubFileRetryPolicy.HttpFailure(409, "rejected")).when(client).json(eq("paste"), any());
        finish(upload(), true);
        View shortcut = recentButton(activity.findViewById(android.R.id.content), "最近传输");
        assertNotNull(shortcut);
        ((android.view.ViewGroup) shortcut.getParent()).removeView(shortcut);
        transfer.onRemoteFocusLost();
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(8));
        shortcut.performClick();
        idle();
        assertNull(ShadowAlertDialog.getLatestAlertDialog());
        verify(client).json(eq("paste"), any());
    }

    @Test public void expiredButtonAlreadyOnScreenNeverReauthorizesOrPastes() throws Exception {
        doThrow(new HubFileRetryPolicy.HttpFailure(409, "rejected")).when(client).json(eq("paste"), any());
        finish(upload(), true);
        View retry = recentButton(recent(), 0, "手动粘贴");
        ShadowSystemClock.advanceBy(Duration.ofSeconds(91));
        assertTrue(retry.performClick());
        idle();
        verify(client).json(eq("paste"), any());
        verify(client).json(eq("focus"), any());
        assertTrue(ShadowToast.getTextOfLatestToast().contains("已失效"));
        assertNull(recentButton(recent(), 0, "手动粘贴"));
    }

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    public void recentActionsFitNarrowAndWideWindowsAndRecycledRowsClearButtons() throws Exception {
        doThrow(new HubFileRetryPolicy.HttpFailure(409, "rejected")).when(client).json(eq("paste"), any());
        finish(upload(), true);
        String saved = tasks.create("pc", "download", TREE.toString(), "文档.pdf", 3, "pc-download", "").getString("id");
        tasks.save(tasks.read(saved).put("state", "completed").put("message", "传输完成"));
        ListView list = recent().getListView();
        assertEquals("文档.pdf", list.getItemAtPosition(0));
        View row = list.getAdapter().getView(1, null, list);
        for (int width : new int[]{264, 480}) {
            row.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            row.layout(0, 0, width, row.getMeasuredHeight());
            for (String label : List.of("手动粘贴", "定位", "复制路径")) {
                Button action = (Button) recentButton(row, label);
                assertTrue(action.getHeight() >= HubUiKit.dp(activity, 48));
                assertTrue(action.getLayout().getHeight() <= action.getHeight() - action.getCompoundPaddingTop()
                        - action.getCompoundPaddingBottom());
            }
            Button locate = (Button) recentButton(row, "定位");
            assertEquals(width == 264, locate.getTop() < recentButton(row, "复制路径").getTop());
            String directory = System.getenv("STREAMHUB_RENDER_ROOT");
            if (directory != null && !directory.isEmpty()) {
                var bitmap = android.graphics.Bitmap.createBitmap(width, row.getHeight(), android.graphics.Bitmap.Config.ARGB_8888);
                bitmap.eraseColor(HubStreamUi.SURFACE);
                row.draw(new android.graphics.Canvas(bitmap));
                try (var output = Files.newOutputStream(new File(directory, "recent-" + width + ".png").toPath())) {
                    assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, output));
                } finally {
                    bitmap.recycle();
                }
            }
        }
        View oldAction = recentButton(row, "手动粘贴");
        assertSame(row, list.getAdapter().getView(0, row, list));
        assertNull(recentButton(row, "手动粘贴"));
        assertFalse(oldAction.performClick());
        assertTrue(visibleText(row).contains("已下载"));
        assertFalse(visibleText(row).contains("原输入框"));
        verify(client).json(eq("paste"), any());
    }

    @Test public void recentListRecyclesMixedDownloadsAndCompletedUploadsDuringMeasurement() throws Exception {
        doThrow(new IOException("no target")).when(client).json(eq("focus"), any());
        String id = upload();
        finish(id, true);
        tasks.create("pc", "download", TREE.toString(), "one.txt", 3, "pc-download", "");
        AlertDialog dialog = recent();
        assertTrue(firstRow(dialog).contains("下载"));
        ListView list = dialog.getListView();
        list.measure(View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.AT_MOST));
        list.layout(0, 0, list.getMeasuredWidth(), list.getMeasuredHeight());
        assertEquals(2, list.getChildCount());
        View uploadRow = list.getAdapter().getView(1, null, list);
        View downloadRow = list.getAdapter().getView(0, uploadRow, list);
        for (String label : List.of("定位", "复制路径")) {
            assertNull(recentButton(list.getChildAt(0), label));
            assertNotNull(recentButton(list.getChildAt(1), label));
            assertNull(recentButton(downloadRow, label));
        }
        when(client.json(eq("reveal"), any())).thenReturn(
                new JSONObject().put("success", true).put("message", "已定位"));
        assertTrue(recentButton(list.getChildAt(1), "定位").performClick());
        idle();
        assertLocationRequest("reveal", "pc-" + id);
    }

    @Test public void inboxActionsAreExplicitSeparateAndBoundToTheSelectedCompletedUpload() throws Exception {
        doThrow(new IOException("no target")).when(client).json(eq("focus"), any());
        String first = upload();
        finish(first, true);
        String second = upload();
        finish(second, true);
        AlertDialog dialog = recent();
        assertLocationActions(dialog, 0, true);
        assertLocationActions(dialog, 1, true);
        assertFalse(firstRow(dialog).contains("粘贴"));
        verify(client, never()).json(eq("reveal"), any());
        verify(client, never()).json(eq("copy-path"), any());
        when(client.json(eq("reveal"), any())).thenAnswer(call -> {
            assertFalse(dialog.isShowing());
            return new JSONObject().put("success", true).put("message", "电脑已选中文件。");
        });
        View locate = recentButton(dialog, 1, "定位");
        assertTrue(locate.performClick());
        locate.performClick();
        idle();
        assertLocationRequest("reveal", "pc-" + first);
        assertEquals("已请求电脑在资源管理器中选中文件。", ShadowToast.getTextOfLatestToast());
        verify(client, never()).json(eq("copy-path"), any());
        AlertDialog next = recent();
        when(client.json(eq("copy-path"), any())).thenAnswer(call -> {
            assertFalse(next.isShowing());
            return new JSONObject().put("success", true).put("message", "路径已复制到电脑剪贴板。");
        });
        assertTrue(recentButton(next, 0, "复制路径").performClick());
        idle();
        assertLocationRequest("copy-path", "pc-" + second);
        assertEquals("文件路径已复制到电脑剪贴板。", ShadowToast.getTextOfLatestToast());
        verify(client, times(2)).json(eq("focus"), any());
        verify(client, never()).json(eq("paste"), any());
        verify(client, never()).json(eq("copy-image"), any());
        assertEquals("completed", tasks.read(second).getString("state"));
    }

    @Test public void locationDoesNotConsumeAnExistingImageCopyOrRenewAnExpiredFocus() throws Exception {
        offerSingleImage();
        AlertDialog dialog = recent();
        assertTrue(firstRow(dialog).contains("复制图片到电脑"));
        assertLocationActions(dialog, 0, true);
        doThrow(copyOffered()).when(client).json(eq("copy-path"), any());
        recentButton(dialog, 0, "复制路径").performClick();
        idle();
        verify(client).json(eq("copy-path"), any());
        assertNull(copyAction());
        AlertDialog retry = recent();
        assertTrue(firstRow(retry).contains("复制图片到电脑"));
        retry.dismiss();
        idle();
        ShadowSystemClock.advanceBy(Duration.ofSeconds(91));
        AlertDialog expired = recent();
        assertLocationActions(expired, 0, true);
        assertFalse(firstRow(expired).contains("复制图片到电脑"));
        verify(client).json(eq("focus"), any());
        verify(client).json(eq("paste"), any());
        verify(client, never()).json(eq("copy-image"), any());
    }

    @Test public void locationErrorsGiveLocalGuidanceWithoutReplayingOrEchoing() throws Exception {
        doThrow(new IOException("no target")).when(client).json(eq("focus"), any());
        finish(upload(), true);
        String echoed = "lease /private/file";
        doThrow(new HubFileRetryPolicy.HttpFailure(403, echoed))
                .doThrow(new HubFileRetryPolicy.HttpFailure(409, echoed))
                .doThrow(new HubFileRetryPolicy.HttpFailure(504, echoed))
                .doThrow(new java.net.SocketTimeoutException(echoed))
                .doReturn(new JSONObject().put("success", true).put("message", echoed))
                .when(client).json(eq("copy-path"), any());
        for (String hint : List.of("剪贴板权限", "接收目录", "超时", "超时", "已复制到电脑剪贴板")) {
            recentButton(recent(), 0, "复制路径").performClick();
            idle();
            String message = ShadowToast.getTextOfLatestToast();
            assertTrue(message, message.contains(hint));
            assertFalse(message.contains(echoed));
        }
        doThrow(new HubFileRetryPolicy.HttpFailure(403, echoed)).when(client).json(eq("reveal"), any());
        recentButton(recent(), 0, "定位").performClick();
        idle();
        String message = ShadowToast.getTextOfLatestToast();
        assertTrue(message, message.contains("文件权限"));
        assertFalse(message.contains("剪贴板"));
        verify(client, times(5)).json(eq("copy-path"), any());
        verify(client).json(eq("reveal"), any());
        verify(client, never()).json(eq("paste"), any());
    }

    @Test public void locationFailureNeverEchoesTheRequestOrOffersAPaste() throws Exception {
        doThrow(new IOException("no target")).when(client).json(eq("focus"), any());
        String id = upload();
        finish(id, true);
        String echoed = "lease /private/file";
        doThrow(new IOException(echoed)).when(client).json(eq("reveal"), any());
        recentButton(recent(), 0, "定位").performClick();
        idle();
        assertFalse(ShadowToast.getTextOfLatestToast().contains(echoed));
        when(client.json(eq("copy-path"), any())).thenReturn(new JSONObject().put("success", false).put("message", echoed));
        recentButton(recent(), 0, "复制路径").performClick();
        idle();
        assertFalse(ShadowToast.getTextOfLatestToast().contains(echoed));
        verify(client).json(eq("reveal"), any());
        verify(client).json(eq("copy-path"), any());
        assertEquals("completed", tasks.read(id).getString("state"));
        assertFalse(firstRow(recent()).contains("粘贴"));
        verify(client, never()).json(eq("paste"), any());
        verify(client, never()).json(eq("copy-image"), any());
    }

    @Test public void recentLocationWaitsForPlayerFocusAfterDialogDismissal() throws Exception {
        finish(upload(), true);
        AlertDialog dialog = focusedRecent();
        recentButton(dialog, 0, "定位").performClick();
        idle();
        assertFalse(dialog.isShowing());
        verify(client, never()).json(eq("reveal"), any());
        foreground = true;
        controller.windowFocusChanged(true);
        idle();
        controller.windowFocusChanged(false);
        controller.windowFocusChanged(true);
        idle();
        verify(client, times(1)).json(eq("reveal"), any());
    }

    @Test public void manualCopyDoesNotReplayAfterPlayerPauseDuringDialogHandoff() throws Exception {
        offerSingleImage();
        AlertDialog dialog = focusedRecent();
        selectFirst(dialog);
        controller.pause().resume();
        foreground = true;
        controller.windowFocusChanged(true);
        idle();
        verify(client, never()).json(eq("copy-image"), any());
    }

    @Test public void leavingDuringDismissalCannotReplayTheActionOnForegroundReturn() throws Exception {
        finish(upload(), true);
        AlertDialog dialog = recent();
        recentButton(dialog, 0, "定位").performClick();
        foreground = false;
        idle();
        assertFalse(dialog.isShowing());
        foreground = true;
        transfer.onRemoteForeground();
        idle();
        verify(client, never()).json(eq("reveal"), any());
        when(client.register()).thenReturn(new JSONObject().put("allowed", true).put("enabled", true)
                .put("uploadAllowed", false));
        recentButton(recent(), 0, "复制路径").performClick();
        idle();
        verify(client, never()).json(eq("copy-path"), any());
    }

    @Test public void staleButtonsAndChangesDuringAuthorizationCannotTriggerLocation() throws Exception {
        String id = upload();
        finish(id, true);
        AlertDialog stale = recent();
        View old = recentButton(stale, 0, "定位");
        assertNotNull(old);
        stale.dismiss();
        idle();
        AlertDialog live = recent();
        old.performClick();
        idle();
        assertTrue(live.isShowing());
        when(client.register()).thenAnswer(call -> {
            assertFalse(live.isShowing());
            foreground = false;
            return new JSONObject().put("allowed", true).put("enabled", true);
        });
        recentButton(live, 0, "定位").performClick();
        idle();
        foreground = true;
        transfer.onRemoteForeground();
        doAnswer(call -> {
            saveUploadState(id, "completed", "other-remote");
            return new JSONObject().put("allowed", true).put("enabled", true);
        }).when(client).register();
        recentButton(recent(), 0, "复制路径").performClick();
        idle();
        AlertDialog changed = recent();
        assertLocationActions(changed, 0, false);
        changed.dismiss();
        idle();
        saveUploadState(id, "completed", "pc-" + id);
        doAnswer(call -> {
            activity.getIntent().putExtra("HubLeaseId", "another");
            return new JSONObject().put("allowed", true).put("enabled", true);
        }).when(client).register();
        recentButton(recent(), 0, "定位").performClick();
        idle();
        verify(client, never()).json(eq("reveal"), any());
        verify(client, never()).json(eq("copy-path"), any());
        verify(client).json(eq("paste"), any());
    }

    @Test public void resumeSelectedDownloadFromRecentKeepsQueueAndStream() throws Exception {
        selection(new JSONArray().put(entry("desk", "one.txt", "one.txt")));
        run(HubQuickBarModel.QUICK_SAVE);
        result(new Intent().setData(TREE).addFlags(READ | WRITE));
        String id = shadowOf(activity.getApplication()).getNextStartedService().getStringExtra("id");
        tasks.save(tasks.read(id).put("attempted", true).put("message", "已暂停"));
        AlertDialog dialog = recent();
        assertTrue(firstRow(dialog).contains("继续传输"));
        selectFirst(dialog);
        Intent resume = shadowOf(activity.getApplication()).getNextStartedService();
        assertNotNull(resume);
        assertEquals(id, resume.getStringExtra("id"));
        assertFalse(resume.getBooleanExtra("discard", true));
        assertEquals(1, tasks.list().size());
        assertEquals(1, launched.size());
        assertEquals("A".repeat(64), tasks.read(id).getString("selectionVersion"));
        verify(client, times(1)).json(eq("selection"), any());
        assertNull(shadowOf(activity).getNextStartedActivity());
    }

    @Test public void mixedDownloadResultsAreCountedOnceWithoutFilenames() throws Exception {
        selection(new JSONArray().put(entry("desk", "one.txt", "one.txt"))
                .put(entry("desk", "two.txt", "two.txt")));
        run(HubQuickBarModel.QUICK_SAVE);
        result(new Intent().setData(TREE).addFlags(READ | WRITE));
        String saved = tasks.list().get(0).getString("id");
        String changed = tasks.list().get(1).getString("id");
        int before = ShadowToast.shownToastCount();
        transfer.downloadFinished(saved, true, false);
        transfer.downloadFinished(changed, false, true);
        transfer.downloadFinished(changed, false, false);
        idle();
        transfer.showTransferSummary();
        transfer.onRemoteForeground();
        assertEquals(before + 1, ShadowToast.shownToastCount());
        String text = ShadowToast.getTextOfLatestToast();
        assertTrue(text.contains("已保存到本机 1 个文件"));
        assertTrue(text.contains("1 个文件已变化"));
        assertTrue(text.contains("重新选择"));
        assertFalse(text.contains("未保存"));
        assertFalse(text.contains(".txt"));
    }

    @Test public void resumingAfterDirectoryRegrantReportsSuccessWithoutStalePause() throws Exception {
        String id = revokeDownloadDirectory();
        transfer.downloadFinished(id, false, false);
        idle();
        selectFirst(recent());
        result(new Intent().setData(TREE).addFlags(READ | WRITE));
        assertEquals(id, shadowOf(activity.getApplication()).getNextStartedService().getStringExtra("id"));
        transfer.downloadFinished(id, true, false);
        idle();
        transfer.showTransferSummary();
        assertEquals("已保存到本机 1 个文件。", ShadowToast.getTextOfLatestToast());
    }

    private String revokeDownloadDirectory() throws Exception {
        selection(new JSONArray().put(entry("desk", "one.txt", "one.txt")));
        run(HubQuickBarModel.QUICK_SAVE);
        result(new Intent().setData(TREE).addFlags(READ | WRITE));
        String id = shadowOf(activity.getApplication()).getNextStartedService().getStringExtra("id");
        tasks.save(tasks.read(id).put("attempted", true).put("offset", 2).put("remoteId", "snapshot1"));
        activity.getContentResolver().releasePersistableUriPermission(TREE, READ | WRITE);
        return id;
    }

    @Test public void resumeRestoresOnlyOriginalDirectoryWithoutReplacingDefaultOrTask() throws Exception {
        String id = revokeDownloadDirectory();
        Uri other = Uri.parse("content://quick.documents/tree/new-default");
        HubFileDocuments.rememberDestination(activity, other, new Intent().addFlags(READ | WRITE));
        selectFirst(recent());
        assertNull(shadowOf(activity.getApplication()).getNextStartedService());
        assertEquals(2, launched.size());
        assertEquals(Intent.ACTION_OPEN_DOCUMENT_TREE, launched.get(1).getAction());
        assertEquals(TREE, launched.get(1).getParcelableExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI));
        result(new Intent().setData(TREE).addFlags(READ | WRITE));
        assertEquals(id, shadowOf(activity.getApplication()).getNextStartedService().getStringExtra("id"));
        assertNull(shadowOf(activity.getApplication()).getNextStartedService());
        assertTrue(HubFileDocuments.canSaveTo(activity, TREE));
        assertEquals(other, HubFileDocuments.savedDestination(activity));
        JSONObject original = tasks.read(id);
        assertEquals(2, original.getLong("offset"));
        assertEquals("snapshot1", original.getString("remoteId"));
        assertEquals("A".repeat(64), original.getString("selectionVersion"));
        assertEquals(1, tasks.list().size());
        verify(client, times(1)).json(eq("selection"), any());
        assertNull(shadowOf(activity).getNextStartedActivity());
    }

    @Test public void cancelledMismatchedAndReadOnlyReauthorizationLeaveDownloadPaused() throws Exception {
        String id = revokeDownloadDirectory();
        selectFirst(recent());
        int cancelled = code;
        transfer.result(code, Activity.RESULT_CANCELED, null);
        idle();
        selectFirst(recent());
        transfer.result(cancelled, Activity.RESULT_OK, new Intent().setData(TREE).addFlags(READ | WRITE));
        idle();
        result(new Intent().setData(Uri.parse("content://quick.documents/tree/other")).addFlags(READ | WRITE));
        selectFirst(recent());
        result(new Intent().setData(TREE).addFlags(READ));
        assertNull(shadowOf(activity.getApplication()).getNextStartedService());
        assertTrue(activity.getContentResolver().getPersistedUriPermissions().isEmpty());
        assertEquals("paused", tasks.read(id).getString("state"));
        assertEquals(2, tasks.read(id).getLong("offset"));
        assertEquals(4, launched.size());
    }

    @Test public void reauthorizationRejectsCancelledTaskAndChangedSession() throws Exception {
        String id = revokeDownloadDirectory();
        selectFirst(recent());
        tasks.save(tasks.read(id).put("state", "cancelled"));
        result(new Intent().setData(TREE).addFlags(READ | WRITE));
        tasks.save(tasks.read(id).put("state", "paused"));
        selectFirst(recent());
        active = false;
        result(new Intent().setData(TREE).addFlags(READ | WRITE));
        assertNull(shadowOf(activity.getApplication()).getNextStartedService());
        assertFalse(HubFileDocuments.canSaveTo(activity, TREE));
    }

    @Test public void savedDownloadOnlyNeedsHostAcknowledgementAfterGrantLoss() throws Exception {
        String id = revokeDownloadDirectory();
        tasks.save(tasks.read(id).put("saved", true));
        selectFirst(recent());
        assertEquals(1, launched.size());
        assertEquals(id, shadowOf(activity.getApplication()).getNextStartedService().getStringExtra("id"));
    }

    @Test public void manualStartOfUnattemptedUploadDiscardsItsOriginalPasteGrant() throws Exception {
        String id = upload();
        assertFalse(tasks.read(id).optBoolean("attempted"));
        shadowOf(activity.getApplication()).getNextStartedService();
        selectFirst(recent());
        assertEquals(id, shadowOf(activity.getApplication()).getNextStartedService().getStringExtra("id"));
        assertEquals("lease", createRemote(id, "pc-manual").getString("leaseId"));
        finish(id, true);
        transfer.onRemoteForeground();
        assertTrue(ShadowToast.getTextOfLatestToast().contains("电脑接收目录"));
        assertLocationActions(recent(), 0, true);
        verify(client, never()).json(eq("paste"), any());
        verify(client, never()).json(eq("copy-image"), any());
    }

    @Test public void unfocusedInboxUploadAndPauseReportOnceAfterReturnWithoutNamesOrReplay() throws Exception {
        doThrow(new IOException("no target")).when(client).json(eq("focus"), any());
        String saved = upload();
        String paused = upload();
        String other = tasks.enqueueUpload("pc", ONE.toString(), "other.jpg", 3);
        foreground = false;
        int before = ShadowToast.shownToastCount();
        finish(saved, true);
        finish(paused, false);
        finish(paused, false);
        finish(other, false);
        transfer.onRemoteForeground();
        assertEquals(before, ShadowToast.shownToastCount());
        foreground = true;
        transfer.onRemoteForeground();
        transfer.onRemoteForeground();
        assertEquals(before + 1, ShadowToast.shownToastCount());
        String text = ShadowToast.getTextOfLatestToast();
        assertTrue(text, text.contains("1 个文件已上传到电脑接收目录"));
        assertTrue(text, text.contains("1 个文件上传未完成") && text.contains("最近传输"));
        assertFalse(text.contains(".jpg"));
        verify(client, never()).json(eq("paste"), any());
        verify(client, never()).json(eq("copy-image"), any());
        assertNull(shadowOf(activity).getNextStartedActivity());
    }

    @Test public void supersededStreamCannotSurfaceAnUploadFailure() throws Exception {
        String id = upload();
        int before = ShadowToast.shownToastCount();
        activity.getIntent().putExtra("HubLeaseId", "replacement");
        finish(id, false);
        activity.getIntent().putExtra("HubLeaseId", "lease");
        transfer.onRemoteForeground();
        assertEquals(before, ShadowToast.shownToastCount());
    }

    @Test public void resumeInterruptedUploadNeverRestoresPasteGrant() throws Exception {
        String id = upload();
        shadowOf(activity.getApplication()).getNextStartedService();
        finish(id, false);
        transfer.onRemoteForeground();
        assertTrue(ShadowToast.getTextOfLatestToast().contains("上传未完成"));
        tasks.save(tasks.read(id).put("state", "running"));
        AlertDialog dialog = recent();
        assertTrue(firstRow(dialog).contains("继续传输"));
        selectFirst(dialog);
        assertEquals(id, shadowOf(activity.getApplication()).getNextStartedService().getStringExtra("id"));
        finish(id, true);
        transfer.onRemoteForeground();
        assertTrue(ShadowToast.getTextOfLatestToast().contains("电脑接收目录"));
        verify(client, never()).json(eq("paste"), any());
        verify(client, never()).json(eq("copy-image"), any());
        assertFalse(firstRow(recent()).contains("继续传输"));
        assertLocationActions(ShadowAlertDialog.getLatestAlertDialog(), 0, true);
    }

    @Test public void recentResumeRejectsChangedTaskBindingOrBusyService() throws Exception {
        String id = upload();
        shadowOf(activity.getApplication()).getNextStartedService();
        finish(id, false);
        AlertDialog dialog = recent();
        tasks.save(tasks.read(id).put("state", "cancelled"));
        selectFirst(dialog);
        assertNull(shadowOf(activity.getApplication()).getNextStartedService());
        tasks.save(tasks.read(id).put("state", "paused"));
        dialog = recent();
        try (MockedStatic<HubFileService> files = mockStatic(HubFileService.class, CALLS_REAL_METHODS)) {
            files.when(HubFileService::busy).thenReturn(true);
            selectFirst(dialog);
            assertNull(shadowOf(activity.getApplication()).getNextStartedService());
            AlertDialog busy = recent();
            assertFalse(firstRow(busy).contains("继续传输"));
            busy.dismiss();
            idle();
        }
        dialog = recent();
        new HubStore(activity).put("deviceId", "another");
        selectFirst(dialog);
        assertNull(shadowOf(activity.getApplication()).getNextStartedService());
    }

    @Test public void copyRequiresAnExplicitBooleanInAnHttpConflict() throws Exception {
        HubFileRetryPolicy.HttpFailure offered = copyOffered();
        assertTrue(offered.canCopyImage);
        assertFalse(offered.getMessage().contains("private-data"));
        for (String body : List.of("", "not json", "{}", "{\"canCopyImage\":false}",
                "{\"canCopyImage\":\"true\"}", "{\"canCopyImage\":1}", "{\"message\":\"canCopyImage:true\"}"))
            assertFalse(assertThrows(HubFileRetryPolicy.HttpFailure.class,
                    () -> HubFileClient.pasteResult(409, body)).canCopyImage);
        for (int status : new int[] {400, 403, 500})
            assertFalse(assertThrows(HubFileRetryPolicy.HttpFailure.class,
                    () -> HubFileClient.pasteResult(status, "{\"canCopyImage\":true}")).canCopyImage);
        assertThrows(IOException.class, () -> HubFileClient.pasteResult(200, "{\"canCopyImage\":true}"));
        assertTrue(HubFileClient.pasteResult(200, "{\"success\":true}").getBoolean("success"));
        assertFalse(new HubFileRetryPolicy.HttpFailure(200, "rejected", "{\"canCopyImage\":true}").canCopyImage);
        assertFalse(new HubFileRetryPolicy.HttpFailure(409, "canCopyImage:true").canCopyImage);
    }

    private static HubFileRetryPolicy.HttpFailure unavailable(int status) {
        return assertThrows(HubFileRetryPolicy.HttpFailure.class, () -> HubFileClient.pasteResult(status,
                "{\"pasteUnavailable\":true,\"canCopyImage\":true,\"reselect\":true,\"message\":\"private-data\"}"));
    }

    private void spentReceipt(boolean copy, int status, String message, String expected) throws Exception {
        String body = new JSONObject().put("success", false).put("pasteUnavailable", true)
                .put("message", message).toString();
        HubFileRetryPolicy.HttpFailure failure = assertThrows(HubFileRetryPolicy.HttpFailure.class,
                () -> HubFileClient.pasteResult(status, body));
        assertTrue(failure.pasteUnavailable);
        assertFalse(failure.canCopyImage || failure.reselect);
        if (copy) {
            doThrow(failure).when(client).json(eq("copy-image"), any());
            assertTrue(offerSingleImage().performClick());
            idle();
        } else {
            doThrow(failure).when(client).json(eq("paste"), any());
            finish(upload(), true);
        }
        String toast = ShadowToast.getTextOfLatestToast();
        int before = ShadowToast.shownToastCount();
        transfer.onRemoteForeground();
        assertEquals(before, ShadowToast.shownToastCount());
        assertNull(copyAction());
        AlertDialog dialog = recent();
        String row = firstRow(dialog);
        assertTrue(toast + " / " + row, toast.contains(expected) && row.contains(expected));
        assertFalse(toast.contains("private-data") || row.contains("private-data"));
        assertFalse(row.contains("手动粘贴") || row.contains("复制图片到电脑"));
        assertTrue(row, row.contains("添加附件"));
        assertLocationActions(dialog, 0, true);
        selectFirst(dialog);
        assertEquals("completed", tasks.list().get(0).getString("state"));
        verify(client).json(eq("paste"), any());
        verify(client, times(copy ? 1 : 0)).json(eq("copy-image"), any());
    }

    @Test public void publishFailureWarnsOfClipboardChangeWithoutImplyingDispatch() throws Exception {
        spentReceipt(false, 409, "无法确认剪贴板写入结果，内容可能已复制。未请求粘贴，请先核对电脑剪贴板，再从接收目录手动添加附件。", "可能已复制到剪贴板，未请求粘贴");
    }

    @Test public void copyFailureWarnsBeforeUsingTheClipboard() throws Exception {
        spentReceipt(true, 409, "未能确认复制结果，图片可能已复制到电脑剪贴板。请核对剪贴板内容和目标窗口后再手动粘贴。", "图片可能已复制");
    }

    @Test public void replacementStopsPasteWithoutSuggestingClipboardReuse() throws Exception {
        spentReceipt(false, 409, "无法确认电脑剪贴板仍是本次内容，已停止粘贴。请从接收目录手动添加文件。", "剪贴板内容无法确认，已停止粘贴");
    }

    @Test public void editorTimeoutChecksForAnExistingAttachment() throws Exception {
        spentReceipt(false, 409, "编辑框没有响应，请先检查附件是否出现，再手动选择文件。", "编辑框未响应，请先核对输入框里的附件");
    }

    @Test public void rejectedBitmapIsNotAnAttachmentConfirmation() throws Exception {
        spentReceipt(false, 409, "图片已复制，编辑框未确认支持位图。请核对图片后手动粘贴或从接收目录添加附件。", "图片已复制，未请求粘贴");
    }

    @Test public void spentPasteTimeoutStillReportsTimeout() throws Exception {
        spentReceipt(false, 504, "电脑桌面响应超时，请解锁后重试。", "粘贴响应超时，请先核对输入框里的附件");
    }

    @Test public void spentCopyTimeoutStillReportsTimeout() throws Exception {
        spentReceipt(true, 504, "电脑桌面响应超时，请解锁后重试。", "复制图片响应超时，请先核对电脑剪贴板");
    }

    @Test public void nearMatchDoesNotClaimNoPasteOrEchoTheBody() throws Exception {
        spentReceipt(false, 409, "无法确认剪贴板写入结果，内容可能已复制。未请求粘贴，请先核对电脑剪贴板，再从接收目录手动添加附件。private-data", "核对输入框里的附件");
    }

    @Test public void mismatchedCopyReceiptKeepsUnknownPasteGuidance() throws Exception {
        spentReceipt(false, 409, "未能确认复制结果，图片可能已复制到电脑剪贴板。请核对剪贴板内容和目标窗口后再手动粘贴。", "核对输入框里的附件");
    }

    @Test public void consumedGrantOverridesCopyOffersAndTimeoutCannotGrantActions() {
        for (int status : new int[] {409, 504}) {
            HubFileRetryPolicy.HttpFailure failure = unavailable(status);
            assertTrue(failure.pasteUnavailable);
            assertFalse(failure.canCopyImage || failure.reselect);
        }
        assertFalse(unavailable(500).pasteUnavailable);
        assertFalse(new HubFileRetryPolicy.HttpFailure(409, "", "{\"pasteUnavailable\":\"true\"}").pasteUnavailable);
        HubFileRetryPolicy.HttpFailure timeout = new HubFileRetryPolicy.HttpFailure(504, "", "{\"canCopyImage\":true,\"reselect\":true}");
        assertFalse(timeout.canCopyImage || timeout.reselect || timeout.pasteUnavailable);
    }

    @Test public void unverifiableFocusExplainsHowToAttachFromInboxWithoutWriting() throws Exception {
        doThrow(new HubFileRetryPolicy.HttpFailure(409, "private-data")).when(client).json(eq("focus"), any());
        finish(upload(), true);
        transfer.onRemoteForeground();
        String notice = ShadowToast.getTextOfLatestToast();
        assertTrue(notice, notice.contains("未粘贴") && notice.contains("最近传输")
                && notice.contains("定位") && notice.contains("添加附件"));
        assertFalse(notice.contains("private-data"));
        AlertDialog dialog = recent();
        assertFalse(firstRow(dialog).contains("手动粘贴"));
        assertLocationActions(dialog, 0, true);
        verify(client, never()).json(eq("paste"), any());
        verify(client, never()).json(eq("copy-image"), any());
    }

    @Test public void unsupportedPasteKeepsLocationAndExplainsManualAttachmentWithoutRetry() throws Exception {
        doThrow(unavailable(409)).when(client).json(eq("paste"), any());
        finish(upload(), true);
        String notice = ShadowToast.getTextOfLatestToast();
        assertTrue(notice, notice.contains("最近传输") && notice.contains("定位") && notice.contains("添加附件"));
        assertFalse(notice.contains("private-data"));
        AlertDialog dialog = recent();
        String row = firstRow(dialog);
        assertTrue(row, row.contains("添加附件"));
        assertFalse(row.contains("手动粘贴") || row.contains("复制图片到电脑"));
        assertLocationActions(dialog, 0, true);
        selectFirst(dialog);
        verify(client).json(eq("paste"), any());
        verify(client, never()).json(eq("copy-image"), any());
    }

    @Test public void unconfirmedPasteWithSpentGrantKeepsFileActionsOnly() throws Exception {
        doThrow(unavailable(504)).when(client).json(eq("paste"), any());
        finish(upload(), true);
        assertNull(copyAction());
        AlertDialog dialog = recent();
        assertTrue(firstRow(dialog).contains("核对输入框里的附件"));
        assertFalse(firstRow(dialog).contains("private-data"));
        assertFalse(firstRow(dialog).contains("手动粘贴"));
        assertFalse(firstRow(dialog).contains("复制图片到电脑"));
        assertNotNull(recentButton(dialog, 0, "定位"));
        assertNotNull(recentButton(dialog, 0, "复制路径"));
        selectFirst(dialog);
        verify(client).json(eq("paste"), any());
        verify(client, never()).json(eq("copy-image"), any());
    }

    private void uploadPairAfterFailure(IOException failure) throws Exception {
        doThrow(failure).doReturn(new JSONObject().put("success", true)).when(client).json(eq("paste"), any());
        run(HubQuickBarModel.IMAGE);
        ClipData clip = ClipData.newRawUri("one", ONE);
        clip.addItem(new ClipData.Item(TWO));
        Intent data = new Intent();
        data.setClipData(clip);
        result(data);
        for (int i = 0; i < 2; i++) {
            String id = tasks.nextQueued("pc").getString("id");
            createRemote(id, "pc-batch-" + i);
            finish(id, true);
            assertEquals("completed", tasks.read(id).getString("state"));
        }
        transfer.onRemoteForeground();
        verify(client).json(eq("paste"), any());
        verify(client, never()).json(eq("copy-image"), any());
        assertTrue(ShadowToast.getTextOfLatestToast().contains("手动粘贴"));
    }

    @Test public void hostFocusConflictStopsOnlyTheCurrentBatchUntilExplicitTap() throws Exception {
        uploadPairAfterFailure(new HubFileRetryPolicy.HttpFailure(409, "private"));
        AlertDialog dialog = recent();
        assertTrue(firstRow(dialog).contains("手动粘贴"));
        assertTrue(recentText(dialog, 1).contains("原输入框"));
        selectFirst(dialog);
        String next = upload();
        createRemote(next, "pc-next-selection");
        finish(next, true);
        ArgumentCaptor<JSONObject> sent = ArgumentCaptor.forClass(JSONObject.class);
        verify(client, times(3)).json(eq("paste"), sent.capture());
        assertEquals("pc-batch-0", sent.getAllValues().get(0).getString("taskId"));
        assertEquals("pc-batch-1", sent.getAllValues().get(1).getString("taskId"));
        assertEquals("pc-next-selection", sent.getAllValues().get(2).getString("taskId"));
    }

    @Test public void lostReplyCannotAutoPasteTheNextPhotoEvenWithUninterruptedLocalFocus() throws Exception {
        uploadPairAfterFailure(new java.net.SocketTimeoutException("private"));
        AlertDialog dialog = recent();
        assertTrue(firstRow(dialog).contains("手动粘贴"));
        assertFalse(firstRow(dialog).contains("超时"));
        assertTrue(recentText(dialog, 1).contains("超时"));
    }

    @Test public void aConsumedGrantCannotTriggerTheFollowingPhotoOrRemoveItsManualAction() throws Exception {
        uploadPairAfterFailure(unavailable(504));
        AlertDialog dialog = recent();
        assertTrue(firstRow(dialog).contains("手动粘贴"));
        assertFalse(recentText(dialog, 1).contains("手动粘贴"));
        assertLocationActions(dialog, 1, true);
    }

    private void requestSecondCopyOffer() throws Exception {
        verify(client).json(eq("paste"), any());
        AlertDialog dialog = recent();
        String second = recentText(dialog, 1);
        assertTrue(second, second.contains("手动粘贴") && !second.contains("复制图片到电脑"));
        assertTrue(recentButton(dialog, 1, "手动粘贴").performClick());
        idle();
        verify(client, times(2)).json(eq("paste"), any());
        verify(client, never()).json(eq("copy-image"), any());
    }

    @Test public void failedConfirmedCopyRemovesOnlyItsOwnRetry() throws Exception {
        doThrow(copyOffered()).when(client).json(eq("paste"), any());
        doThrow(unavailable(409)).when(client).json(eq("copy-image"), any());
        run(HubQuickBarModel.IMAGE);
        ClipData clip = ClipData.newRawUri("one", ONE);
        clip.addItem(new ClipData.Item(TWO));
        Intent data = new Intent();
        data.setClipData(clip);
        result(data);
        for (JSONObject task : tasks.list()) finish(task.getString("id"), true);
        requestSecondCopyOffer();
        selectFirst(recent());
        AlertDialog dialog = recent();
        assertTrue(firstRow(dialog).contains("核对电脑剪贴板"));
        assertFalse(firstRow(dialog).contains("复制图片到电脑"));
        assertTrue(recentText(dialog, 1).contains("复制图片到电脑"));
        assertNotNull(recentButton(dialog, 0, "定位"));
        selectFirst(dialog);
        verify(client).json(eq("copy-image"), any());
    }

    @Test public void inlineCopyKeepsStreamFocusAndConsumesOnlyOneTap() throws Exception {
        View stream = new View(activity);
        stream.setFocusableInTouchMode(true);
        activity.setContentView(stream);
        assertTrue(stream.requestFocus());
        View action = offerSingleImage();
        assertSame(stream, activity.findViewById(android.R.id.content).findFocus());
        assertFalse(action.isFocusable());
        assertNull(ShadowAlertDialog.getLatestAlertDialog());
        String hint = ShadowToast.getTextOfLatestToast();
        assertTrue(hint, hint.contains("复制图片到电脑") && hint.contains("Ctrl+V"));
        verify(client, never()).json(eq("copy-image"), any());
        assertTrue(action.performClick());
        action.performClick();
        idle();
        assertNull(copyAction());
        assertSame(stream, activity.findViewById(android.R.id.content).findFocus());
        assertTrue(ShadowToast.getTextOfLatestToast().contains("点回输入框手动粘贴"));
        ArgumentCaptor<JSONObject> paste = ArgumentCaptor.forClass(JSONObject.class);
        ArgumentCaptor<JSONObject> copy = ArgumentCaptor.forClass(JSONObject.class);
        verify(client).json(eq("paste"), paste.capture());
        verify(client).json(eq("copy-image"), copy.capture());
        verify(client).json(eq("focus"), any());
        verify(client, times(2)).register();
        assertIdentity(copy.getValue());
        assertEquals(paste.getValue().toString(), copy.getValue().toString());
        assertFalse(firstRow(recent()).contains("复制图片到电脑"));
    }

    @Test public void inlineTimeoutKeepsRecentUntilOriginalGrantExpires() throws Exception {
        View stale = offerSingleImage();
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(8));
        assertNull(copyAction());
        stale.performClick();
        idle();
        verify(client, never()).json(eq("copy-image"), any());
        AlertDialog dialog = recent();
        assertTrue(firstRow(dialog).contains("复制图片到电脑"));
        selectFirst(dialog);
        verify(client).json(eq("copy-image"), any());
    }

    @Test public void inlineCopyExpiresWithTheOriginalGrantEvenBeforeItsTimerRuns() throws Exception {
        doThrow(copyOffered()).when(client).json(eq("paste"), any());
        String id = upload();
        ShadowSystemClock.advanceBy(Duration.ofSeconds(89));
        finish(id, true);
        View action = copyAction();
        assertNotNull(action);
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1));
        action.performClick();
        idle();
        assertNull(copyAction());
        assertFalse(firstRow(recent()).contains("复制图片到电脑"));
        verify(client, never()).json(eq("copy-image"), any());
    }

    @Test public void focusLossNewPickerAndCloseRetireOldButtons() throws Exception {
        View unfocused = offerSingleImage();
        controller.windowFocusChanged(false);
        controller.windowFocusChanged(true);
        assertNull(copyAction());
        unfocused.performClick();
        View previous = offerSingleImage();
        String next = upload();
        assertNull(copyAction());
        finish(next, true);
        View current = copyAction();
        assertNotNull(current);
        previous.performClick();
        assertSame(current, copyAction());
        transfer.close();
        assertNull(copyAction());
        current.performClick();
        idle();
        verify(client, never()).json(eq("copy-image"), any());
    }

    @Test public void copyOfferDuringFocusLossIsReportedWithoutTouchingClipboard() throws Exception {
        doAnswer(call -> {
            foreground = false;
            throw copyOffered();
        }).when(client).json(eq("paste"), any());
        finish(upload(), true);
        assertNull(copyAction());
        foreground = true;
        transfer.onRemoteForeground();
        assertTrue(ShadowToast.getTextOfLatestToast().contains("复制图片到电脑"));
        assertNull(copyAction());
        verify(client, never()).json(eq("copy-image"), any());
        verify(client).json(eq("paste"), any());
    }

    @Test public void interruptedAutomaticPasteKeepsReceiptAfterExpiryWithoutReplay() throws Exception {
        doAnswer(call -> {
            foreground = false;
            transfer.onRemoteFocusLost();
            return new JSONObject().put("success", true).put("message", "synthetic-reply");
        }).when(client).json(eq("paste"), any());
        String id = upload();
        int before = ShadowToast.shownToastCount();
        finish(id, true);
        assertEquals(before, ShadowToast.shownToastCount());
        ShadowSystemClock.advanceBy(Duration.ofSeconds(91));
        foreground = true;
        transfer.onRemoteForeground();
        transfer.onRemoteForeground();
        finish(id, true);
        verify(client).json(eq("paste"), any());
        verify(client, never()).json(eq("copy-image"), any());
        assertEquals(before + 1, ShadowToast.shownToastCount());
        String hint = ShadowToast.getTextOfLatestToast();
        assertTrue(hint, hint.contains("已请求粘贴") && hint.contains("核对") && hint.contains("附件"));
        assertFalse(hint.contains("synthetic-reply") || hint.contains("已粘贴") || hint.contains("未粘贴"));
        String row = firstRow(recent());
        assertTrue(row, row.contains("已请求粘贴") && row.contains("避免重复"));
        assertFalse(row.contains("手动粘贴") || row.contains("复制图片到电脑") || row.contains("synthetic-reply"));
    }

    @Test public void successfulAutomaticRequestAndDeferredPhotoHaveDistinctReceipts() throws Exception {
        doAnswer(call -> {
            foreground = false;
            transfer.onRemoteFocusLost();
            return new JSONObject().put("success", true);
        }).when(client).json(eq("paste"), any());
        run(HubQuickBarModel.IMAGE);
        ClipData clip = ClipData.newRawUri("one", ONE);
        clip.addItem(new ClipData.Item(TWO));
        Intent data = new Intent();
        data.setClipData(clip);
        result(data);
        int before = ShadowToast.shownToastCount();
        for (JSONObject task : tasks.list()) finish(task.getString("id"), true);
        assertEquals(before, ShadowToast.shownToastCount());
        foreground = true;
        transfer.onRemoteForeground();
        transfer.onRemoteForeground();
        verify(client).json(eq("paste"), any());
        verify(client, never()).json(eq("copy-image"), any());
        assertEquals(before + 1, ShadowToast.shownToastCount());
        String hint = ShadowToast.getTextOfLatestToast();
        assertTrue(hint, hint.contains("2 个文件") && hint.contains("核对") && hint.contains("最近传输"));
        AlertDialog dialog = recent();
        String first = firstRow(dialog);
        String second = recentText(dialog, 1);
        assertTrue(first, first.contains("已请求粘贴") && !first.contains("手动粘贴"));
        assertTrue(second, second.contains("手动粘贴") && !second.contains("已请求粘贴"));
    }

    @Test public void briefFocusLossDuringAutomaticPasteKeepsOneReceipt() throws Exception {
        doAnswer(call -> {
            transfer.onRemoteFocusLost();
            return new JSONObject().put("success", true);
        }).when(client).json(eq("paste"), any());
        String id = upload();
        int before = ShadowToast.shownToastCount();
        finish(id, true);
        transfer.onRemoteForeground();
        assertEquals(before + 1, ShadowToast.shownToastCount());
        assertTrue(firstRow(recent()).contains("已请求粘贴"));
        verify(client).json(eq("paste"), any());
        verify(client, never()).json(eq("copy-image"), any());
    }

    @Test public void uninterruptedAutomaticPasteStaysQuiet() throws Exception {
        String id = upload();
        int before = ShadowToast.shownToastCount();
        finish(id, true);
        transfer.onRemoteForeground();
        assertEquals(before, ShadowToast.shownToastCount());
        assertNull(recentButton(activity.findViewById(android.R.id.content), "最近传输"));
        verify(client).json(eq("paste"), any());
        verify(client, never()).json(eq("copy-image"), any());
        String receipt = firstRow(recent());
        assertTrue(receipt, receipt.contains("已请求粘贴") && receipt.contains("手动发送"));
        assertFalse(receipt.contains("手动粘贴"));
    }

    private void offerAfterBriefFocusLoss() throws Exception {
        doAnswer(call -> {
            foreground = false;
            transfer.onRemoteFocusLost();
            foreground = true;
            throw copyOffered();
        }).when(client).json(eq("paste"), any());
    }

    @Test public void interruptedAutomaticOfferStaysOnOriginalRecentRow() throws Exception {
        offerAfterBriefFocusLoss();
        String id = upload();
        createRemote(id, "pc-original");
        int before = ShadowToast.shownToastCount();
        finish(id, true);
        transfer.onRemoteForeground();
        transfer.onRemoteForeground();
        verify(client, never()).json(eq("copy-image"), any());
        assertNull("A delayed offer must not restore an inline button after switching away", copyAction());
        assertEquals(before + 1, ShadowToast.shownToastCount());
        assertTrue(ShadowToast.getTextOfLatestToast().contains("最近传输"));
        AlertDialog dialog = recent();
        assertTrue(firstRow(dialog).contains("复制图片到电脑"));
        selectFirst(dialog);
        ArgumentCaptor<JSONObject> copy = ArgumentCaptor.forClass(JSONObject.class);
        verify(client).json(eq("copy-image"), copy.capture());
        assertIdentity(copy.getValue());
        assertEquals("original", copy.getValue().getString("focusId"));
        assertEquals("pc-original", copy.getValue().getString("taskId"));
        verify(client).json(eq("paste"), any());
        verify(client).json(eq("focus"), any());
    }

    @Test public void interruptedManualOfferDoesNotReopenInlineCopy() throws Exception {
        doThrow(new HubFileRetryPolicy.HttpFailure(409, "rejected")).when(client).json(eq("paste"), any());
        finish(upload(), true);
        AlertDialog dialog = recent();
        assertTrue(firstRow(dialog).contains("手动粘贴"));
        offerAfterBriefFocusLoss();
        selectFirst(dialog);
        transfer.onRemoteForeground();
        verify(client, times(2)).json(eq("paste"), any());
        verify(client, never()).json(eq("copy-image"), any());
        assertNull("A manual retry interrupted before the offer must stay in recent transfers", copyAction());
        assertTrue(ShadowToast.getTextOfLatestToast().contains("最近传输"));
        ShadowSystemClock.advanceBy(Duration.ofSeconds(91));
        assertFalse(firstRow(recent()).contains("复制图片到电脑"));
        verify(client).json(eq("focus"), any());
    }

    @Test public void interruptedOfferInBatchKeepsTheTwoActionsSeparate() throws Exception {
        offerAfterBriefFocusLoss();
        run(HubQuickBarModel.IMAGE);
        ClipData clip = ClipData.newRawUri("one", ONE);
        clip.addItem(new ClipData.Item(TWO));
        Intent data = new Intent();
        data.setClipData(clip);
        result(data);
        List<JSONObject> batch = tasks.list();
        assertEquals(2, batch.size());
        for (JSONObject task : batch) finish(task.getString("id"), true);
        assertNull(copyAction());
        AlertDialog dialog = recent();
        String first = firstRow(dialog);
        String second = recentText(dialog, 1);
        assertTrue(first, first.contains("复制图片到电脑") && !first.contains("手动粘贴"));
        assertTrue(second, second.contains("手动粘贴") && !second.contains("复制图片到电脑"));
        verify(client).json(eq("paste"), any());
        verify(client, never()).json(eq("copy-image"), any());
        selectFirst(dialog);
        ArgumentCaptor<JSONObject> copy = ArgumentCaptor.forClass(JSONObject.class);
        verify(client).json(eq("copy-image"), copy.capture());
        assertIdentity(copy.getValue());
        assertEquals("pc-" + batch.get(0).getString("id"), copy.getValue().getString("taskId"));
    }

    @Test public void reconnectRetiresInterruptedCopyOfferAndDoesNotReplay() throws Exception {
        offerAfterBriefFocusLoss();
        String id = upload();
        finish(id, true);
        transfer.close();
        startTransfer("replacement-lease");
        transfer.onRemoteForeground();
        finish(id, true);
        assertNull(copyAction());
        AlertDialog dialog = recent();
        String row = firstRow(dialog);
        assertFalse(row.contains("复制图片到电脑") || row.contains("手动粘贴"));
        selectFirst(dialog);
        verify(client).json(eq("focus"), any());
        verify(client).json(eq("paste"), any());
        verify(client, never()).json(eq("copy-image"), any());
    }

    @Test public void successfulCopyAfterFocusLossDefersOneClipboardCheckWithoutReplay() throws Exception {
        View action = offerSingleImage();
        doAnswer(call -> {
            foreground = false;
            transfer.onRemoteFocusLost();
            return new JSONObject().put("success", true).put("message", "private-data");
        }).when(client).json(eq("copy-image"), any());
        int before = ShadowToast.shownToastCount();
        action.performClick();
        idle();
        assertEquals(before, ShadowToast.shownToastCount());
        ShadowSystemClock.advanceBy(Duration.ofSeconds(91));
        foreground = true;
        transfer.onRemoteForeground();
        transfer.onRemoteForeground();
        assertEquals(before + 1, ShadowToast.shownToastCount());
        String hint = ShadowToast.getTextOfLatestToast();
        assertTrue(hint, hint.contains("核对") && hint.contains("剪贴板") && hint.contains("输入框"));
        assertFalse(hint.contains("private-data") || hint.contains("未粘贴"));
        assertNull(copyAction());
        AlertDialog dialog = recent();
        String row = firstRow(dialog);
        assertTrue(row, row.contains("核对剪贴板"));
        assertFalse(row.contains("复制图片到电脑") || row.contains("手动粘贴") || row.contains("private-data"));
        assertLocationActions(dialog, 0, true);
        selectFirst(dialog);
        verify(client).json(eq("paste"), any());
        verify(client).json(eq("copy-image"), any());
    }

    @Test public void interruptedManualPasteAcknowledgesRequestEvenAfterBriefFocusLoss() throws Exception {
        doThrow(new HubFileRetryPolicy.HttpFailure(409, "rejected")).when(client).json(eq("paste"), any());
        finish(upload(), true);
        doAnswer(call -> {
            transfer.onRemoteFocusLost();
            return new JSONObject().put("success", true).put("message", "private-data");
        }).when(client).json(eq("paste"), any());
        AlertDialog dialog = recent();
        int before = ShadowToast.shownToastCount();
        selectFirst(dialog);
        transfer.onRemoteForeground();
        assertEquals(before + 1, ShadowToast.shownToastCount());
        String hint = ShadowToast.getTextOfLatestToast();
        assertTrue(hint, hint.contains("已请求粘贴") && hint.contains("核对") && hint.contains("附件"));
        assertFalse(hint.contains("private-data") || hint.contains("已粘贴"));
        String row = firstRow(recent());
        assertTrue(row, row.contains("已请求粘贴") && row.contains("避免重复"));
        assertFalse(row.contains("手动粘贴") || row.contains("复制图片到电脑"));
        verify(client, times(2)).json(eq("paste"), any());
        verify(client, never()).json(eq("copy-image"), any());
    }

    @Test public void backgroundResponseAndBackgroundTapCannotCopy() throws Exception {
        doAnswer(call -> {
            foreground = false;
            throw copyOffered();
        }).when(client).json(eq("paste"), any());
        finish(upload(), true);
        assertNull(copyAction());
        foreground = true;
        View action = offerSingleImage();
        foreground = false;
        action.performClick();
        idle();
        assertNull(copyAction());
        verify(client, times(2)).register();
        verify(client, never()).json(eq("copy-image"), any());
    }

    @Test public void revokedUploadAccessStopsInlineCopyAndKeepsTheCompletedTask() throws Exception {
        View action = offerSingleImage();
        when(client.register()).thenReturn(new JSONObject().put("enabled", true).put("allowed", true)
                .put("uploadAllowed", false));
        action.performClick();
        idle();
        assertNull(copyAction());
        assertTrue(ShadowToast.getTextOfLatestToast().contains("未允许"));
        assertEquals("completed", tasks.list().get(0).getString("state"));
        verify(client, never()).json(eq("copy-image"), any());
        verify(client).json(eq("paste"), any());
    }

    private void rejectAfterAuthorizationChange(Runnable change) throws Exception {
        View action = offerSingleImage();
        when(client.register()).thenAnswer(call -> {
            change.run();
            return new JSONObject().put("enabled", true).put("allowed", true);
        });
        action.performClick();
        idle();
        assertNull(copyAction());
        verify(client, times(2)).register();
        verify(client, never()).json(eq("copy-image"), any());
        verify(client).json(eq("paste"), any());
    }

    @Test public void inlineCopyChecksLeaseAfterAuthorization() throws Exception {
        rejectAfterAuthorizationChange(() -> activity.getIntent().putExtra("HubLeaseId", "replacement"));
    }

    @Test public void inlineCopyChecksForegroundAfterAuthorization() throws Exception {
        rejectAfterAuthorizationChange(() -> foreground = false);
    }

    @Test public void delayedAuthorizationCannotExtendInlineTimeout() throws Exception {
        rejectAfterAuthorizationChange(() -> ShadowSystemClock.advanceBy(Duration.ofSeconds(8)));
    }

    @Test public void lateOfferFromAnEarlierPickerCannotReplaceTheCurrentImage() throws Exception {
        doThrow(copyOffered()).when(client).json(eq("paste"), any());
        String earlier = upload();
        run(HubQuickBarModel.IMAGE);
        result(new Intent().setData(TWO));
        String latest = tasks.list().get(0).getString("id");
        finish(latest, true);
        View action = copyAction();
        assertNotNull(action);
        finish(earlier, true);
        assertSame(action, copyAction());
        action.performClick();
        idle();
        ArgumentCaptor<JSONObject> copy = ArgumentCaptor.forClass(JSONObject.class);
        verify(client).json(eq("copy-image"), copy.capture());
        assertEquals("pc-" + latest, copy.getValue().getString("taskId"));
    }

    @Test public void inlineCopyRechecksTheCompletedRemoteTask() throws Exception {
        View action = offerSingleImage();
        saveUploadState(tasks.list().get(0).getString("id"), "completed", "pc-replaced");
        action.performClick();
        idle();
        verify(client, never()).json(eq("copy-image"), any());
        assertFalse(firstRow(recent()).contains("复制图片到电脑"));
    }

    @Test public void multipleImagesCanOnlyBeCopiedByChoosingTheMatchingRow() throws Exception {
        doThrow(copyOffered()).when(client).json(eq("paste"), any());
        run(HubQuickBarModel.IMAGE);
        ClipData clip = ClipData.newRawUri("one", ONE);
        clip.addItem(new ClipData.Item(TWO));
        Intent data = new Intent();
        data.setClipData(clip);
        result(data);
        for (JSONObject task : tasks.list()) {
            finish(task.getString("id"), true);
            assertNull(copyAction());
        }
        verify(client, never()).json(eq("copy-image"), any());
        requestSecondCopyOffer();
        AlertDialog dialog = recent();
        assertEquals(2, dialog.getListView().getCount());
        for (int i = 0; i < 2; i++)
            assertTrue(recentText(dialog, i).contains("复制图片到电脑"));
        selectFirst(dialog);
        ArgumentCaptor<JSONObject> copy = ArgumentCaptor.forClass(JSONObject.class);
        verify(client).json(eq("copy-image"), copy.capture());
        assertEquals(tasks.list().get(0).getString("remoteId"), copy.getValue().getString("taskId"));
    }

    @Test public void imageCopyRequiresExplicitTapAndReusesOnlyTheRejectedRequest() throws Exception {
        doThrow(copyOffered()).when(client).json(eq("paste"), any());
        String id = upload();
        assertEquals("original", createRemote(id, "pc-image").getString("focusId"));
        finish(id, true);
        finish(id, true);
        View stale = copyAction();
        assertNotNull(stale);
        AlertDialog dialog = recent();
        assertNull(copyAction());
        stale.performClick();
        assertTrue(firstRow(dialog).contains("复制图片到电脑"));
        assertFalse(firstRow(dialog).contains("手动粘贴"));
        verify(client, never()).json(eq("copy-image"), any());
        selectFirst(dialog);
        assertTrue(ShadowToast.getTextOfLatestToast().contains("点回输入框手动粘贴"));
        ArgumentCaptor<JSONObject> paste = ArgumentCaptor.forClass(JSONObject.class);
        ArgumentCaptor<JSONObject> copy = ArgumentCaptor.forClass(JSONObject.class);
        verify(client).json(eq("paste"), paste.capture());
        verify(client).json(eq("copy-image"), copy.capture());
        assertIdentity(copy.getValue());
        assertEquals("original", copy.getValue().getString("focusId"));
        assertEquals("pc-image", copy.getValue().getString("taskId"));
        assertEquals(5, copy.getValue().length());
        assertEquals(paste.getValue().toString(), copy.getValue().toString());
        verify(client).json(eq("focus"), any());
        AlertDialog after = recent();
        assertFalse(firstRow(after).contains("复制图片到电脑"));
        assertFalse(firstRow(after).contains("手动粘贴"));
        selectFirst(after);
        verify(client, times(1)).json(eq("copy-image"), any());
        assertEquals("completed", tasks.read(id).getString("state"));
    }

    @Test public void manualPasteCanOfferCopyButCannotTriggerItOrRenewTheGrant() throws Exception {
        doThrow(new HubFileRetryPolicy.HttpFailure(409, "rejected")).doThrow(copyOffered())
                .when(client).json(eq("paste"), any());
        String id = upload();
        finish(id, true);
        assertNull(copyAction());
        AlertDialog paste = recent();
        assertTrue(firstRow(paste).contains("手动粘贴"));
        assertFalse(firstRow(paste).contains("复制图片到电脑"));
        ShadowSystemClock.advanceBy(Duration.ofSeconds(89));
        selectFirst(paste);
        assertNotNull(copyAction());
        AlertDialog copy = recent();
        assertTrue(firstRow(copy).contains("复制图片到电脑"));
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1));
        selectFirst(copy);
        assertFalse(firstRow(recent()).contains("复制图片到电脑"));
        verify(client, times(2)).json(eq("paste"), any());
        verify(client, never()).json(eq("copy-image"), any());
        verify(client).json(eq("focus"), any());
    }

    @Test public void timeInPickerAndQueueCountsAgainstOriginalGrant() throws Exception {
        run(HubQuickBarModel.FILE);
        ShadowSystemClock.advanceBy(Duration.ofSeconds(50));
        result(new Intent().setData(ONE));
        String id = tasks.nextQueued("pc").getString("id");
        assertEquals("original", createRemote(id, "pc-long-queue").getString("focusId"));
        ShadowSystemClock.advanceBy(Duration.ofSeconds(40));
        finish(id, true);
        assertEquals("completed", tasks.read(id).getString("state"));
        AlertDialog dialog = recent();
        assertFalse(firstRow(dialog).contains("手动粘贴"));
        assertLocationActions(dialog, 0, true);
        verify(client, never()).json(eq("paste"), any());
        verify(client).json(eq("focus"), any());
    }

    @Test public void expiredOrClosedQueueEntriesCanOnlyTransferToInbox() throws Exception {
        String expired = upload();
        ShadowSystemClock.advanceBy(Duration.ofSeconds(90));
        assertEquals("lease", createRemote(expired, "pc-expired").getString("leaseId"));
        finish(expired, true);
        AlertDialog dialog = recent();
        assertLocationActions(dialog, 0, true);
        assertFalse(firstRow(dialog).contains("手动粘贴"));
        dialog.dismiss();
        idle();
        String closed = upload();
        transfer.close();
        assertEquals(3, createRemote(closed, "pc-closed").length());
        finish(closed, true);
        verify(client, times(2)).json(eq("focus"), any());
        verify(client, never()).json(eq("paste"), any());
        verify(client, never()).json(eq("copy-image"), any());
    }

    @Test public void copyRechecksRemoteIdAndBindingAfterOpeningRecent() throws Exception {
        doThrow(copyOffered()).when(client).json(eq("paste"), any());
        String id = upload();
        finish(id, true);
        AlertDialog changedTask = recent();
        assertTrue(firstRow(changedTask).contains("复制图片到电脑"));
        saveUploadState(id, "completed", "pc-other");
        selectFirst(changedTask);
        saveUploadState(id, "completed", "pc-" + id);
        AlertDialog changedBinding = recent();
        new HubStore(activity).put("deviceId", "other-pc");
        selectFirst(changedBinding);
        verify(client, never()).json(eq("copy-image"), any());
        verify(client).json(eq("focus"), any());
    }

    @Test public void duplicateRemoteIdInOneBatchIsConsumedOnlyOnce() throws Exception {
        run(HubQuickBarModel.IMAGE);
        ClipData clip = ClipData.newRawUri("one", ONE);
        clip.addItem(new ClipData.Item(TWO));
        Intent data = new Intent();
        data.setClipData(clip);
        result(data);
        for (JSONObject task : tasks.list()) {
            String id = task.getString("id");
            assertEquals("original", createRemote(id, "same-remote").getString("focusId"));
            finish(id, true);
        }
        verify(client).json(eq("paste"), any());
        verify(client).json(eq("focus"), any());
    }

    @Test public void replacedBatchAndOrdinaryUploadsContinueOnlyToInbox() throws Exception {
        doReturn(new JSONObject().put("focusId", "first-focus"), new JSONObject().put("focusId", "second-focus"))
                .when(client).json(eq("focus"), any());
        String first = upload();
        String ordinary = HubFileDocuments.enqueueUpload(activity, tasks, "pc", ONE);
        String second = upload();
        assertEquals("lease", createRemote(first, "pc-first").getString("leaseId"));
        assertEquals(3, createRemote(ordinary, "pc-ordinary").length());
        assertEquals("second-focus", createRemote(second, "pc-second").getString("focusId"));
        finish(second, true);
        finish(ordinary, true);
        finish(first, true);
        ArgumentCaptor<JSONObject> requests = ArgumentCaptor.forClass(JSONObject.class);
        verify(client).json(eq("paste"), requests.capture());
        assertEquals("second-focus", requests.getValue().getString("focusId"));
        assertEquals("pc-second", requests.getValue().getString("taskId"));
        assertEquals("completed", tasks.read(first).getString("state"));
        assertTrue(ShadowToast.getTextOfLatestToast().contains("未粘贴"));
        verify(client, times(2)).json(eq("focus"), any());
    }

    @Test public void cancellingNextPickerNeverRevivesAlreadyCreatedPasteOrCopy() throws Exception {
        String first = upload();
        assertEquals("original", createRemote(first, "pc-first").getString("focusId"));
        run(HubQuickBarModel.IMAGE);
        transfer.result(code, Activity.RESULT_CANCELED, null);
        idle();
        finish(first, true);
        assertEquals("completed", tasks.read(first).getString("state"));
        assertFalse(firstRow(recent()).contains("粘贴"));
        verify(client, never()).json(eq("paste"), any());
        verify(client, never()).json(eq("copy-image"), any());
    }

    @Test public void resumedUploadsCannotAdoptOrdinaryOrReplacedRemoteIds() throws Exception {
        String id = upload();
        finish(id, false);
        saveUploadState(id, "paused", "pc-replaced");
        selectFirst(recent());
        finish(id, true);
        String ordinary = tasks.enqueueUpload("pc", ONE.toString(), "ordinary.jpg", 3);
        selectFirst(recent());
        assertEquals(3, createRemote(ordinary, "pc-ordinary").length());
        finish(ordinary, true);
        String old = tasks.create("pc", "upload", "", "old.jpg", 3, "pc-old-task", "").getString("id");
        selectFirst(recent());
        finish(old, true);
        AlertDialog dialog = recent();
        for (int row = 0; row < 3; row++) assertLocationActions(dialog, row, false);
        verify(client, never()).json(eq("paste"), any());
    }

    @Test public void aNewLeaseCannotTakeOverCompletedOrInterruptedUploads() throws Exception {
        finish(upload(), true);
        String paused = upload();
        finish(paused, false);
        transfer.close();
        startTransfer("other-lease");
        AlertDialog dialog = recent();
        assertLocationActions(dialog, 1, false);
        selectFirst(dialog);
        finish(paused, true);
        assertLocationActions(recent(), 0, false);
        verify(client).json(eq("paste"), any());
    }

    @Test public void pausedBeforeCreationRetainsOnlyTheSessionWhenManuallyStarted() throws Exception {
        String id = upload();
        transfer.uploadFinished(id, "paused");
        idle();
        selectFirst(recent());
        assertEquals("lease", createRemote(id, "pc-resumed").getString("leaseId"));
        finish(id, true);
        AlertDialog dialog = recent();
        assertLocationActions(dialog, 0, true);
        assertFalse(firstRow(dialog).contains("粘贴"));
        verify(client, never()).json(eq("paste"), any());
    }

    @Test public void noFocusCreationFailuresNeverPersistOrShowTheLease() throws Exception {
        transfer.close();
        String lease = "remote-lease-private";
        startTransfer(lease);
        doThrow(new IOException("no target")).when(client).json(eq("focus"), any());
        String id = upload();
        JSONObject task = tasks.read(id);
        HubFileClient files = mock(HubFileClient.class);
        when(files.json(eq("tasks"), any())).thenThrow(new HubFileRetryPolicy.HttpFailure(409, lease))
                .thenThrow(new IOException(lease))
                .thenReturn(new JSONObject().put("task", new JSONObject().put("id", lease)));
        for (int i = 0; i < 3; i++) {
            IOException error = assertThrows(IOException.class, () -> HubFileService.createUpload(files, task));
            if (i == 0) assertEquals(409, ((HubFileRetryPolicy.HttpFailure) error).status);
            assertFalse(error.getMessage().contains(lease));
            assertFalse(task.toString().contains(lease));
        }
        ArgumentCaptor<JSONObject> sent = ArgumentCaptor.forClass(JSONObject.class);
        verify(files, times(3)).json(eq("tasks"), sent.capture());
        for (JSONObject body : sent.getAllValues()) {
            assertEquals(4, body.length());
            assertEquals(lease, body.getString("leaseId"));
            assertFalse(body.has("focusId"));
        }
        tasks.save(task.put("staged", true).put("sha256", "a".repeat(64)));
        ServiceController<HubFileService> service = Robolectric.buildService(HubFileService.class).create();
        try (MockedConstruction<HubFileClient> clients = mockConstruction(HubFileClient.class, (fileClient, context) ->
                when(fileClient.json(eq("tasks"), any())).thenThrow(new HubFileRetryPolicy.HttpFailure(409, lease)))) {
            service.get().runTask(id, false);
            idle();
            transfer.showTransferSummary();
            assertEquals(1, clients.constructed().size());
            verify(clients.constructed().get(0)).json(eq("tasks"), argThat(body -> lease.equals(body.opt("leaseId"))));
            assertFalse(ShadowToast.getTextOfLatestToast().contains(lease));
            JSONObject paused = tasks.read(id);
            assertEquals("paused", paused.getString("state"));
            assertEquals("", paused.getString("remoteId"));
            assertFalse(paused.toString().contains(lease));
            assertFalse(firstRow(recent()).contains(lease));
        } finally {
            service.destroy();
        }
    }

    @Test public void creationConflictCannotExposeFocusOrSilentlyRetryWithoutIt() throws Exception {
        String id = upload();
        JSONObject task = tasks.read(id);
        HubFileClient files = mock(HubFileClient.class);
        doThrow(new HubFileRetryPolicy.HttpFailure(409, "original /private/path"))
                .when(files).json(eq("tasks"), any());
        HubFileRetryPolicy.HttpFailure error = assertThrows(HubFileRetryPolicy.HttpFailure.class,
                () -> HubFileService.createUpload(files, task));
        assertEquals(409, error.status);
        assertFalse(error.getMessage().contains("original"));
        assertFalse(error.getMessage().contains("/private/path"));
        ArgumentCaptor<JSONObject> request = ArgumentCaptor.forClass(JSONObject.class);
        verify(files).json(eq("tasks"), request.capture());
        assertEquals("original", request.getValue().getString("focusId"));
        assertFalse(task.has("focusId"));
        assertFalse(HubFileRetryPolicy.shouldRetry(error, 0, false));
        transfer.uploadFinished(id, "paused");
        idle();
        verify(client).json(eq("focus"), any());
        verify(client, never()).json(eq("paste"), any());
        verify(client, never()).json(eq("copy-image"), any());
    }

    @Test public void rejectedTaskIdsCannotBecomeQueueOrPasteIdentifiers() throws Exception {
        for (String invalid : List.of("original", "bad/path", "short")) {
            String id = upload();
            HubFileClient files = mock(HubFileClient.class);
            when(files.json(eq("tasks"), any())).thenReturn(
                    new JSONObject().put("task", new JSONObject().put("id", invalid)));
            assertThrows(IOException.class, () -> HubFileService.createUpload(files, tasks.read(id)));
            assertEquals("", tasks.read(id).getString("remoteId"));
            transfer.uploadFinished(id, "paused");
        }
        idle();
        verify(client, never()).json(eq("paste"), any());
    }

    @Test public void automaticPasteReportsLocalGuidanceOnceWithoutRepeatingTheAction() throws Exception {
        String privateText = "original /private/path";
        int[] codes = {401, 403, 404, 409, 503, 408, 504};
        String[] hints = {"权限", "剪贴板", "接收目录", "原输入框", "服务", "超时", "超时"};
        for (int i = 0; i < codes.length; i++) {
            ShadowSystemClock.advanceBy(Duration.ofSeconds(1));
            doThrow(new HubFileRetryPolicy.HttpFailure(codes[i], privateText)).when(client).json(eq("paste"), any());
            String id = upload();
            int before = ShadowToast.shownToastCount();
            finish(id, true);
            transfer.onRemoteForeground();
            finish(id, true);
            String message = ShadowToast.getTextOfLatestToast();
            assertTrue(message, message.contains("已上传") && message.contains(hints[i]));
            assertFalse(message.contains(privateText));
            assertEquals(before + 1, ShadowToast.shownToastCount());
            assertEquals("completed", tasks.read(id).getString("state"));
        }
        verify(client, times(codes.length)).json(eq("paste"), any());
        verify(client, never()).json(eq("copy-image"), any());
    }

    @Test public void laterBatchCompletionCannotHideALostPasteReplyOnReturn() throws Exception {
        doAnswer(call -> {
            foreground = false;
            transfer.onRemoteFocusLost();
            throw new java.net.SocketTimeoutException("private");
        }).when(client).json(eq("paste"), any());
        run(HubQuickBarModel.IMAGE);
        ClipData clip = ClipData.newRawUri("one", ONE);
        clip.addItem(new ClipData.Item(TWO));
        Intent data = new Intent();
        data.setClipData(clip);
        result(data);
        int before = ShadowToast.shownToastCount();
        for (JSONObject task : tasks.list()) finish(task.getString("id"), true);
        assertEquals(before, ShadowToast.shownToastCount());
        ShadowSystemClock.advanceBy(Duration.ofSeconds(91));
        foreground = true;
        transfer.onRemoteForeground();
        transfer.onRemoteForeground();
        assertEquals(before + 1, ShadowToast.shownToastCount());
        String message = ShadowToast.getTextOfLatestToast();
        assertTrue(message, message.contains("2 个文件") && message.contains("核对")
                && message.contains("附件") && message.contains("最近传输"));
        assertFalse(message.contains("未粘贴"));
        AlertDialog dialog = recent();
        assertTrue(firstRow(dialog).contains("超时"));
        assertFalse(recentText(dialog, 1).contains("超时"));
        verify(client).json(eq("paste"), any());
        verify(client, never()).json(eq("copy-image"), any());
    }

    @Test public void expirationDuringLastSessionCheckReportsInboxInsteadOfSilence() throws Exception {
        String id = upload();
        createRemote(id, "pc-late-check");
        doAnswer(call -> {
            ShadowSystemClock.advanceBy(Duration.ofSeconds(91));
            return null;
        }).when(client).check();
        int before = ShadowToast.shownToastCount();
        finish(id, true);
        transfer.onRemoteForeground();
        assertEquals(before + 1, ShadowToast.shownToastCount());
        assertTrue(ShadowToast.getTextOfLatestToast().contains("接收目录"));
        assertFalse(firstRow(recent()).contains("手动粘贴"));
        verify(client, never()).json(eq("paste"), any());
        verify(client, never()).json(eq("copy-image"), any());
    }

    @Test public void copyOfferAfterExpirationReportsInboxWithoutPresentingAnAction() throws Exception {
        doAnswer(call -> {
            ShadowSystemClock.advanceBy(Duration.ofSeconds(91));
            throw copyOffered();
        }).when(client).json(eq("paste"), any());
        String id = upload();
        int before = ShadowToast.shownToastCount();
        finish(id, true);
        transfer.onRemoteForeground();
        assertEquals(before + 1, ShadowToast.shownToastCount());
        assertTrue(ShadowToast.getTextOfLatestToast().contains("接收目录"));
        assertNull(copyAction());
        assertFalse(firstRow(recent()).contains("复制图片到电脑"));
        verify(client).json(eq("paste"), any());
        verify(client, never()).json(eq("copy-image"), any());
    }

    @Test public void expiredFocusAfterLostReplyStillWarnsToCheckAttachmentsOnReturn() throws Exception {
        doAnswer(call -> {
            foreground = false;
            throw new java.net.SocketTimeoutException("private");
        }).when(client).json(eq("paste"), any());
        String id = upload();
        int before = ShadowToast.shownToastCount();
        finish(id, true);
        ShadowSystemClock.advanceBy(Duration.ofSeconds(91));
        assertEquals(before, ShadowToast.shownToastCount());
        foreground = true;
        transfer.onRemoteForeground();
        transfer.onRemoteForeground();
        assertEquals(before + 1, ShadowToast.shownToastCount());
        String message = ShadowToast.getTextOfLatestToast();
        assertTrue(message, message.contains("超时") && message.contains("附件"));
        assertFalse(message.contains("未粘贴"));
        String row = firstRow(recent());
        assertTrue(row, row.contains("超时") && row.contains("附件"));
        assertFalse(row.contains("手动粘贴"));
        verify(client).json(eq("paste"), any());
    }

    @Test public void manualPasteAndCopyReportUnknownResultsWithoutEchoOrReplay() throws Exception {
        String privateText = "original /private/path";
        doThrow(new HubFileRetryPolicy.HttpFailure(409, privateText))
                .doThrow(new java.io.InterruptedIOException(privateText))
                .doThrow(new org.json.JSONException(privateText))
                .doThrow(copyOffered()).when(client).json(eq("paste"), any());
        doThrow(new HubFileRetryPolicy.HttpFailure(504, privateText))
                .doThrow(new IOException(privateText)).when(client).json(eq("copy-image"), any());
        String id = upload();
        finish(id, true);
        for (String target : List.of("附件", "剪贴板")) {
            if (target.equals("剪贴板")) selectFirst(recent());
            for (String hint : List.of("超时", "未确认")) {
                selectFirst(recent());
                String message = ShadowToast.getTextOfLatestToast();
                assertTrue(message, message.contains(hint) && message.contains(target));
                assertFalse(message.contains(privateText));
                assertFalse(tasks.read(id).toString().contains(privateText));
                transfer.onRemoteForeground();
            }
        }
        assertEquals("completed", tasks.read(id).getString("state"));
        verify(client, times(4)).json(eq("paste"), any());
        verify(client, times(2)).json(eq("copy-image"), any());
    }

    @Test public void failedCopyKeepsFileCompleteAndNeverTriggersAnotherAutomaticAction() throws Exception {
        doThrow(copyOffered()).when(client).json(eq("paste"), any());
        doThrow(new IOException("not copied")).when(client).json(eq("copy-image"), any());
        String id = upload();
        finish(id, true);
        selectFirst(recent());
        assertEquals("completed", tasks.read(id).getString("state"));
        assertNull(tasks.nextQueued("pc"));
        transfer.uploadFinished(id, "completed");
        idle();
        AlertDialog retry = recent();
        assertTrue(firstRow(retry).contains("复制图片到电脑"));
        active = false;
        selectFirst(retry);
        verify(client).json(eq("paste"), any());
        verify(client).json(eq("copy-image"), any());
        verify(client).json(eq("focus"), any());
    }

    static final class Documents extends ContentProvider {
        String existingName;
        @Override public boolean onCreate() { return true; }
        @Override public String getType(Uri uri) { return Document.MIME_TYPE_DIR; }
        @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
        @Override public int update(Uri uri, ContentValues values, String where, String[] args) { throw new UnsupportedOperationException(); }
        @Override public int delete(Uri uri, String where, String[] args) { throw new UnsupportedOperationException(); }
        @Override public Cursor query(Uri uri, String[] columns, String where, String[] args, String sort) {
            MatrixCursor cursor = new MatrixCursor(columns);
            if ("children".equals(uri.getLastPathSegment())) {
                if (existingName != null) cursor.addRow(new Object[] {"existing", existingName});
                return cursor;
            }
            MatrixCursor.RowBuilder row = cursor.newRow();
            for (String name : columns) {
                switch (name) {
                    case Document.COLUMN_MIME_TYPE: row.add(Document.MIME_TYPE_DIR); break;
                    case Document.COLUMN_FLAGS:
                        row.add("no-create".equals(uri.getLastPathSegment()) ? Document.FLAG_SUPPORTS_WRITE
                                : Document.FLAG_DIR_SUPPORTS_CREATE | Document.FLAG_SUPPORTS_WRITE);
                        break;
                    case OpenableColumns.SIZE: row.add(3L); break;
                    default: row.add(uri.getLastPathSegment());
                }
            }
            return cursor;
        }
    }
}
