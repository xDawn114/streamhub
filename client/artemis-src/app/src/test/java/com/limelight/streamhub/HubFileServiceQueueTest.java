package com.limelight.streamhub;

import android.app.Activity;
import android.app.Application;
import android.content.Intent;
import android.net.Uri;
import android.os.Looper;
import java.util.concurrent.ExecutorService;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowContentResolver;
import org.robolectric.shadows.ShadowToast;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, application = Application.class,
        shadows = HubFileTasksConcurrencyTest.PausingAtomicFile.class)
public class HubFileServiceQueueTest {
    private static final Uri TREE = Uri.parse("content://quick.documents/tree/receives");
    private ActivityController<Activity> screen;
    private ServiceController<HubFileService> controller;
    private HubQuickTransfer quick;
    private HubFileTasks tasks;
    private int picker;
    private boolean foreground = true;

    @Before public void setUp() throws Exception {
        screen = Robolectric.buildActivity(Activity.class).setup();
        Activity activity = screen.get();
        activity.getIntent().putExtra("HubLeaseId", "lease");
        HubStore store = new HubStore(activity);
        store.put("invitation", "fixture");
        store.put("deviceId", "pc");
        store.put("clientId", "phone");
        tasks = new HubFileTasks(activity);
        ShadowContentResolver.registerProviderInternal(TREE.getAuthority(), new HubQuickTransferTest.Documents());
        HubFileClient client = mock(HubFileClient.class);
        when(client.isCurrent()).thenReturn(true);
        when(client.register()).thenReturn(new JSONObject().put("enabled", true).put("allowed", true));
        when(client.json(eq("focus"), any())).thenReturn(new JSONObject().put("focusId", "original"));
        JSONObject file = new JSONObject().put("rootId", "desk").put("name", "new.txt").put("path", "new.txt")
                .put("size", 3).put("selectionVersion", "A".repeat(64));
        when(client.json(eq("selection"), any())).thenReturn(new JSONObject().put("files", new JSONArray().put(file)));
        ExecutorService worker = mock(ExecutorService.class);
        doAnswer(call -> { call.<Runnable>getArgument(0).run(); return null; }).when(worker).execute(any());
        quick = new HubQuickTransfer(activity, "host", "lease", () -> true, () -> foreground,
                (intent, code) -> { picker = code; return true; }, client, worker);
        controller = Robolectric.buildService(HubFileService.class).create();
    }

    @After public void tearDown() {
        quick.close();
        controller.destroy();
        screen.pause().stop().destroy();
    }

    private String queue(String name) throws Exception {
        return tasks.enqueueDownload("pc", "content://unavailable/tree/old", "desk",
                new JSONObject().put("name", name).put("path", name).put("size", 0));
    }

    @Test public void downloadDuringNotificationPauseShowsRecoveryAndPreservesQueue() throws Exception {
        enqueueWhileStopping(false);
    }

    @Test public void uploadDuringDiscardShowsRecoveryAndPreservesQueue() throws Exception {
        enqueueWhileStopping(true);
    }

