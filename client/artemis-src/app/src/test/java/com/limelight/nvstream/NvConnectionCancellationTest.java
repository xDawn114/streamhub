package com.limelight.nvstream;

import com.limelight.nvstream.av.audio.AudioRenderer;
import com.limelight.nvstream.av.video.VideoDecoderRenderer;
import com.limelight.nvstream.http.ComputerDetails;
import com.limelight.nvstream.http.NvApp;
import com.limelight.nvstream.http.NvHTTP;
import com.limelight.nvstream.http.PairingManager;
import com.limelight.nvstream.jni.MoonBridge;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.MockedConstruction;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.util.ReflectionHelpers;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE, application = android.app.Application.class,
        shadows = NvConnectionCancellationTest.RecordingBridge.class)
public class NvConnectionCancellationTest {
    private static final int TIMEOUT_SECONDS = 5;
    private static Calls calls;
    private final List<Attempt> attempts = new ArrayList<>();
    private Semaphore permits;

    private static class Calls {
        final List<String> events = new CopyOnWriteArrayList<>();
        final CountDownLatch enteringNative = new CountDownLatch(1);
        final CountDownLatch interrupted = new CountDownLatch(1);
        CountDownLatch finishNative = new CountDownLatch(0);
        volatile NvConnectionListener owner;
        int result;

        void record(String event) {
            events.add(Thread.holdsLock(MoonBridge.class) ? event : "unlocked " + event);
        }
    }

    @Implements(value = MoonBridge.class, isInAndroidSdk = false)
    public static class RecordingBridge {
        @Implementation protected static void __staticInitializer__() {}

        @Implementation protected static void setupBridge(VideoDecoderRenderer video, AudioRenderer audio,
                                                           NvConnectionListener listener) {
            calls.record("setup");
            calls.owner = listener;
        }

        @Implementation protected static int startConnection(String address, String app, String gfe,
                String url, int codecs, int width, int height, int fps, int bitrate, int packetSize,
                int remote, int audio, int formats, int refresh, byte[] key, byte[] iv, int capabilities,
                int colorSpace, int colorRange, boolean adaptiveBitrate) {
            calls.record("start");
            calls.enteringNative.countDown();
            awaitUninterruptibly(calls.finishNative);
            calls.record("return");
            return calls.result;
        }

        @Implementation protected static void interruptConnection() {
            calls.events.add(Thread.holdsLock(MoonBridge.class) ? "locked interrupt" : "interrupt");
            calls.interrupted.countDown();
        }

        @Implementation protected static void stopConnection() { calls.record("stop"); }

        @Implementation protected static void cleanupBridge() {
            calls.record("cleanup");
            calls.owner = null;
        }
    }

    // Model a host call that completes successfully even after the Java worker was interrupted.
    private static void awaitUninterruptibly(CountDownLatch latch) {
        for (;;) {
            try {
                assertTrue("Timed out waiting for test release", latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
                return;
            } catch (InterruptedException ignored) {
                // Deliberately consume the interrupt so the cancellation check is exercised.
            }
        }
    }

    private static void await(CountDownLatch latch) throws InterruptedException {
        assertTrue("Startup did not reach the expected stage", latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
    }

    private static void awaitCondition(String description, BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= deadline) fail(description);
            Thread.yield();
        }
    }

    private static void join(Thread thread) throws InterruptedException {
        thread.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
        assertFalse("Thread did not finish: " + thread.getName(), thread.isAlive());
    }

    private static class Attempt implements NvConnection.StartupTimeline {
        final NvConnectionListener listener = mock(NvConnectionListener.class);
        final NvConnection connection = new NvConnection(null, new ComputerDetails.AddressTuple("192.0.2.1", 47989),
                47984, "client", new StreamConfiguration.Builder()
                .setApp(new NvApp("Desktop", "desktop", 7, false)).setResolution(1920, 1080)
                .setRemoteConfiguration(StreamConfiguration.STREAM_CFG_LOCAL)
                .setAudioConfiguration(new MoonBridge.AudioConfiguration(2, 3)).build(), null, null);
        final CountDownLatch launched = new CountDownLatch(1);
        final CountDownLatch acquired = new CountDownLatch(1);
        final CountDownLatch backoff = new CountDownLatch(1);
        CountDownLatch finishLaunch = new CountDownLatch(0);
        CountDownLatch beforeBridge = new CountDownLatch(0);
        boolean failLaunch;
        Thread worker;
        Throwable failure;
        MockedConstruction<NvHTTP> clients;

