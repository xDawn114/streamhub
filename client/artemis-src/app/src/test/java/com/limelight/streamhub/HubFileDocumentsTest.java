package com.limelight.streamhub;

import android.app.Application;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.UriPermission;
import android.net.Uri;
import java.io.IOException;
import java.nio.file.Files;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowContentResolver;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, application = Application.class, manifest = Config.NONE,
        shadows = HubFileTasksConcurrencyTest.PausingAtomicFile.class)
public class HubFileDocumentsTest {
    private static final int READ = Intent.FLAG_GRANT_READ_URI_PERMISSION;
    private static final int WRITE = Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
    private static final Uri FILE = Uri.parse("content://uploads/document/image.jpg");
    private static final Uri TREE = Uri.parse("content://uploads/tree/receives");
    private Application app;
    private ContentResolver resolver;
    private HubFileTasks tasks;

    @Before public void setUp() {
        app = RuntimeEnvironment.getApplication();
        resolver = app.getContentResolver();
        ShadowContentResolver.registerProviderInternal("uploads", new HubQuickTransferTest.Documents());
        tasks = new HubFileTasks(app);
    }

    private UriPermission grant(Uri uri) {
        for (UriPermission grant : resolver.getPersistedUriPermissions())
            if (uri.equals(grant.getUri())) return grant;
        return null;
    }

    @Test public void pausedUploadKeepsReadUntilStagingCommitsAndResumesFromSpool() throws Exception {
        String id = HubFileDocuments.enqueueUpload(app, tasks, "pc", FILE);
        HubFileTasks service = new HubFileTasks(app);
        JSONObject task = service.nextQueued("pc");
        service.save(task.put("attempted", true).put("state", "paused"));
        assertTrue(grant(FILE).isReadPermission());

        byte[] bytes = {1, 2, 3};
        Files.write(service.data(id).toPath(), bytes);
        task.put("sha256", HubFileTasks.sha256(service.data(id), () -> {})).put("staged", true);
        task.put("message", "x".repeat(16384));
        assertThrows(IOException.class, () -> service.save(task));
        assertFalse(tasks.read(id).optBoolean("staged"));
        assertNotNull(grant(FILE));
        service.save(task.put("message", "已暂存"));
        assertNull(grant(FILE));
        service.save(task.put("offset", 2).put("remoteId", "remote-1"));
        HubFileTasks resumed = new HubFileTasks(app);
        assertTrue(resumed.read(id).getBoolean("staged"));
        assertEquals(2, resumed.read(id).getLong("offset"));
        assertArrayEquals(bytes, Files.readAllBytes(resumed.data(id).toPath()));

        resolver.takePersistableUriPermission(FILE, READ);
        resumed.save(resumed.read(id).put("state", "completed"));
        resumed.clearFinished();
        assertNotNull(grant(FILE));
    }

