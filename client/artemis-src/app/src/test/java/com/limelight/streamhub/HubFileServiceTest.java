package com.limelight.streamhub;

import android.app.Application;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.net.Uri;
import android.os.Looper;
import android.os.SystemClock;
import java.io.ByteArrayOutputStream;
import java.net.SocketTimeoutException;
import java.security.MessageDigest;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowContentResolver;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, application = Application.class,
        shadows = HubFileTasksConcurrencyTest.PausingAtomicFile.class)
public class HubFileServiceTest {
    private static final Uri TREE = Uri.parse("content://downloads.documents/tree/original");
    private static final int GRANTS = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
    private static final String REMOTE = "download-1", STATUS = "tasks/" + REMOTE;
    private ServiceController<HubFileService> controller;
    private HubFileService service;
    private HubFileTasks tasks;
    private HubQuickTransferTest.Documents documents;
    private String hash;

    @Before public void setUp() throws Exception {
        controller = Robolectric.buildService(HubFileService.class).create();
        service = controller.get();
        new HubStore(service).put("deviceId", "pc");
        tasks = new HubFileTasks(service);
        documents = new HubQuickTransferTest.Documents();
        ShadowContentResolver.registerProviderInternal(TREE.getAuthority(), documents);
        service.getContentResolver().takePersistableUriPermission(TREE, GRANTS);
        hash = HubControlClient.hex(MessageDigest.getInstance("SHA-256").digest());
    }

    @After public void tearDown() { controller.destroy(); }

    private String queue() throws Exception {
        return tasks.enqueueDownload("pc", TREE.toString(), "desktop", new JSONObject()
                .put("name", "file.txt").put("path", "private/file.txt").put("size", 0));
    }

    private JSONObject incoming() throws Exception {
        return tasks.create("pc", "download", TREE.toString(), "file.txt", 0, REMOTE, hash);
    }

    private JSONObject status(String state) throws Exception {
        return new JSONObject().put("task", new JSONObject().put("id", REMOTE).put("direction", "download")
                .put("name", "file.txt").put("state", state).put("size", 0).put("sha256", hash));
    }

    private void assertNoDelivery(HubFileClient client, String id) throws Exception {
        verify(client, never()).data(anyString(), anyLong(), any());
        verify(client, never()).json(eq(STATUS + "/complete"), any());
        assertFalse(tasks.read(id).has("publicationPhase"));
    }

    private void awaitStopped(int startId) throws Exception {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (HubFileService.busy() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(2);
        }
        assertFalse(HubFileService.busy());
        assertEquals(startId, shadowOf(service).getStopSelfResultId());
        assertTrue(shadowOf(service).isForegroundStopped());
    }

    private Notification notification() {
        shadowOf(Looper.getMainLooper()).idle();
        return shadowOf(service.getSystemService(NotificationManager.class)).getNotification(7403);
    }

    private HubSessionLease beginSession(String mode) {
        new HubStore(service).put("invitation", "invalid-test-trust");
        return HubSessionLease.start(service, "127.0.0.1", "notification-lease", mode, "", 100);
    }

    @Test public void runningTransferCannotOpenFilesOverTheStreamAndRecoversAfterExit() throws Exception {
        PendingIntent before = notification().contentIntent;
        assertNotNull(before);
        HubSessionLease lease = beginSession("remote");
        try {
            Notification during = notification();
            assertNull(during.contentIntent);
            assertEquals("pause", shadowOf(during.actions[0].actionIntent).getSavedIntent().getAction());
            assertThrows(PendingIntent.CanceledException.class, () -> before.send());
        } finally {
            lease.end();
        }
        PendingIntent after = notification().contentIntent;
        assertNotNull(after);
        assertEquals(HubFilesActivity.class.getName(), shadowOf(after).getSavedIntent().getComponent().getClassName());
    }