        void start() throws InterruptedException {
            connection.setStartupTimeline(this);
            connection.start(null, mock(VideoDecoderRenderer.class), listener);
            await(launched);
        }

        void finish() throws InterruptedException {
            join(worker);
            if (failure != null) throw new AssertionError("Startup worker failed", failure);
        }

        @Override public void stageStarted(String key) {
            if ("app-retry-backoff".equals(key)) backoff.countDown();
            if (!"host-app-start".equals(key)) return;
            worker = Thread.currentThread();
            worker.setUncaughtExceptionHandler((thread, error) -> failure = error);
            // Mockito construction scopes are thread-local. Install it on the real startup worker.
            clients = mockConstruction(NvHTTP.class, (http, ignored) -> {
                ComputerDetails details = new ComputerDetails();
                details.pairState = PairingManager.PairState.PAIRED;
                when(http.getServerInfo(true)).thenReturn("info");
                when(http.getServerVersion("info")).thenReturn("7.1.0");
                when(http.getComputerDetails("info")).thenReturn(details);
                when(http.launchApp(any(), anyString(), anyString(), anyInt(), anyBoolean())).thenAnswer(call -> {
                    launched.countDown();
                    awaitUninterruptibly(finishLaunch);
                    if (failLaunch) throw new IOException("retry");
                    return true;
                });
            });
        }

        @Override public void stageCompleted(String key) {
            if ("host-app-start".equals(key)) clients.close();
            if ("connection-semaphore".equals(key)) {
                acquired.countDown();
                awaitUninterruptibly(beforeBridge);
            }
        }
    }

    @Before public void setUp() {
        calls = new Calls();
        permits = ReflectionHelpers.getStaticField(NvConnection.class, "connectionAllowed");
        assertEquals(1, permits.availablePermits());
    }

    private Attempt attempt() {
        Attempt attempt = new Attempt();
        attempts.add(attempt);
        return attempt;
    }

    @After public void tearDown() throws InterruptedException {
        calls.finishNative.countDown();
        for (Attempt attempt : attempts) {
            attempt.finishLaunch.countDown();
            attempt.beforeBridge.countDown();
            attempt.connection.stop();
        }
        for (Attempt attempt : attempts) if (attempt.worker != null) attempt.finish();
        assertNull(calls.owner);
        assertEquals(1, permits.availablePermits());
    }

    @Test public void lateHostSuccessCannotOverwriteReplacement() throws Exception {
        Attempt old = attempt();
        old.finishLaunch = new CountDownLatch(1);
        old.start();
        old.connection.stop();
        assertEquals(1, permits.availablePermits());

        Attempt current = attempt();
        current.start();
        current.finish();
        old.finishLaunch.countDown();
        old.finish();
        old.connection.stop();
        verify(old.listener, never()).stageComplete(anyString());
        verify(old.listener, never()).stageFailed(anyString(), anyInt(), anyInt());
        assertSame(current.listener, calls.owner);
        assertEquals(Arrays.asList("setup", "start", "return"), calls.events);
        assertEquals(0, permits.availablePermits());
    }

    @Test public void cancellingQueuedWaiterLeavesOwnerRunning() throws Exception {
        Attempt owner = attempt();
        owner.start();
        owner.finish();
        Attempt waiter = attempt();
        waiter.start();
        awaitCondition("No worker waiting for the permit", permits::hasQueuedThreads);
        waiter.connection.stop();
        waiter.finish();
        verify(waiter.listener, never()).stageFailed(anyString(), anyInt(), anyInt());
        assertSame(owner.listener, calls.owner);
        assertEquals(Arrays.asList("setup", "start", "return"), calls.events);
        assertEquals(0, permits.availablePermits());
    }