    @Test public void concurrentSelectionsShareOneReadUntilLastUnstagedTaskEnds() throws Exception {
        HubFileTasks other = new HubFileTasks(app);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        CyclicBarrier start = new CyclicBarrier(2);
        try {
            Future<String> first = workers.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return HubFileDocuments.enqueueUpload(app, tasks, "pc1", FILE);
            });
            Future<String> second = workers.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return HubFileDocuments.enqueueUpload(app, other, "pc2", FILE);
            });
            assertNotEquals(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
        } finally {
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS));
        }
        // Both snapshots predate the first cancellation and its transfer of ownership.
        JSONObject oldest = tasks.list().get(1), newest = other.list().get(0);
        tasks.save(oldest.put("state", "cancelled"));
        tasks.clearFinished();
        other.save(newest.put("attempted", true).put("state", "paused"));
        assertTrue(grant(FILE).isReadPermission());
        new HubFileTasks(app).save(newest.put("state", "cancelled").put("remoteCancelPending", true));
        assertNull(grant(FILE));
    }

    @Test public void preexistingReadsAndDownloadTreeSurviveUploadAndHistoryCleanup() throws Exception {
        Uri writable = Uri.parse("content://uploads/document/writable.jpg");
        resolver.takePersistableUriPermission(FILE, READ);
        resolver.takePersistableUriPermission(writable, READ | WRITE);
        HubFileDocuments.rememberDestination(app, TREE, new Intent().addFlags(READ | WRITE));
        long original = grant(FILE).getPersistedTime();
        for (Uri uri : new Uri[] {FILE, writable}) {
            String id = HubFileDocuments.enqueueUpload(app, tasks, "pc", uri);
            tasks.save(tasks.read(id).put("state", "completed"));
        }
        JSONObject download = tasks.create("pc", "download", TREE.toString(), "file.bin", 3, "", "");
        tasks.save(download.put("state", "cancelled"));
        tasks.clearFinished();
        assertEquals(original, grant(FILE).getPersistedTime());
        assertTrue(grant(writable).isReadPermission());
        assertTrue(grant(writable).isWritePermission());
        assertEquals(TREE, HubFileDocuments.savedDestination(app));
    }

    @Test public void rejectedOrUnwritableRecordRollsBackOnlyItsNewRead() throws Exception {
        Uri invalid = Uri.parse("content://uploads/document/CON");
        assertThrows(IOException.class, () -> HubFileDocuments.enqueueUpload(app, tasks, "pc", invalid));
        assertNull(grant(invalid));
        String tooLarge = "x".repeat(16384);
        assertThrows(IOException.class, () -> HubFileDocuments.enqueueUpload(app, tasks, tooLarge, FILE));
        assertNull(grant(FILE));
        resolver.takePersistableUriPermission(FILE, READ);
        assertThrows(IOException.class, () -> HubFileDocuments.enqueueUpload(app, tasks, tooLarge, FILE));
        assertTrue(grant(FILE).isReadPermission());
        assertTrue(tasks.list().isEmpty());
    }

    @Test public void callbackFailureDoesNotRollBackACommittedUpload() throws Exception {
        assertThrows(IllegalStateException.class, () -> HubFileDocuments.enqueueUpload(app, tasks,
                "pc", FILE, id -> { throw new IllegalStateException(); }));
        assertNotNull(grant(FILE));
        tasks.save(tasks.nextQueued("pc").put("state", "completed"));
        assertNull(grant(FILE));
    }

    @Test public void olderUnstagedRecordCanStillReadAfterNewUploadIsCleared() throws Exception {
        JSONObject old = tasks.create("old", "upload", FILE.toString(), "old.jpg", 3, "", "");
        String id = HubFileDocuments.enqueueUpload(app, tasks, "pc", FILE);
        tasks.save(tasks.read(id).put("state", "cancelled"));
        tasks.clearFinished();
        assertNotNull(grant(FILE));
        tasks.save(old.put("state", "cancelled"));
        assertNull(grant(FILE));
    }

    @Test public void replacementGrantDuringUploadIsLeftAlone() throws Exception {
        String id = HubFileDocuments.enqueueUpload(app, tasks, "pc", FILE);
        resolver.releasePersistableUriPermission(FILE, READ);
        resolver.takePersistableUriPermission(FILE, READ | WRITE);
        tasks.save(tasks.read(id).put("state", "cancelled"));
        assertTrue(grant(FILE).isReadPermission());
        assertTrue(grant(FILE).isWritePermission());
    }

    @Test public void aLaterUserReadIsNotReleasedByAnOldTask() throws Exception {
        String id = HubFileDocuments.enqueueUpload(app, tasks, "pc", FILE);
        long old = grant(FILE).getPersistedTime();
        revokeUntilNextTimestamp();
        resolver.takePersistableUriPermission(FILE, READ);
        assertNotEquals(old, grant(FILE).getPersistedTime());
        tasks.save(tasks.read(id).put("state", "cancelled"));
        assertTrue(grant(FILE).isReadPermission());
    }

    @Test public void queueReacquisitionCanHandOffToAnOlderUnstagedTask() throws Exception {
        String first = HubFileDocuments.enqueueUpload(app, tasks, "pc1", FILE);
        long old = grant(FILE).getPersistedTime();
        revokeUntilNextTimestamp();
        String second = HubFileDocuments.enqueueUpload(app, tasks, "pc2", FILE);
        assertNotEquals(old, grant(FILE).getPersistedTime());
        tasks.save(tasks.read(second).put("state", "cancelled"));
        assertNotNull(grant(FILE));
        tasks.save(tasks.read(first).put("state", "cancelled"));
        assertNull(grant(FILE));
    }

    private void revokeUntilNextTimestamp() throws InterruptedException {
        resolver.releasePersistableUriPermission(FILE, READ);
        // ShadowContentResolver timestamps grants with the host clock, not the paused looper.
        Thread.sleep(25);
    }

    @Test public void unreadableSiblingRecordKeepsGrantAndDoesNotFailCancellation() throws Exception {
        String first = HubFileDocuments.enqueueUpload(app, tasks, "pc1", FILE);
        String second = HubFileDocuments.enqueueUpload(app, tasks, "pc2", FILE);
        Files.write(tasks.data(second).toPath().resolveSibling(second + ".json"), new byte[] {'{'});
        tasks.save(tasks.read(first).put("state", "cancelled"));
        assertEquals("cancelled", tasks.read(first).getString("state"));
        assertNotNull(grant(FILE));
    }
}