    @Test public void earlierProgressCallbackCannotLeaveTheOldNotificationClickable() throws Exception {
        PendingIntent before = notification().contentIntent;
        service.getContentResolver().releasePersistableUriPermission(TREE, Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        SystemClock.sleep(1000);
        service.runTask(queue(), false);
        HubSessionLease lease = beginSession("remote");
        try {
            Notification progress = notification();
            assertEquals("正在准备文件", progress.extras.getCharSequence(Notification.EXTRA_TEXT));
            assertNull(progress.contentIntent);
            assertThrows(PendingIntent.CanceledException.class, () -> before.send());
        } finally {
            lease.end();
        }
        assertNotNull(notification().contentIntent);
    }

    @Test public void transferCreatedDuringTabletSessionOnlyOffersPause() throws Exception {
        controller.destroy();
        HubSessionLease lease = beginSession("tablet");
        try {
            controller = Robolectric.buildService(HubFileService.class).create();
            service = controller.get();
            assertNull(notification().contentIntent);
            assertEquals("pause", shadowOf(notification().actions[0].actionIntent).getSavedIntent().getAction());
        } finally {
            lease.end();
        }
        assertNotNull(notification().contentIntent);
    }

    @Test public void delayedPauseNotificationDoesNotLeaveAnIdleForegroundService() throws Exception {
        service.onStartCommand(new Intent("pause"), 0, 8);
        awaitStopped(8);
    }

    @Test public void pauseNotificationWhileActiveStopsWithItsOwnStartId() throws Exception {
        String first = queue();
        service.getContentResolver().releasePersistableUriPermission(TREE, Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        service.onStartCommand(new Intent().putExtra("id", first), 0, 10);
        assertTrue(HubFileService.busy());
        service.onStartCommand(new Intent("pause"), 0, 11);
        awaitStopped(11);
        assertEquals("paused", tasks.read(first).getString("state"));
    }

    @Test public void overlappingStartsDrainBothQueuedFilesAndStopWithLatestId() throws Exception {
        String first = queue(), second = queue();
        service.getContentResolver().releasePersistableUriPermission(TREE, Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        service.onStartCommand(new Intent().putExtra("id", first), 0, 20);
        service.onStartCommand(new Intent().putExtra("id", second), 0, 21);
        awaitStopped(21);
        assertTrue(tasks.read(first).getBoolean("attempted"));
        assertTrue(tasks.read(second).getBoolean("attempted"));
        assertNull(tasks.nextQueued("pc"));
    }

    @Test public void failedFirstWriteDoesNotRestartTheSameTransferForever() throws Exception {
        String id = queue();
        JSONObject record = tasks.read(id).put("padding", "");
        int available = 16384 - record.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        tasks.save(record.put("padding", "x".repeat(available)));
        service.onStartCommand(new Intent().putExtra("id", id), 0, 22);
        awaitStopped(22);
        assertEquals(id, tasks.nextQueued("pc").getString("id"));
        assertFalse(tasks.read(id).optBoolean("attempted"));
    }

    @Test public void delayedStartCannotReviveACancelledSelection() throws Exception {
        String id = queue();
        try (MockedConstruction<HubFileClient> clients = mockConstruction(HubFileClient.class)) {
            service.runTask(id, true);
            String message = tasks.read(id).getString("message");
            service.runTask(id, false);
            assertTrue(clients.constructed().isEmpty());
            assertEquals("cancelled", tasks.read(id).getString("state"));
            assertEquals(message, tasks.read(id).getString("message"));
            assertNull(tasks.nextQueued("pc"));
        }
    }

    @Test public void revokedOriginalTreeStopsBeforeConnectionEvenWithANewDefault() throws Exception {
        String id = queue();
        Uri other = Uri.parse("content://downloads.documents/tree/other");
        HubFileDocuments.rememberDestination(service, other, new Intent().addFlags(GRANTS));
        service.getContentResolver().releasePersistableUriPermission(TREE, Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        try (MockedConstruction<HubFileClient> clients = mockConstruction(HubFileClient.class)) {
            service.runTask(id, false);
            assertTrue(clients.constructed().isEmpty());
            JSONObject task = tasks.read(id);
            assertEquals("paused", task.getString("state"));
            assertTrue(task.getString("message").contains("重新授权原目录"));
            assertFalse(task.getString("message").contains("content://"));
            assertEquals(TREE.toString(), task.getString("uri"));
            assertEquals(other, HubFileDocuments.savedDestination(service));
            assertNull(tasks.nextQueued("pc"));
        }
    }

    @Test public void reselectConflictRetiresOnlyTheStaleShortcutTask() throws Exception {
        String id = tasks.enqueueDownload("pc", TREE.toString(), "desktop", new JSONObject()
                .put("name", "file.txt").put("path", "private/file.txt").put("size", 0)
                .put("selectionVersion", "BC".repeat(32)));
        JSONObject rejection = new JSONObject().put("reselect", true).put("message", "版本已变化。");
        try (MockedConstruction<HubFileClient> clients = mockConstruction(HubFileClient.class, (client, context) ->
                when(client.json(eq("fetch"), any())).thenThrow(
                        HubControlClient.httpFailure(409, rejection.toString(), "请求失败")))) {
            service.runTask(id, false);
            JSONObject stale = tasks.read(id);
            assertEquals("cancelled", stale.getString("state"));
            assertEquals("", stale.getString("remoteId"));
            assertTrue(stale.getString("message").contains("重新选择"));
            assertFalse(stale.optBoolean("saved"));
            assertNoDelivery(clients.constructed().get(0), id);
            service.runTask(id, false);
            assertEquals(1, clients.constructed().size());
            String ordinary = queue();
            service.runTask(ordinary, false);
            assertEquals("paused", tasks.read(ordinary).getString("state"));
        }
    }

    @Test public void changedSelectionStopsWithoutRetryingAnUnversionedFetch() throws Exception {
        String id = tasks.enqueueDownload("pc", TREE.toString(), "desktop", new JSONObject()
                .put("name", "file.txt").put("path", "private/file.txt").put("size", 0)
                .put("selectionVersion", "BC".repeat(32)));
        try (MockedConstruction<HubFileClient> clients = mockConstruction(HubFileClient.class, (client, context) ->
                when(client.json(eq("fetch"), any())).thenThrow(
                        new HubFileRetryPolicy.HttpFailure(409, "文件已更改，请重新选择。")))) {
            service.runTask(id, false);
            assertEquals(1, clients.constructed().size());
            HubFileClient client = clients.constructed().get(0);
            verify(client).json(eq("fetch"), argThat(body -> "BC".repeat(32).equals(body.opt("selectionVersion"))));
            verify(client, times(1)).json(eq("fetch"), any());
            assertNoDelivery(client, id);
            assertTrue(tasks.read(id).getString("message").contains("重新选择"));
            assertEquals("paused", tasks.read(id).getString("state"));
        }
    }

    @Test public void sameSizeDifferentFileCannotBecomeTheSelectedDownload() throws Exception {
        String id = queue();
        JSONObject wrong = status("ready");
        wrong.getJSONObject("task").put("name", "other.txt");
        try (MockedConstruction<HubFileClient> clients = mockConstruction(HubFileClient.class, (client, context) -> {
            when(client.json(eq("fetch"), any())).thenReturn(wrong);
            when(client.json(STATUS, null)).thenReturn(wrong);
        })) {
            service.runTask(id, false);
            JSONObject task = tasks.read(id);
            assertEquals("paused", task.getString("state"));
            assertEquals("", task.getString("remoteId"));
            verify(clients.constructed().get(0)).json(eq("fetch"), argThat(body -> !body.has("selectionVersion")));
            assertNoDelivery(clients.constructed().get(0), id);
        }
    }

    private MockedStatic<SystemClock> retryClock() {
        MockedStatic<SystemClock> clock = mockStatic(SystemClock.class, CALLS_REAL_METHODS);
        AtomicLong now = new AtomicLong();
        clock.when(SystemClock::elapsedRealtime).thenAnswer(call -> now.addAndGet(1000));
        return clock;
    }

    @Test public void interruptedBlockAndLostConfirmationSaveTheSelectedFileOnce() throws Exception {
        byte[] content = {1, 2, 3};
        hash = HubControlClient.hex(MessageDigest.getInstance("SHA-256").digest(content));
        String id = tasks.enqueueDownload("pc", TREE.toString(), "desktop", new JSONObject()
                .put("name", "file.txt").put("path", "private/file.txt").put("size", content.length)
                .put("selectionVersion", "A1".repeat(32)));
        String temp = ".InPalm-" + id + ".part", target = "file (InPalm " + id.substring(0, 8) + ").txt";
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (MockedStatic<SystemClock> clock = retryClock();
             MockedConstruction<HubSafDocuments> trees = mockConstruction(HubSafDocuments.class, (tree, context) -> {
                 assertEquals(TREE, context.arguments().get(1));
                 when(tree.create(temp)).thenReturn("doc:temp");
                 when(tree.name("doc:temp")).thenReturn(temp);
                 when(tree.write("doc:temp")).thenReturn(output);
                 when(tree.rename("doc:temp", target)).thenReturn("doc:final");
             });
             MockedConstruction<HubFileClient> clients = mockConstruction(HubFileClient.class, (client, context) -> {
                 JSONObject reply = status(context.getCount() == 3 ? "completed" : "ready");
                 reply.getJSONObject("task").put("size", content.length);
                 when(client.json(STATUS, null)).thenReturn(reply);
                 if (context.getCount() == 1) {
                     when(client.json(eq("fetch"), any())).thenReturn(reply);
                     when(client.data(REMOTE, 0, null)).thenReturn(new byte[]{1});
                     when(client.data(REMOTE, 1, null)).thenThrow(new SocketTimeoutException());
                 } else if (context.getCount() == 2) {
                     when(client.data(REMOTE, 1, null)).thenReturn(new byte[]{2, 3});
                     when(client.json(eq(STATUS + "/complete"), any())).thenAnswer(call -> {
                         service.getContentResolver().releasePersistableUriPermission(TREE, GRANTS);
                         throw new SocketTimeoutException();
                     });
                 }
             })) {
            service.runTask(id, false);
            JSONObject task = tasks.read(id);
            assertEquals(task.optString("message"), "completed", task.getString("state"));
            assertEquals("doc:final", task.getString("savedUri"));
            assertFalse(tasks.data(id).exists());
            assertEquals(3, clients.constructed().size());
            verify(clients.constructed().get(0)).json(eq("fetch"), argThat(body ->
                    "desktop".equals(body.optString("rootId")) && "private/file.txt".equals(body.optString("path"))
                            && "A1".repeat(32).equals(body.opt("selectionVersion"))));
            verify(clients.constructed().get(1)).data(REMOTE, 1, null);
            for (HubFileClient retry : clients.constructed().subList(1, 3))
                verify(retry, never()).json(eq("fetch"), any());
            verify(clients.constructed().get(2), never()).json(eq(STATUS + "/complete"), any());
            assertEquals(1, trees.constructed().size());
            HubSafDocuments tree = trees.constructed().get(0);
            verify(tree).create(temp);
            verify(tree).write("doc:temp");
            verify(tree).rename("doc:temp", target);
            assertArrayEquals(content, output.toByteArray());
        }
    }

    @Test public void retryAfterBindingSwitchDoesNotContactTheOtherComputer() throws Exception {
        String id = queue();
        try (MockedStatic<SystemClock> clock = retryClock();
             MockedConstruction<HubFileClient> clients = mockConstruction(HubFileClient.class, (client, context) -> {
                 if (context.getCount() == 1) {
                     when(client.json(eq("fetch"), any())).thenReturn(status("ready"));
                     when(client.json(STATUS, null)).thenThrow(new SocketTimeoutException());
                     doAnswer(call -> {
                         new HubStore(service).put("deviceId", "other");
                         return null;
                     }).when(client).cancel();
                 }
             })) {
            service.runTask(id, false);
            verify(clients.constructed().get(0)).json(STATUS, null);
            for (HubFileClient client : clients.constructed().subList(1, clients.constructed().size()))
                verify(client, never()).connect();
            JSONObject task = tasks.read(id);
            assertEquals("paused", task.getString("state"));
            assertTrue(task.getString("message").contains("绑定已改变"));
            assertEquals(REMOTE, task.getString("remoteId"));
        }
    }

    @Test public void preparationFailureReportsTheCauseAndNeverStartsData() throws Exception {
        String id = queue();
        try (MockedConstruction<HubFileClient> clients = mockConstruction(HubFileClient.class,
                (client, context) -> when(client.json(eq("fetch"), any())).thenReturn(status("failed")))) {
            service.runTask(id, false);
            assertNoDelivery(clients.constructed().get(0), id);
            String message = tasks.read(id).getString("message");
            assertTrue(message.contains("准备文件失败"));
            assertFalse(message.contains("private/"));
        }
    }

    @Test public void hostCancellationAfterFetchStopsBeforeCreatingEvenAnEmptyFile() throws Exception {
        String id = queue();
        try (MockedConstruction<HubFileClient> clients = mockConstruction(HubFileClient.class, (client, context) -> {
            when(client.json(eq("fetch"), any())).thenReturn(status("ready"));
            when(client.json(STATUS, null)).thenReturn(status("cancelled"));
        })) {
            service.runTask(id, false);
            assertEquals("cancelled", tasks.read(id).getString("state"));
            assertTrue(tasks.read(id).getString("message").contains("电脑端已取消"));
            assertFalse(tasks.data(id).exists());
            assertNoDelivery(clients.constructed().get(0), id);
        }
    }

    @Test public void cancellationDuringVerificationPreventsPublicationAndConfirmation() throws Exception {
        String id = incoming().getString("id");
        try (MockedConstruction<HubFileClient> clients = mockConstruction(HubFileClient.class,
                (client, context) -> when(client.json(STATUS, null)).thenReturn(status("ready"), status("cancelled")))) {
            service.runTask(id, false);
            assertEquals("cancelled", tasks.read(id).getString("state"));
            assertFalse(tasks.data(id).exists());
            assertNoDelivery(clients.constructed().get(0), id);
        }
    }

    @Test public void pauseWhileReadingLastBlockDoesNotCommitIt() throws Exception {
        byte[] content = {1, 2, 3};
        hash = HubControlClient.hex(MessageDigest.getInstance("SHA-256").digest(content));
        String id = tasks.create("pc", "download", TREE.toString(), "file.txt", content.length, REMOTE, hash)
                .getString("id");
        JSONObject ready = status("ready");
        ready.getJSONObject("task").put("size", content.length);
        try (MockedConstruction<HubFileClient> clients = mockConstruction(HubFileClient.class, (client, context) -> {
            when(client.json(STATUS, null)).thenReturn(ready);
            when(client.data(REMOTE, 0, null)).thenAnswer(call -> {
                HubFileService.pause();
                return content;
            });
        })) {
            service.runTask(id, false);
            HubFileClient client = clients.constructed().get(0);
            verify(client).data(REMOTE, 0, null);
            verify(client, never()).json(eq(STATUS + "/complete"), any());
            JSONObject task = tasks.read(id);
            assertEquals("paused", task.getString("state"));
            assertEquals(0, task.getLong("offset"));
            assertEquals(0, tasks.data(id).length());
            assertFalse(task.has("publicationPhase"));
        }
    }

    @Test public void permissionRevokedDuringDownloadStopsBeforePublication() throws Exception {
        String id = incoming().getString("id");
        try (MockedConstruction<HubFileClient> clients = mockConstruction(HubFileClient.class,
                (client, context) -> when(client.json(STATUS, null)).thenAnswer(call -> {
                    service.getContentResolver().releasePersistableUriPermission(TREE, GRANTS);
                    return status("ready");
                }))) {
            service.runTask(id, false);
            assertTrue(tasks.read(id).getString("message").contains("重新授权原目录"));
            assertNoDelivery(clients.constructed().get(0), id);
        }
    }

    @Test public void grantRevokedDuringLastStatusReadPreventsCreatingATemporaryFile() throws Exception {
        String id = incoming().getString("id");
        try (MockedConstruction<HubFileClient> clients = mockConstruction(HubFileClient.class, (client, context) -> {
            when(client.json(STATUS, null)).thenReturn(status("ready")).thenAnswer(call -> {
                service.getContentResolver().releasePersistableUriPermission(TREE, GRANTS);
                return status("ready");
            });
        })) {
            service.runTask(id, false);
            verify(clients.constructed().get(0), times(2)).json(STATUS, null);
            assertNoDelivery(clients.constructed().get(0), id);
            assertTrue(tasks.read(id).getString("message").contains("重新授权原目录"));
        }
    }

    @Test public void collisionLeavesExistingDocumentAloneAndKeepsVerifiedSpool() throws Exception {
        String id = incoming().getString("id");
        documents.existingName = "file (InPalm " + id.substring(0, 8) + ").txt";
        try (MockedConstruction<HubFileClient> clients = mockConstruction(HubFileClient.class,
                (client, context) -> when(client.json(STATUS, null)).thenReturn(status("ready")))) {
            service.runTask(id, false);
            assertEquals("paused", tasks.read(id).getString("state"));
            assertTrue(tasks.read(id).getString("message").contains("同名"));
            assertTrue(tasks.data(id).isFile());
            assertNoDelivery(clients.constructed().get(0), id);
        }
    }

    @Test public void savedDownloadCanReconcileALostConfirmationWithoutDirectoryAccess() throws Exception {
        JSONObject task = incoming();
        task.put("saved", true).put("publicationPhase", "saved");
        tasks.save(task);
        service.getContentResolver().releasePersistableUriPermission(TREE, GRANTS);
        try (MockedConstruction<HubFileClient> clients = mockConstruction(HubFileClient.class,
                (client, context) -> when(client.json(STATUS, null)).thenReturn(status("completed")))) {
            String id = task.getString("id");
            service.runTask(id, false);
            assertEquals("completed", tasks.read(id).getString("state"));
            assertFalse(tasks.data(id).exists());
            HubFileClient client = clients.constructed().get(0);
            verify(client).json(STATUS, null);
            verify(client, never()).json(eq(STATUS + "/complete"), any());
            verify(client, never()).data(anyString(), anyLong(), any());
        }
    }

    private enum Stop { PAUSE, INTERRUPT, CHECK_FAILURE, REPLACE, CLEAR }

    private void stopDuringSecondBlock(boolean upload, String key, Stop stop, int retryAt, int expected)
            throws Exception {
        int block = 256 * 1024;
        byte[] data = new byte[2 * block];
        hash = HubControlClient.hex(MessageDigest.getInstance("SHA-256").digest(data));
        String direction = upload ? "upload" : "download";
        JSONObject task = tasks.create("pc", direction, TREE.toString(), "file.txt", data.length, REMOTE, hash);
        String id = task.getString("id");
        if (upload) {
            java.nio.file.Files.write(tasks.data(id).toPath(), data);
            tasks.save(task.put("staged", true));
        }
        JSONObject reply = status(upload ? "receiving" : "ready");
        reply.getJSONObject("task").put("direction", direction).put("size", data.length).put("offset", 0);

        HubMediaBudget budget = HubMediaBudget.SHARED;
        HubNetworkLadder live = budget.start(key, 25000, 7000);
        HubNetworkLadder[] current = {live};
        budget.sample(live, 8000, 6, 60, 30);
        budget.sample(live, 9000, 6, 60, 30);
        AtomicLong now = new AtomicLong(10000);
        try (MockedStatic<SystemClock> clock = mockStatic(SystemClock.class, CALLS_REAL_METHODS);
             MockedConstruction<HubFileClient> clients = mockConstruction(HubFileClient.class, (client, context) -> {
                 when(client.json(STATUS, null)).thenReturn(reply);
                 when(client.data(eq(REMOTE), eq(0L), any())).thenReturn(new byte[block]);
                 doAnswer(call -> {
                     // The first check after committing block one precedes the reservation; the next is in its wait.
                     if (now.get() == 10000 && tasks.read(id).optLong("offset") == block) now.set(10100);
                     else if (now.compareAndSet(10100, 10200)) {
                         if (stop == Stop.INTERRUPT) Thread.currentThread().interrupt();
                         else if (stop == Stop.CHECK_FAILURE) throw new IllegalStateException("check failed");
                         else {
                             if (stop == Stop.REPLACE) {
                                 current[0] = budget.start("new", 25000, 10200);
                                 budget.sample(current[0], 10200, 6, 60, 30);
                                 assertEquals(0, budget.fileDelay(10200, block));
                             } else if (stop == Stop.CLEAR) {
                                 for (int i = 0; i < 9; i++) budget.sample(live, 10200, 0, 60, 30);
                                 budget.sample(live, 10200, 2, 60, 30);
                             }
                             HubFileService.pause();
                             now.set(10500);
                         }
                     }
                     return null;
                 }).when(client).check();
             })) {
            clock.when(SystemClock::elapsedRealtime).thenAnswer(call -> now.get());
            service.runTask(id, false);
            HubFileClient client = clients.constructed().get(0);
            verify(client).data(eq(REMOTE), eq(0L), upload ? eq(new byte[block]) : isNull());
            verify(client, never()).data(eq(REMOTE), eq((long) block), any());
            verify(client, never()).json(eq(STATUS + "/complete"), any());
            JSONObject saved = tasks.read(id);
            assertEquals("paused", saved.getString("state"));
            assertEquals(block, saved.getLong("offset"));
            assertEquals(upload ? data.length : block, tasks.data(id).length());
            if (stop == Stop.CHECK_FAILURE) assertTrue(saved.getString("message").contains("check failed"));
            assertEquals(expected, budget.fileDelay(retryAt, block));
        } finally {
            Thread.interrupted();
            budget.stop(current[0]);
        }
    }

    @Test public void pausedDownloadKeepsOnlyTheSentBlock() throws Exception {
        stopDuringSecondBlock(false, "auto", Stop.PAUSE, 10200, 300);
    }

    @Test public void pausedManualUploadOwesNothingAfterOriginalDeadline() throws Exception {
        stopDuringSecondBlock(true, "", Stop.PAUSE, 10600, 0);
    }

    @Test public void interruptedUploadRestoresPreviousDeadline() throws Exception {
        stopDuringSecondBlock(true, "auto", Stop.INTERRUPT, 10200, 300);
    }

    @Test public void failedClientCheckReleasesUnsentUploadAndReportsFailure() throws Exception {
        stopDuringSecondBlock(true, "auto", Stop.CHECK_FAILURE, 10200, 300);
    }

    @Test public void oldDownloadCannotReleaseNewVideoReservation() throws Exception {
        stopDuringSecondBlock(false, "auto", Stop.REPLACE, 10200, 250);
    }

    @Test public void pausedUploadCannotReviveClearedPressure() throws Exception {
        stopDuringSecondBlock(true, "auto", Stop.CLEAR, 10200, 0);
    }
}