    private void enqueueWhileStopping(boolean discard) throws Exception {
        String first = queue("first.txt"), waiting = queue("waiting.txt");
        quick.run(discard ? HubQuickBarModel.FILE : HubQuickBarModel.QUICK_SAVE);
        shadowOf(Looper.getMainLooper()).idle();
        HubFileService service = controller.get();
        Intent data = discard ? new Intent().setData(Uri.parse("content://quick.documents/document/new.jpg"))
                : new Intent().setData(TREE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        // Post the picker callback ahead of finishTransfer, then stop before the main looper runs it.
        quick.result(picker, Activity.RESULT_OK, data);
        service.onStartCommand(new Intent().putExtra("id", first).putExtra("discard", discard), 0, 1);
        if (!discard) service.onStartCommand(new Intent("pause"), 0, 2);
        assertTrue(HubFileService.busy());
        long deadline = System.nanoTime() + 5_000_000_000L;
        do {
            shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(2);
        } while (HubFileService.busy() && System.nanoTime() < deadline);
        assertFalse(HubFileService.busy());
        assertEquals(discard ? "cancelled" : "paused", tasks.read(first).getString("state"));
        assertEquals(waiting, tasks.nextQueued("pc").getString("id"));
        assertEquals(3, tasks.list().size());
        assertFalse(tasks.list().get(0).optBoolean("attempted"));
        assertNull(shadowOf(screen.get().getApplication()).getNextStartedService());
        String message = ShadowToast.getTextOfLatestToast();
        assertTrue(message, message.contains("最近传输") && message.contains("继续传输"));
    }

    private Intent queueTwoWithExpiredGrant() {
        quick.run(HubQuickBarModel.QUICK_SAVE);
        shadowOf(Looper.getMainLooper()).idle();
        quick.result(picker, Activity.RESULT_OK, new Intent().setData(TREE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION));
        shadowOf(Looper.getMainLooper()).idle();
        quick.run(HubQuickBarModel.QUICK_SAVE);
        shadowOf(Looper.getMainLooper()).idle();
        screen.get().getContentResolver().releasePersistableUriPermission(TREE, Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        Intent first = shadowOf(screen.get().getApplication()).getNextStartedService();
        assertNotNull(shadowOf(screen.get().getApplication()).getNextStartedService());
        return first;
    }

    private void drain(Intent intent) throws Exception {
        controller.get().onStartCommand(intent, 0, 4);
        long deadline = System.nanoTime() + 5_000_000_000L;
        do {
            shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(2);
        } while (HubFileService.busy() && System.nanoTime() < deadline);
        assertFalse(HubFileService.busy());
        shadowOf(Looper.getMainLooper()).idle();
    }

    private Intent queueUpload() {
        quick.run(HubQuickBarModel.FILE);
        shadowOf(Looper.getMainLooper()).idle();
        quick.result(picker, Activity.RESULT_OK, new Intent().setData(Uri.parse("content://quick.documents/document/new.jpg")));
        shadowOf(Looper.getMainLooper()).idle();
        return shadowOf(screen.get().getApplication()).getNextStartedService();
    }

    @Test public void quickUploadFailureBeforeConnectingIsVisibleAtQueueEnd() throws Exception {
        Intent start = queueUpload();
        String id = start.getStringExtra("id");
        // Make the worker refuse the task before opening the network connection.
        tasks.save(tasks.read(id).put("computer", "other"));
        int before = ShadowToast.shownToastCount();
        drain(new Intent().putExtra("id", id));
        assertEquals("paused", tasks.read(id).getString("state"));
        assertEquals(before + 1, ShadowToast.shownToastCount());
        String summary = ShadowToast.getTextOfLatestToast();
        assertTrue(summary, summary.contains("上传未完成") && summary.contains("最近传输"));
        assertFalse(summary.contains(".jpg"));
    }

    @Test public void cancelledQuickUploadDoesNotPromptForResume() throws Exception {
        Intent start = queueUpload();
        int before = ShadowToast.shownToastCount();
        drain(new Intent().putExtra("id", start.getStringExtra("id")).putExtra("discard", true));
        quick.onRemoteForeground();
        assertEquals("cancelled", tasks.read(start.getStringExtra("id")).getString("state"));
        assertEquals(before, ShadowToast.shownToastCount());
    }

    @Test public void quickFailuresShowOneActionableSummaryWithoutOtherDownloads() throws Exception {
        queue("unrelated.txt");
        Intent first = queueTwoWithExpiredGrant();
        int before = ShadowToast.shownToastCount();
        drain(first);
        assertNull(tasks.nextQueued("pc"));
        assertEquals(before + 1, ShadowToast.shownToastCount());
        String summary = ShadowToast.getTextOfLatestToast();
        assertTrue(summary, summary.contains("2 个") && summary.contains("最近传输"));
        assertFalse(summary.contains(".txt"));
        assertNull(shadowOf(screen.get()).getNextStartedActivity());
    }

    @Test public void summaryWaitsForStreamFocusAndNeverRestartsAnything() throws Exception {
        Intent first = queueTwoWithExpiredGrant();
        foreground = false;
        int before = ShadowToast.shownToastCount();
        drain(first);
        quick.onRemoteForeground();
        assertEquals(before, ShadowToast.shownToastCount());
        foreground = true;
        quick.onRemoteForeground();
        quick.onRemoteForeground();
        assertEquals(before + 1, ShadowToast.shownToastCount());
        assertNull(shadowOf(screen.get().getApplication()).getNextStartedService());
    }

    @Test public void previousStreamCompletionDoesNotReachANewLease() throws Exception {
        Intent first = queueTwoWithExpiredGrant();
        int before = ShadowToast.shownToastCount();
        screen.get().getIntent().putExtra("HubLeaseId", "new-lease");
        drain(first);
        quick.onRemoteForeground();
        assertEquals(before, ShadowToast.shownToastCount());
    }

    @Test public void lateQuickStartCannotRetryPausedFirstOrDrainOldQueue() throws Exception {
        String waiting = queue("waiting.txt");
        quick.run(HubQuickBarModel.QUICK_SAVE);
        shadowOf(Looper.getMainLooper()).idle();
        quick.result(picker, Activity.RESULT_OK, new Intent().setData(TREE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION));
        shadowOf(Looper.getMainLooper()).idle();
        Intent delayed = shadowOf(screen.get().getApplication()).getNextStartedService();
        String id = delayed.getStringExtra("id");
        tasks.save(tasks.read(id).put("attempted", true).put("message", "已暂停"));
        screen.get().getContentResolver().releasePersistableUriPermission(TREE, Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        controller.get().onStartCommand(delayed, 0, 3);
        assertFalse(HubFileService.busy());
        assertEquals("已暂停", tasks.read(id).getString("message"));
        assertEquals(waiting, tasks.nextQueued("pc").getString("id"));
    }
}