    @Test public void normalStopCleansUpBeforeQueuedConnectionTakesOver() throws Exception {
        Attempt owner = attempt();
        owner.start();
        owner.finish();
        Attempt next = attempt();
        next.start();
        awaitCondition("No worker waiting for the permit", permits::hasQueuedThreads);
        owner.connection.stop();
        next.finish();
        owner.connection.stop();
        assertSame(next.listener, calls.owner);
        assertEquals(Arrays.asList("setup", "start", "return", "interrupt", "stop", "cleanup",
                "setup", "start", "return"), calls.events);
        assertEquals(0, permits.availablePermits());
    }

    @Test public void cancellationAfterAcquireReturnsOnlyThePendingPermit() throws Exception {
        Attempt pending = attempt();
        pending.beforeBridge = new CountDownLatch(1);
        pending.start();
        await(pending.acquired);
        assertEquals(0, permits.availablePermits());
        pending.connection.stop();
        pending.beforeBridge.countDown();
        pending.finish();
        assertTrue(calls.events.isEmpty());
        assertEquals(1, permits.availablePermits());
    }

    @Test public void stoppingRetryBackoffDoesNotFailOrLaunchAgain() throws Exception {
        Attempt retry = attempt();
        retry.failLaunch = true;
        when(retry.listener.stageFailed(anyString(), anyInt(), anyInt())).thenReturn(true);
        retry.start();
        await(retry.backoff);
        retry.connection.stop();
        retry.finish();
        verify(retry.listener).stageFailed(eq("Desktop"), anyInt(), eq(0));
        assertTrue(calls.events.isEmpty());
    }

    @Test public void failedNativeStartCleansUpWithoutCallerStop() throws Exception {
        calls.result = -1;
        Attempt failed = attempt();
        failed.start();
        failed.finish();
        assertNull(calls.owner);
        assertEquals(1, permits.availablePermits());
        calls.result = 0;
        Attempt current = attempt();
        current.start();
        current.finish();
        failed.connection.stop();
        assertSame(current.listener, calls.owner);
        assertEquals(Arrays.asList("setup", "start", "return", "cleanup", "setup", "start", "return"), calls.events);
        assertEquals(0, permits.availablePermits());
    }

    @Test public void stopInterruptsNativeStartThenWaitsForFailureCleanup() throws Exception {
        calls.result = -1;
        calls.finishNative = new CountDownLatch(1);
        Attempt pending = attempt();
        pending.start();
        await(calls.enteringNative);
        Thread stop = new Thread(pending.connection::stop);
        stop.start();
        await(calls.interrupted);
        awaitCondition("Stop did not wait for native return", () -> stop.getState() == Thread.State.BLOCKED);
        assertEquals(0, permits.availablePermits());
        calls.finishNative.countDown();
        join(stop);
        pending.finish();
        assertEquals(Arrays.asList("setup", "start", "interrupt", "return", "cleanup"), calls.events);
        assertEquals(1, permits.availablePermits());
    }

    @Test public void doubleStopDrainsSuccessfulNativeStartExactlyOnce() throws Exception {
        calls.finishNative = new CountDownLatch(1);
        Attempt pending = attempt();
        pending.start();
        await(calls.enteringNative);
        Thread first = new Thread(pending.connection::stop);
        Thread second = new Thread(pending.connection::stop);
        first.start();
        await(calls.interrupted);
        second.start();
        awaitCondition("Both stops must wait for native return", () ->
                first.getState() == Thread.State.BLOCKED && second.getState() == Thread.State.BLOCKED);
        calls.finishNative.countDown();
        join(first);
        join(second);
        pending.finish();
        pending.connection.stop();
        assertEquals(Arrays.asList("setup", "start", "interrupt", "return", "stop", "cleanup"), calls.events);
        assertNull(calls.owner);
        assertEquals(1, permits.availablePermits());
    }
}
