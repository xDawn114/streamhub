package com.limelight.streamhub;

import android.content.Context;
import android.content.Intent;
import android.widget.TextView;
import com.limelight.Game;
import com.limelight.binding.input.ControllerHandler;
import com.limelight.binding.input.touch.TouchContext;
import com.limelight.binding.input.touch.TrackpadContext;
import com.limelight.nvstream.input.MouseButtonPacket;
import com.limelight.binding.video.MediaCodecDecoderRenderer;
import com.limelight.ui.StreamView;
import com.limelight.nvstream.NvConnection;
import com.limelight.nvstream.http.NvHTTP;
import com.limelight.nvstream.jni.MoonBridge;
import com.limelight.shadows.ShadowMoonBridge;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CancellationException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowToast;
import org.robolectric.util.ReflectionHelpers;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=28, application=android.app.Application.class)
public class HubPresenceAfterDisconnectTest {
    private Field barrierField;
    private CountDownLatch previousBarrier;
    private CountDownLatch cleanup;

    @Before public void prepare() throws Exception {
        RuntimeEnvironment.getApplication().getSharedPreferences("streamhub-device", Context.MODE_PRIVATE)
                .edit().clear().commit();
        barrierField = Game.class.getDeclaredField("hubConnectionStop");
        barrierField.setAccessible(true);
        previousBarrier = (CountDownLatch) barrierField.get(null);
        cleanup = (CountDownLatch) ReflectionHelpers.callConstructor(barrierField.getType(),
                ReflectionHelpers.ClassParameter.from(int.class, 1));
        barrierField.set(null, cleanup);
    }

    @After public void restoreBarrier() throws Exception { barrierField.set(null, previousBarrier); }

    private Field field(String name) throws Exception {
        Field field = HubActivity.class.getDeclaredField(name); field.setAccessible(true); return field;
    }
    private void invoke(HubActivity activity, String name) throws Exception {
        Method method = HubActivity.class.getDeclaredMethod(name); method.setAccessible(true); method.invoke(activity);
    }

    @Test public void cleanupDoesNotRepublishOrProbeThePreDisconnectStreamingState() throws Exception {
        try (var controller = Robolectric.buildActivity(HubActivity.class).create()) {
            HubActivity activity = controller.get();
            // Invalid trust is deliberate: no test may contact a real computer.
            new HubStore(activity).put("invitation", "invalid-test-trust");
            field("computerOnline").setBoolean(activity, true);
            field("mediaState").set(activity, " · 正在串流");
            field("nextPresenceAt").setLong(activity, Long.MAX_VALUE);
            invoke(activity, "refreshComputerPresence");
            assertEquals("正在结束连接", ((TextView) field("deviceState").get(activity)).getText().toString());
            assertFalse(field("presenceChecking").getBoolean(activity));
            assertNull(field("presenceCoordinator").get(activity));
            assertEquals(0, field("nextPresenceAt").getLong(activity));
        }
    }

    @Test public void completedCleanupDoesNotHideAnotherRealStreamingSession() throws Exception {
        try (var controller = Robolectric.buildActivity(HubActivity.class).create()) {
            HubActivity activity = controller.get();
            field("computerOnline").setBoolean(activity, true);
            field("mediaState").set(activity, " · 正在串流");
            cleanup.countDown();
            assertFalse(Game.isHubConnectionStopping());
            invoke(activity, "renderDeviceState");
            assertEquals("在线 · 正在串流", ((TextView) field("deviceState").get(activity)).getText().toString());
            field("mediaState").set(activity, "");
            invoke(activity, "renderDeviceState");
            assertEquals("在线", ((TextView) field("deviceState").get(activity)).getText().toString());
        }
    }

    @Test public void statusWaitsForTheExistingCleanupBarrierWithoutBlockingUi() throws Exception {
        assertTrue(Game.isHubConnectionStopping());
        assertFalse(Game.awaitHubConnectionStop(0));
        cleanup.countDown();
        assertTrue(Game.awaitHubConnectionStop(0));
        assertFalse(Game.isHubConnectionStopping());
    }

    private Game game(NvConnection connection) {
        Game game = spy(Robolectric.buildActivity(Game.class, new Intent().putExtra("HubManaged", true)).get());
        // Attach the framework host without running Game.onCreate or starting native media.
        androidx.savedstate.SavedStateRegistryController savedState = ReflectionHelpers.getField(game, "mSavedStateRegistryController");
        savedState.performRestore(null);
        androidx.fragment.app.FragmentController fragments = ReflectionHelpers.getField(game, "mFragments");
        fragments.attachHost(null);
        doNothing().when(game).updatePipAutoEnter();
        doNothing().when(game).setMetaKeyCaptureState(anyBoolean());
        ReflectionHelpers.setField(game, "conn", connection);
        ReflectionHelpers.setField(game, "connected", true);
        ReflectionHelpers.setField(game, "attemptedConnection", true);
        return game;
    }

    private void pause(Game game) throws Exception {
        Method method = Game.class.getDeclaredMethod("onPause");
        method.setAccessible(true); method.invoke(game);
    }

    @Test public void finishingPublishesCleanupBeforeHomeCanResume() throws Exception {
        cleanup.countDown();
        CountDownLatch releaseStop = new CountDownLatch(1);
        NvConnection connection = mock(NvConnection.class);
        doAnswer(call -> { releaseStop.await(); return null; }).when(connection).stop();
        Game game = game(connection);
        try {
            game.finish(); pause(game);
            assertTrue("onPause publishes the barrier without waiting for onStop", Game.isHubConnectionStopping());
            assertTrue(ReflectionHelpers.getField(game, "connectionStopRequested"));
            assertFalse(ReflectionHelpers.getField(game, "connected"));
            pause(game);
        } finally {
            releaseStop.countDown();
            assertTrue(Game.awaitHubConnectionStop(2000));
        }
        verify(connection, times(1)).stop();
    }

    @Test public void ordinaryPauseDoesNotStartFinalCleanup() throws Exception {
        cleanup.countDown();
        NvConnection connection = mock(NvConnection.class);
        Game game = game(connection);
        HubQuickTransfer transfer = mock(HubQuickTransfer.class);
        ReflectionHelpers.setField(game, "hubTransfer", transfer);
        pause(game);
        verify(transfer).onRemoteFocusLost();
        assertFalse(Game.isHubConnectionStopping());
        assertFalse(ReflectionHelpers.getField(game, "connectionStopRequested"));
        verify(connection, never()).stop();
    }

    private static class DiscoveryReached extends RuntimeException { }

    private HubSessionCoordinator reconnect(Game game, CountDownLatch waiting) {
        return new HubSessionCoordinator(game, message -> {
            // Stop before address discovery; this fixture has no network transport.
            if (message.equals("正在检查已绑定的电脑…")) throw new DiscoveryReached();
            waiting.countDown();
        });
    }

    private HubSessionLease playing(Game game, String mode) throws Exception {
        game.getSharedPreferences("streamhub-device", Context.MODE_PRIVATE).edit()
                .putString("deviceId", "test-pc").putString("clientId", "test-client")
                .putString("bindingRevision", "test-binding").putString("invitation", "invalid-test-trust").commit();
        game.getSharedPreferences("streamhub-session-cleanup", Context.MODE_PRIVATE).edit().clear().commit();
        game.getIntent().putExtra("HubLeaseId", "test-playing");
        HubSessionLease lease = HubSessionLease.start(game, "127.0.0.1", "test-playing", mode, "", 100);
        lease.rememberCapabilities(new JSONObject().put("capabilities", new JSONObject().put("remoteBackendRelease", true)));
        lease.connected();
        ReflectionHelpers.setField(game, "streamHubMode", mode);
        ReflectionHelpers.setField(game, "hubSessionLease", lease);
        ReflectionHelpers.setField(game, "hubStartupTrace", lease.startupTrace());
        return lease;
    }

    private Intent switchStream(Game game, HubSessionLease.StopSource source) throws Exception {
        var intent = org.mockito.ArgumentCaptor.forClass(Intent.class);
        doNothing().when(game).startActivity(intent.capture());
        Method switchStream = Game.class.getDeclaredMethod("reconnectHubStream",
                HubSessionLease.StopSource.class, int.class, int.class, int.class, int.class, boolean.class);
        switchStream.setAccessible(true);
        switchStream.invoke(game, source, 0, 1280, 770, 60, game.getIntent().getBooleanExtra("HubAutoRotate", false));
        return intent.getValue();
    }

    private String pendingEnd(Game game) {
        return game.getSharedPreferences("streamhub-session-cleanup", Context.MODE_PRIVATE)
                .getString("pendingRemoteEnd", "");
    }

    private HubSessionLease streaming(Game game, String mode) throws Exception {
        ReflectionHelpers.setField(game, "controllerHandler", mock(ControllerHandler.class));
        HubSessionDiagnostics.begin(game, mode);
        return playing(game, mode);
    }

    @Test @Config(shadows=ShadowMoonBridge.class)
    public void onlyTheConfirmedWirelessChangeSurvivesFirstFrameAndRotation() throws Exception {
        Game game = game(mock(NvConnection.class));
        HubSessionLease lease = streaming(game, "tablet");
        HubStore store = new HubStore(game);
        JSONObject size = new JSONObject().put("width", 1920).put("height", 1280).put("fps", 60).put("refreshRate", 60);
        try {
            assertNull(lease.offerReconnect(lease.startupTrace(), 90));
            lease.prepareTabletMode(size, size, false, 0);
            assertTrue(lease.firstFrame(lease.startupTrace()) >= 0);
            assertNull(lease.offerReconnect(lease.startupTrace(), 120));
            HubSessionLease.Reconnect next = lease.offerReconnect(lease.startupTrace(), 90);
            assertEquals(90, next.wirelessCap());
            assertEquals(60, next.tabletFps());
            lease.beginConnection(200);
            size.put("refreshRate", 90);
            lease.prepareTabletMode(size, size, false, next.wirelessCap());
            assertEquals(60, HubTransportPolicy.wirelessTabletFps(store));
            assertTrue(lease.firstFrame(lease.startupTrace()) >= 0);
            assertEquals(90, HubTransportPolicy.wirelessTabletFps(store));
            assertEquals("auto", store.tabletSize());
            assertEquals(60, next.tabletFps());
        } finally { lease.end(); }
    }

    @Test @Config(shadows=ShadowMoonBridge.class)
    public void onlyAConfirmedFirstFrameCanRememberTheExactTabletSize() throws Exception {
        Game game = game(mock(NvConnection.class));
        HubSessionLease lease = streaming(game, "tablet");
        HubStore store = new HubStore(game);
        JSONObject high = new JSONObject().put("width", 1600).put("height", 2400).put("fps", 60).put("refreshRate", 90);
        JSONObject low = new JSONObject().put("width", 1080).put("height", 1920).put("fps", 60);
        try {
            lease.prepareTabletMode(high, high, true, 0);
            assertEquals("", store.tabletSize());
            assertTrue(lease.firstFrame(lease.startupTrace()) >= 0);
            assertEquals("2400x1600", store.tabletSize());
            lease.beginConnection(200);
            lease.prepareTabletMode(high, high, false, 90);
            HubStartupTrace abandoned = lease.startupTrace();
            assertEquals("auto", store.tabletSize());
            lease.beginConnection(300);
            assertEquals(-1, lease.firstFrame(abandoned));
            assertEquals("auto", store.tabletSize());
            assertEquals(60, HubTransportPolicy.wirelessTabletFps(store));
            lease.prepareTabletMode(high, low, true, 0);
            assertTrue(lease.firstFrame(lease.startupTrace()) >= 0);
            assertEquals("auto", store.tabletSize());
            assertEquals(60, lease.offerReconnect(lease.startupTrace()).tabletFps());
        } finally { lease.end(); }
    }

    @Test @Config(shadows=ShadowMoonBridge.class)
    public void queuedDecoderStatsCannotReplaceFirstSampleOfNewConnection() throws Exception {
        Game game = game(mock(NvConnection.class));
        HubSessionLease lease = streaming(game, "tablet");
        try {
            ReflectionHelpers.setField(game, "hubStreamingDisplay", game.getWindowManager().getDefaultDisplay());
            ReflectionHelpers.setField(game, "prefConfig", new com.limelight.preferences.PreferenceConfiguration());
            FutureTask<Void> submit = new FutureTask<>(() -> game.onVideoSample(20, 7, 32, 410, 13, 33), null);
            new Thread(submit).start();
            submit.get(3, TimeUnit.SECONDS);
            HubSessionDiagnostics.begin(game, "remote", "lan");
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
            assertEquals(0, new JSONObject(HubSessionDiagnostics.read(game)).getJSONArray("samples").length());
            lease.beginConnection(200);
            ReflectionHelpers.setField(game, "hubStartupTrace", lease.startupTrace());
            game.onVideoSample(60, 59, 3, 12, 0, 60);
            var samples = new JSONObject(HubSessionDiagnostics.read(game)).getJSONArray("samples");
            assertEquals(1, samples.length());
            assertEquals(59, samples.getJSONObject(0).getInt("renderedFps"));
        } finally { lease.end(); }
    }

    @Test @Config(shadows=ShadowMoonBridge.class)
    public void queuedFirstFrameCannotTurnFailedStartupIntoRecovery() throws Exception {
        NvConnection connection = mock(NvConnection.class);
        Game game = game(connection);
        HubSessionLease lease = streaming(game, "tablet");
        try {
            ReflectionHelpers.setField(game, "hubShortcutForeground", true);
            doReturn(true).when(game).hasWindowFocus();
            doNothing().when(game).startActivity(any(Intent.class));
            HubStartupTrace video = lease.startupTrace();
            // The decoder callback reached the UI queue before the native disconnect handler.
            new android.os.Handler(game.getMainLooper()).post(() -> lease.firstFrame(video));
            FutureTask<Void> disconnect = new FutureTask<>(() -> game.connectionTerminated(-1), null);
            new Thread(disconnect).start();
            disconnect.get(2, TimeUnit.SECONDS);
            String ended = HubSessionDiagnostics.read(game);
            assertTrue(new JSONObject(ended).has("termination"));
            org.robolectric.Shadows.shadowOf(game.getMainLooper()).idle();
            assertTrue(Game.awaitHubConnectionStop(2000));
            verify(connection, times(1)).stop();
            verify(game, never()).startActivity(any(Intent.class));
            assertEquals(ended, HubSessionDiagnostics.read(game));
        } finally { lease.end(); }
    }

    @Test @Config(shadows=ShadowMoonBridge.class)
    public void hostEndRetiresVideoBeforeUiCleanupWithoutFailure() throws Exception {
        Game game = game(mock(NvConnection.class));
        HubSessionLease lease = streaming(game, "remote");
        try {
            String before = HubSessionDiagnostics.read(game);
            FutureTask<Void> stop = new FutureTask<>(() -> game.connectionTerminated(
                    MoonBridge.ML_ERROR_GRACEFUL_TERMINATION), null);
            new Thread(stop).start();
            stop.get(2, TimeUnit.SECONDS);
            assertEquals(-1, lease.firstFrame(lease.startupTrace()));
            lease.terminated(lease.startupTrace(), -1);
            org.robolectric.Shadows.shadowOf(game.getMainLooper()).idle();
            assertTrue(Game.awaitHubConnectionStop(2000));
            assertEquals(1, ShadowToast.shownToastCount());
            assertEquals(before, HubSessionDiagnostics.read(game));
        } finally { lease.end(); }
    }

    @Test @Config(shadows=ShadowMoonBridge.class)
    public void stopRejectsLateFrameButReplacementCanPlayAndRecover() throws Exception {
        Game game = game(mock(NvConnection.class));
        HubSessionLease lease = streaming(game, "tablet");
        try {
            HubStartupTrace old = lease.startupTrace();
            lease.stopRequested(old, HubSessionLease.StopSource.ROTATION);
            String stopped = HubSessionDiagnostics.read(game);
            assertEquals(-1, lease.firstFrame(old));
            assertEquals(stopped, HubSessionDiagnostics.read(game));
            assertNull(lease.offerRecovery(old, -1));
            HubSessionDiagnostics.begin(game, "tablet");
            lease.beginConnection(200);
            HubStartupTrace next = lease.startupTrace();
            lease.connected();
            lease.terminated(old, -1);
            assertEquals(-1, lease.firstFrame(old));
            assertTrue(lease.firstFrame(next) >= 0);
            assertEquals(-1, lease.firstFrame(next));
            lease.terminated(next, -1);
            assertNotNull(lease.offerRecovery(next, -1));
            JSONObject events = new JSONObject(HubSessionDiagnostics.read(game)).getJSONObject("mediaEventsMs");
            assertTrue(events.has("first-frame-rendered"));
            assertTrue(events.has("transport-recovery"));
        } finally { lease.end(); }
    }

    @Test @Config(shadows=ShadowMoonBridge.class)
    public void userExitRejectsLateFrameBeforeNativeStop() throws Exception {
        Game game = game(mock(NvConnection.class));
        HubSessionLease lease = streaming(game, "remote");
        try {
            lease.userExit();
            String stopped = HubSessionDiagnostics.read(game);
            assertEquals(-1, lease.firstFrame(lease.startupTrace()));
            assertEquals(stopped, HubSessionDiagnostics.read(game));
        } finally { lease.end(); }
    }

    @Test @Config(shadows=ShadowMoonBridge.class)
    public void lateDecoderStatsCannotChangeTerminatedConnection() throws Exception {
        Game game = game(mock(NvConnection.class));
        HubSessionLease lease = streaming(game, "remote");
        try {
            ReflectionHelpers.setField(game, "hubStreamingDisplay", game.getWindowManager().getDefaultDisplay());
            ReflectionHelpers.setField(game, "prefConfig", new com.limelight.preferences.PreferenceConfiguration());
            lease.startupTrace().terminated(-1, 500, 1);
            String ended = HubSessionDiagnostics.read(game);
            game.onVideoSample(60, 59, 3, 12, 0, 60);
            assertEquals(ended, HubSessionDiagnostics.read(game));
        } finally { lease.end(); }
    }

    private void roundTripPicker(boolean cancelled, boolean surfaceLost) throws Exception {
        cleanup.countDown();
        NvConnection connection = mock(NvConnection.class);
        when(connection.isInputEnabled()).thenReturn(true);
        Game game = game(connection);
        HubSessionLease lease = streaming(game, "remote");
        HubStartupTrace original = lease.startupTrace();
        HubPickerWindow picker = new HubPickerWindow(game, game::updatePipAutoEnter, () -> fail("expired"));
        HubQuickTransfer transfer = mock(HubQuickTransfer.class);
        MediaCodecDecoderRenderer decoder = mock(MediaCodecDecoderRenderer.class);
        when(decoder.suspendPickerOutput()).thenReturn(true);
        StreamView stream = mock(StreamView.class);
        android.view.SurfaceHolder holder = mock(android.view.SurfaceHolder.class);
        android.view.Surface surface = mock(android.view.Surface.class);
        when(stream.getHolder()).thenReturn(holder);
        when(holder.getSurface()).thenReturn(surface);
        when(surface.isValid()).thenReturn(true);
        when(decoder.resumePickerOutput(surface)).thenReturn(true);
        ReflectionHelpers.setField(game, "hubPicker", picker);
        ReflectionHelpers.setField(game, "hubTransfer", transfer);
        ReflectionHelpers.setField(game, "decoderRenderer", decoder);
        ReflectionHelpers.setField(game, "streamView", stream);
        ReflectionHelpers.setField(game, "surfaceCreated", true);
        ReflectionHelpers.setField(game, "hubShortcutForeground", true);
        doNothing().when(game).startActivityForResult(any(Intent.class), anyInt());
        try {
            lease.firstFrame(original);
            Method open = Game.class.getDeclaredMethod("launchPicker", Intent.class, int.class);
            open.setAccessible(true);
            assertEquals(true, open.invoke(game, new Intent(Intent.ACTION_OPEN_DOCUMENT), 45));
            pause(game);
            if (surfaceLost) game.surfaceDestroyed(holder);
            Method stop = Game.class.getDeclaredMethod("onStop");
            stop.setAccessible(true);
            stop.invoke(game);
            assertFalse(game.isFinishing());
            assertTrue(picker.retain());
            ReflectionHelpers.setField(game, "surfaceCreated", true);
            Method result = Game.class.getDeclaredMethod("onActivityResult", int.class, int.class, Intent.class);
            result.setAccessible(true);
            int status = cancelled ? android.app.Activity.RESULT_CANCELED : android.app.Activity.RESULT_OK;
            Intent data = cancelled ? null : new Intent().setData(android.net.Uri.parse("content://example/selected"));
            result.invoke(game, 44, status, data);
            assertTrue(picker.retain());
            result.invoke(game, 45, status, data);
            assertFalse(picker.pending());
            verify(transfer).result(45, status, data);
            verify(decoder, times(surfaceLost ? 1 : 0)).suspendPickerOutput();
            verify(decoder, times(surfaceLost ? 1 : 0)).resumePickerOutput(surface);
            verify(decoder, never()).prepareForStop();
            verify(connection, never()).stop();
            verify(connection, never()).start(any(), any(), any());
            assertTrue(ReflectionHelpers.getField(game, "connected"));
            assertSame(connection, ReflectionHelpers.getField(game, "conn"));
            assertSame(lease, ReflectionHelpers.getField(game, "hubSessionLease"));
            assertSame(original, lease.startupTrace());
            assertTrue(original.isCurrent());
            JSONObject events = new JSONObject(HubSessionDiagnostics.read(game)).getJSONObject("mediaEventsMs");
            assertTrue(events.getLong("picker-return") >= events.getLong("picker-open"));
            assertNull(ReflectionHelpers.getField(game, "hubReconnect"));
            assertFalse(Game.isHubConnectionStopping());
        } finally { picker.close(); lease.end(); }
    }

    @Test @Config(shadows=ShadowMoonBridge.class)
    public void cancelledPickerPreservesOriginalMediaAndLeaseThroughGameStop() throws Exception {
        roundTripPicker(true, false);
    }

    @Test @Config(shadows=ShadowMoonBridge.class)
    public void successfulPickerWithSurfaceLossReturnsToOriginalMediaAndLease() throws Exception {
        roundTripPicker(false, true);
    }

    @Test @Config(sdk=34, shadows=ShadowMoonBridge.class)
    public void attachedPickerKeepsDecoderOutputAndOriginalLease() throws Exception {
        roundTripPicker(false, false);
    }

    @Test @Config(sdk=34, shadows=ShadowMoonBridge.class)
    public void unexpectedSurfaceLossDuringPickerRestoresOriginalDecoder() throws Exception {
        roundTripPicker(true, true);
    }

    private NvConnection inputConnection() {
        NvConnection connection = mock(NvConnection.class);
        HubInputGate gate = new HubInputGate();
        when(connection.isInputEnabled()).thenAnswer(call -> gate.enabled());
        doAnswer(call -> { gate.setEnabled(call.getArgument(0)); return null; })
                .when(connection).setInputEnabled(anyBoolean());
        return connection;
    }

    private void checkViewOnlyReconnect(HubSessionLease.StopSource source) throws Exception {
        String mode = source == HubSessionLease.StopSource.ROTATION ? "tablet" : "remote";
        NvConnection first = inputConnection();
        Game game = game(first);
        HubSessionLease lease = streaming(game, mode);
        HubStartupTrace original = lease.startupTrace();
        try {
            assertTrue(lease.allowsInput(original));
            lease.firstFrame(original);
            ReflectionHelpers.callInstanceMethod(game, "toggleHubViewOnly");
            assertFalse(first.isInputEnabled());
            assertFalse(lease.allowsInput(original));
            Intent next;
            if (source == HubSessionLease.StopSource.RECOVERY) {
                ReflectionHelpers.setField(game, "hubShortcutForeground", true);
                doReturn(true).when(game).hasWindowFocus();
                var retry = org.mockito.ArgumentCaptor.forClass(Intent.class);
                doNothing().when(game).startActivity(retry.capture());
                game.connectionTerminated(-1);
                next = retry.getValue();
            } else next = switchStream(game, source);
            assertTrue(Game.awaitHubConnectionStop(2000));
            HubSessionLease.Reconnect switchTicket = HubSessionLease.takeReconnect(next);
            assertNotNull(switchTicket);
            HubSessionDiagnostics.begin(game, mode);
            assertSame(lease, switchTicket.resume("127.0.0.1", 200));
            switchTicket.delivered();
            assertFalse(lease.setViewOnly(original, false));
            assertFalse(lease.allowsInput(lease.startupTrace()));
            NvConnection replacement = inputConnection();
            Game resumed = game(replacement);
            ReflectionHelpers.setField(resumed, "hubSessionLease", lease);
            ReflectionHelpers.setField(resumed, "hubStartupTrace", lease.startupTrace());
            ReflectionHelpers.callInstanceMethod(resumed, "restoreHubInputMode");
            assertFalse(replacement.isInputEnabled());
            HubDesktopInput desktop = mock(HubDesktopInput.class);
            ReflectionHelpers.setField(resumed, "hubDesktopInput", desktop);
            ReflectionHelpers.callInstanceMethod(resumed, "toggleHubViewOnly");
            assertTrue(replacement.isInputEnabled());
            verify(desktop).setInputEnabled(true);
            assertTrue(lease.allowsInput(lease.startupTrace()));
            assertFalse(lease.allowsInput(original));
            lease.userExit();
            assertFalse(lease.allowsInput(lease.startupTrace()));
        } finally { lease.end(); }
    }

    @Test @Config(shadows=ShadowMoonBridge.class)
    public void viewOnlySurvivesRemoteTransportRecovery() throws Exception {
        checkViewOnlyReconnect(HubSessionLease.StopSource.RECOVERY);
    }

    @Test @Config(shadows=ShadowMoonBridge.class)
    public void viewOnlySurvivesRemoteResolutionChange() throws Exception {
        checkViewOnlyReconnect(HubSessionLease.StopSource.RESOLUTION);
    }

    @Test @Config(shadows=ShadowMoonBridge.class)
    public void viewOnlySurvivesTabletRotation() throws Exception {
        checkViewOnlyReconnect(HubSessionLease.StopSource.ROTATION);
    }

    @Test @Config(shadows=ShadowMoonBridge.class)
    public void disconnectDiscardsPendingTextAndStillStopsIfInputReleaseFails() throws Exception {
        NvConnection conn = mock(NvConnection.class);
        when(conn.isInputEnabled()).thenReturn(true);
        doThrow(new IllegalStateException("transport closed")).when(conn).setInputEnabled(false);
        Game game = game(conn);
        HubSessionLease lease = streaming(game, "remote");
        try {
            ReflectionHelpers.callInstanceMethod(game, "enqueueCommitText",
                    ReflectionHelpers.ClassParameter.from(String.class, "queued remote text"));
            java.util.Queue<String> pending = ReflectionHelpers.getField(game, "commitTextQueue");
            assertFalse(pending.isEmpty());
            game.connectionTerminated(MoonBridge.ML_ERROR_GRACEFUL_TERMINATION);
            assertTrue(Game.awaitHubConnectionStop(2000));
            assertTrue(pending.isEmpty());
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100));
            verify(conn).setInputEnabled(false);
            verify(conn).stop();
            verify(conn, never()).sendUtf8Text(anyString());
        } finally { lease.end(); }
    }

    @Test @Config(shadows=ShadowMoonBridge.class)
    public void recoveryReleasesHeldDragBeforeNativeStop() throws Exception {
        assertInputDrainedOnRecovery(true);
    }

    @Test @Config(shadows=ShadowMoonBridge.class)
    public void recoveryStopsDelayedTrackpadClickBeforeNativeStop() throws Exception {
        assertInputDrainedOnRecovery(false);
    }

    private void assertInputDrainedOnRecovery(boolean drag) throws Exception {
        NvConnection conn = inputConnection();
        Game game = game(conn);
        HubSessionLease lease = streaming(game, "remote");
        try {
            lease.firstFrame(lease.startupTrace());
            ReflectionHelpers.setField(game, "hubShortcutForeground", true);
            doReturn(true).when(game).hasWindowFocus();
            doNothing().when(game).startActivity(any(Intent.class));
            TouchContext[] contexts = ReflectionHelpers.getField(game, drag ? "touchContextMap" : "trackpadContextMap");
            TrackpadContext pad = new TrackpadContext(conn, 0, drag ? new TrackpadContext.RemoteGesture(game) : null);
            contexts[0] = pad;
            pad.setPointerCount(1);
            pad.touchDownEvent(100, 100, 1, true);
            if (drag) pad.touchMoveEvent(200, 100, android.view.ViewConfiguration.getLongPressTimeout() + 2L);
            else pad.touchUpEvent(100, 100, 50);
            verify(conn).sendMouseButtonDown(MouseButtonPacket.BUTTON_LEFT);
            verify(conn, never()).sendMouseButtonUp(anyByte());
            game.connectionTerminated(-1);
            assertTrue(Game.awaitHubConnectionStop(2000));
            verify(game).startActivity(argThat(i -> i.getBooleanExtra("HubReconnect", false)));
            var order = inOrder(conn);
            order.verify(conn).sendMouseButtonUp(MouseButtonPacket.BUTTON_LEFT);
            order.verify(conn).setInputEnabled(false);
            order.verify(conn).stop();
            assertTrue(pad.isCancelled());
            assertFalse(conn.isInputEnabled());
            assertTrue(lease.allowsInput(lease.startupTrace()));
            pad.touchUpEvent(200, 100, 900);
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(600));
            verify(conn, times(1)).sendMouseButtonUp(anyByte());
        } finally { lease.end(); }
    }

    @Test @Config(shadows=ShadowMoonBridge.class)
    public void queuedTabletTurnCannotReplaceTransportRecovery() throws Exception {
        assertQueuedChangeAfterTermination("tablet", -1);
    }

    @Test @Config(shadows=ShadowMoonBridge.class)
    public void queuedRemoteResizeCannotReplaceTransportRecovery() throws Exception {
        assertQueuedChangeAfterTermination("remote", -1);
    }

    @Test @Config(shadows=ShadowMoonBridge.class)
    public void queuedTabletTurnCannotRestartHostEndedVideo() throws Exception {
        assertQueuedChangeAfterTermination("tablet", MoonBridge.ML_ERROR_GRACEFUL_TERMINATION);
    }

    private void assertQueuedChangeAfterTermination(String mode, int error) throws Exception {
        NvConnection connection = mock(NvConnection.class);
        Game game = game(connection);
        HubSessionLease lease = streaming(game, mode);
        try {
            HubStartupTrace video = lease.startupTrace();
            assertTrue(lease.firstFrame(video) >= 0);
            ReflectionHelpers.setField(game, "hubShortcutForeground", true);
            doReturn(true).when(game).hasWindowFocus();
            var launch = org.mockito.ArgumentCaptor.forClass(Intent.class);
            doNothing().when(game).startActivity(launch.capture());

            // A UI action is already in the queue when the native thread retires this video.
            android.os.Handler main = new android.os.Handler(game.getMainLooper());
            if ("tablet".equals(mode)) main.post(game::rotateScreen);
            else {
                Method change = Game.class.getDeclaredMethod("reconnectHubStream",
                        HubSessionLease.StopSource.class, int.class, int.class, int.class, int.class, boolean.class);
                change.setAccessible(true);
                main.post(() -> {
                    try {
                        change.invoke(game, HubSessionLease.StopSource.RESOLUTION, 0, 1280, 720, 60, false);
                    } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
                });
            }
            FutureTask<Void> loss = new FutureTask<>(() -> game.connectionTerminated(error), null);
            new Thread(loss).start();
            loss.get(2, TimeUnit.SECONDS);
            assertTrue(video.mediaEnded());
            assertFalse(ReflectionHelpers.getField(game, "connectionStopRequested"));
            org.robolectric.Shadows.shadowOf(game.getMainLooper()).idle();
            assertTrue(Game.awaitHubConnectionStop(2000));
            verify(connection).stop();
            if (error == MoonBridge.ML_ERROR_GRACEFUL_TERMINATION) {
                verify(game, never()).startActivity(any(Intent.class));
                assertFalse(HubSessionLease.active());
                return;
            }
            verify(game).startActivity(any(Intent.class));
            Intent retry = launch.getValue();
            HubSessionLease.Reconnect ticket = HubSessionLease.takeReconnect(retry);
            assertNotNull(ticket);
            assertTrue("transport interruption must require host confirmation", ticket.recovering());
            assertNull(HubSessionLease.takeReconnect(retry));
            assertEquals(0, retry.getIntExtra("HubTargetWidth", -1));
            assertEquals(0, retry.getIntExtra("HubOrientation", -1));
        } finally { lease.end(); }
    }

    @Test @Config(shadows=ShadowMoonBridge.class)
    public void transportLossReusesCurrentLeaseOnceAfterNativeStopAndHostConfirmation() throws Exception {
        NvConnection conn = mock(NvConnection.class);
        Game game = game(conn);
        game.getIntent().putExtra("HubOrientation", 90).putExtra("HubLink", "lan");
        HubSessionLease lease = streaming(game, "tablet");
        try {
            lease.firstFrame(lease.startupTrace());
            ReflectionHelpers.setField(game, "hubShortcutForeground", true);
            doReturn(true).when(game).hasWindowFocus();
            var intent = org.mockito.ArgumentCaptor.forClass(Intent.class);
            doNothing().when(game).startActivity(intent.capture());
            game.connectionTerminated(-1);
            assertTrue(Game.awaitHubConnectionStop(2000));
            verify(conn, times(1)).stop();
            Intent retry = intent.getValue();
            assertEquals("lan", retry.getStringExtra("HubLink"));
            assertEquals(90, retry.getIntExtra("HubOrientation", -1));
            HubSessionLease.Reconnect ticket = HubSessionLease.takeReconnect(retry);
            assertTrue(ticket.recovering());
            assertNull(HubSessionLease.takeReconnect(retry));
            HubControlClient control = mock(HubControlClient.class);
            when(control.requestHeartbeat(any())).thenReturn(new JSONObject());
            assertTrue(ticket.confirmRecovery(control));
            verify(control).requestHeartbeat(argThat(body -> "test-playing".equals(body.optString("leaseId"))
                    && "tablet".equals(body.optString("mode")) && "test-client".equals(body.optString("clientId"))));
            HubSessionDiagnostics.begin(game, "tablet");
            assertSame(lease, ticket.resume("127.0.0.1", 200));
            ticket.delivered();
            lease.connected();
            lease.firstFrame(lease.startupTrace());
            assertNull(lease.offerRecovery(lease.startupTrace(), -1));
            assertFalse(ticket.confirmRecovery(control));
        } finally { lease.end(); }
    }

    @Test @Config(shadows=ShadowMoonBridge.class)
    public void recoveryNeverRestartsFailedStartupHostExitOrDecoderErrors() throws Exception {
        Game game = game(mock(NvConnection.class));
        HubSessionLease lease = streaming(game, "remote");
        try {
            HubStartupTrace trace = lease.startupTrace();
            assertNull(lease.offerRecovery(trace, -1));
            lease.firstFrame(trace);
            for (int code : new int[]{0, -100, -101, -102, -103, -104, 403, 409})
                assertNull(lease.offerRecovery(trace, code));
            lease.userExit();
            assertNull(lease.offerRecovery(trace, -1));
        } finally { lease.end(); }
    }

    @Test @Config(shadows=ShadowMoonBridge.class)
    public void pickerAndBackgroundNeverTriggerAutomaticRecovery() throws Exception {
        Game game = game(mock(NvConnection.class));
        HubSessionLease lease = streaming(game, "remote");
        try {
            lease.firstFrame(lease.startupTrace());
            doReturn(true).when(game).hasWindowFocus();
            Method recover = Game.class.getDeclaredMethod("recoverInterruptedStream", int.class);
            recover.setAccessible(true);
            assertEquals(false, recover.invoke(game, -1));
            HubPickerWindow picker = mock(HubPickerWindow.class);
            when(picker.pending()).thenReturn(true);
            ReflectionHelpers.setField(game, "hubPicker", picker);
            ReflectionHelpers.setField(game, "hubShortcutForeground", true);
            assertEquals(false, recover.invoke(game, -1));
            verify(game, never()).startActivity(any());
        } finally { lease.end(); }
    }

    @Test @Config(shadows=ShadowMoonBridge.class)
    public void recoveryRefusesUnstoppedNativeChangedOwnerAndStaleTickets() throws Exception {
        Game game = game(mock(NvConnection.class));
        HubSessionLease lease = streaming(game, "remote");
        try {
            lease.firstFrame(lease.startupTrace());
            HubSessionLease.Reconnect retry = lease.offerRecovery(lease.startupTrace(), -1);
            assertEquals(15000, retry.recoveryRemainingMs());
            HubControlClient control = mock(HubControlClient.class);
            assertFalse(retry.confirmRecovery(control));
            retry.nativeStopped();
            HubStore store = new HubStore(game);
            store.put("bindingRevision", "different");
            assertFalse(retry.confirmRecovery(control));
            store.put("bindingRevision", "test-binding");
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(16));
            assertEquals(0, retry.recoveryRemainingMs());
            assertFalse(retry.confirmRecovery(control));
            verifyNoInteractions(control);
        } finally { lease.end(); }
    }

    private void assertHostEnd(String mode, String expected) throws Exception {
        NvConnection connection = mock(NvConnection.class);
        Game game = game(connection);
        HubSessionLease lease = streaming(game, mode);
        try {
            // The native client normalizes 0x80030023 to zero after video has arrived.
            game.connectionTerminated(MoonBridge.ML_ERROR_GRACEFUL_TERMINATION);
            game.connectionTerminated(MoonBridge.ML_ERROR_GRACEFUL_TERMINATION);
            assertTrue(Game.awaitHubConnectionStop(2000));
            verify(connection, times(1)).stop();
            assertTrue(game.isFinishing());
            assertFalse(HubSessionLease.active());
            assertFalse(new JSONObject(HubSessionDiagnostics.read(game)).has("termination"));
            assertEquals(expected, ShadowToast.getTextOfLatestToast());
            assertEquals(1, ShadowToast.shownToastCount());
        } finally {
            lease.end();
        }
    }

    @Test @Config(shadows=ShadowMoonBridge.class)
    public void hostEndedRemoteShowsOneNoticeWithoutRecordingAnError() throws Exception {
        assertHostEnd("remote", "电脑端已结束远程控制");
    }

    @Test @Config(shadows=ShadowMoonBridge.class)
    public void hostEndedTabletShowsOneNoticeWithoutRecordingAnError() throws Exception {
        assertHostEnd("tablet", "电脑端已结束无线副屏");
    }

    @Test public void onlyActiveVideoCanAnnounceHostEnd() throws Exception {
        Game game = game(mock(NvConnection.class));
        HubSessionLease lease = playing(game, "remote");
        HubStartupTrace old = lease.startupTrace();
        try {
            lease.beginConnection(200);
            assertFalse(lease.isActiveVideo(old));
            assertTrue(lease.isActiveVideo(lease.startupTrace()));
        } finally {
            lease.end();
        }
        assertFalse(lease.isActiveVideo(lease.startupTrace()));
    }

    @Test @Config(shadows=ShadowMoonBridge.class)
    public void localDisconnectWinsAgainstLateHostEnd() throws Exception {
        Game game = game(mock(NvConnection.class));
        HubSessionLease lease = streaming(game, "remote");
        try {
            lease.userExit();
            game.connectionTerminated(MoonBridge.ML_ERROR_GRACEFUL_TERMINATION);
            assertTrue(Game.awaitHubConnectionStop(2000));
            assertEquals("user", new JSONObject(pendingEnd(game)).getString("exitReason"));
            assertEquals(0, ShadowToast.shownToastCount());
        } finally {
            lease.end();
        }
    }

    @Test @Config(shadows=ShadowMoonBridge.class)
    public void alreadyFinishingActivityIgnoresHostEndNotice() throws Exception {
        Game game = game(mock(NvConnection.class));
        HubSessionLease lease = streaming(game, "remote");
        try {
            game.finish();
            game.connectionTerminated(MoonBridge.ML_ERROR_GRACEFUL_TERMINATION);
            assertTrue(Game.awaitHubConnectionStop(2000));
            assertEquals(0, ShadowToast.shownToastCount());
        } finally {
            lease.end();
        }
    }

    @Test @Config(shadows=ShadowMoonBridge.class)
    public void manualTurnReconfiguresOnlyTheCurrentTabletLease() throws Exception {
        Game game = game(mock(NvConnection.class));
        game.getIntent().putExtra("HubOrientation", 0).putExtra("HubAutoRotate", true);
        HubSessionLease lease = streaming(game, "tablet");
        try {
            var intent = org.mockito.ArgumentCaptor.forClass(Intent.class);
            doNothing().when(game).startActivity(intent.capture());
            game.rotateScreen();
            assertTrue(Game.awaitHubConnectionStop(2000));
            Intent next = intent.getValue();
            assertEquals(90, next.getIntExtra("HubOrientation", -1));
            assertFalse(next.getBooleanExtra("HubAutoRotate", true));
            assertTrue(game.getIntent().getBooleanExtra("HubAutoRotate", false));
            assertTrue(HubSessionLease.active());
            assertNotNull(HubSessionLease.takeReconnect(next));
        } finally {
            lease.end();
        }
    }

    @Test @Config(shadows=ShadowMoonBridge.class)
    public void lateHostEndDuringRotationDoesNotAnnounceADisconnect() throws Exception {
        Game game = game(mock(NvConnection.class));
        HubSessionLease lease = streaming(game, "tablet");
        try {
            Intent next = switchStream(game, HubSessionLease.StopSource.ROTATION);
            game.connectionTerminated(MoonBridge.ML_ERROR_GRACEFUL_TERMINATION);
            assertTrue(Game.awaitHubConnectionStop(2000));
            assertTrue(HubSessionLease.active());
            assertNotNull(HubSessionLease.takeReconnect(next));
            assertEquals(0, ShadowToast.shownToastCount());
        } finally {
            lease.end();
        }
    }

    @Test public void discoveryFailureEndsOnlyTheRemoteStreamBeingResized() throws Exception {
        Game game = game(mock(NvConnection.class));
        HubSessionLease lease = playing(game, "remote");
        try {
            Intent intent = switchStream(game, HubSessionLease.StopSource.RESOLUTION);
            assertTrue(Game.awaitHubConnectionStop(2000));
            assertTrue(HubSessionLease.active());
            try {
                reconnect(game, new CountDownLatch(1)).prepare("remote", 0, "auto", false, "",
                        HubSessionLease.takeReconnect(intent), 1280, 770, 60);
                fail("expected discovery failure");
            } catch (DiscoveryReached expected) {
                assertFalse("abandoned remote heartbeat still active", HubSessionLease.active());
                JSONObject pending = new JSONObject(pendingEnd(game));
                assertEquals("test-playing", pending.getString("leaseId"));
                assertEquals("internal", pending.getString("exitReason"));
            }
        } finally {
            lease.end();
        }
    }

    @Test public void cancelledRotationReleasesTabletOnlyAfterNativeStop() throws Exception {
        CountDownLatch release = new CountDownLatch(1), waiting = new CountDownLatch(1);
        NvConnection connection = mock(NvConnection.class);
        doAnswer(call -> { release.await(); return null; }).when(connection).stop();
        Game game = game(connection);
        HubSessionLease lease = playing(game, "tablet");
        HubSessionCoordinator coordinator = reconnect(game, waiting);
        try {
            Intent intent = switchStream(game, HubSessionLease.StopSource.ROTATION);
            FutureTask<Boolean> result = new FutureTask<>(() -> {
                try { coordinator.prepare("tablet", 0, "auto", true, "", HubSessionLease.takeReconnect(intent), 0, 0, 0); }
                catch (CancellationException expected) { return true; }
                return false;
            });
            new Thread(result).start();
            assertTrue(waiting.await(2, TimeUnit.SECONDS));
            coordinator.cancel();
            assertTrue(result.get(1, TimeUnit.SECONDS));
            assertTrue(HubSessionLease.active());
            release.countDown();
            assertTrue(Game.awaitHubConnectionStop(2000));
            assertFalse("cancelled tablet heartbeat still active", HubSessionLease.active());
            assertEquals("", pendingEnd(game));
        } finally {
            release.countDown();
            assertTrue(Game.awaitHubConnectionStop(2000));
            lease.end();
        }
    }

    @Test public void switchIsClaimedOnceAndLateCancelCannotStopDeliveredVideo() throws Exception {
        Game game = game(mock(NvConnection.class));
        HubSessionLease lease = playing(game, "remote");
        try {
            HubStartupTrace previous = lease.startupTrace();
            Intent intent = switchStream(game, HubSessionLease.StopSource.RESOLUTION);
            assertTrue(Game.awaitHubConnectionStop(2000));
            assertNull(HubSessionLease.takeReconnect(new Intent(intent).putExtra("HubReconnectMode", "tablet")));
            assertNull(HubSessionLease.takeReconnect(new Intent(intent).putExtra("HubRequestId", "another")));
            assertNull(HubSessionLease.takeReconnect(new Intent(intent).putExtra("HubLeaseId", "not-active")));
            assertNull(HubSessionLease.takeReconnect(new Intent(intent).putExtra("HubReconnectTicket", "old")));
            HubSessionLease.Reconnect next = HubSessionLease.takeReconnect(intent);
            assertNotNull(next);
            assertNull(HubSessionLease.takeReconnect(intent));
            assertSame(lease, next.resume("127.0.0.1", 200));
            assertNotSame(previous, lease.startupTrace());
            next.delivered();
            next.abandon();
            assertTrue(HubSessionLease.active());
            assertEquals("", pendingEnd(game));
        } finally {
            lease.end();
        }
    }

    @Test public void abandonedPreparedVideoReleasesTheAttemptedRemoteBackend() throws Exception {
        Game game = game(mock(NvConnection.class));
        HubSessionLease lease = playing(game, "remote");
        try {
            Intent intent = switchStream(game, HubSessionLease.StopSource.RESOLUTION);
            assertTrue(Game.awaitHubConnectionStop(2000));
            HubSessionLease.Reconnect next = HubSessionLease.takeReconnect(intent);
            assertSame(lease, next.resume("127.0.0.1", 200));
            next.abandon();
            assertFalse(HubSessionLease.active());
            String record = pendingEnd(game);
            assertEquals("test-playing", new JSONObject(record).getString("leaseId"));
            next.abandon();
            assertEquals(record, pendingEnd(game));
        } finally {
            lease.end();
        }
    }

    @Test public void staleSwitchCannotReplaceOrEndANewerGeneration() throws Exception {
        Game game = game(mock(NvConnection.class));
        HubSessionLease lease = playing(game, "remote");
        try {
            Intent intent = switchStream(game, HubSessionLease.StopSource.RESOLUTION);
            assertTrue(Game.awaitHubConnectionStop(2000));
            HubSessionLease.Reconnect old = HubSessionLease.takeReconnect(intent);
            lease.beginConnection(300);
            HubStartupTrace current = lease.startupTrace();
            try {
                old.resume("127.0.0.1", 200);
                fail("stale switch resumed");
            } catch (CancellationException expected) {
                old.abandon();
            }
            assertTrue(HubSessionLease.active());
            assertSame(current, lease.startupTrace());
            assertEquals("", pendingEnd(game));
        } finally {
            lease.end();
        }
    }

    @Test public void busyHomeRejectsTheSwitchWithoutLeakingTheLease() throws Exception {
        Game game = game(mock(NvConnection.class));
        try (var controller = Robolectric.buildActivity(HubActivity.class).create()) {
            HubActivity home = controller.get();
            field("busy").setBoolean(home, true);
            HubSessionLease lease = playing(game, "remote");
            try {
                Intent intent = switchStream(game, HubSessionLease.StopSource.RESOLUTION);
                assertTrue(Game.awaitHubConnectionStop(2000));
                home.onNewIntent(intent);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (pendingEnd(game).isEmpty() && System.nanoTime() < deadline) Thread.sleep(10);
                assertFalse(HubSessionLease.active());
                assertEquals("test-playing", new JSONObject(pendingEnd(game)).getString("leaseId"));
            } finally {
                lease.end();
            }
        }
    }

    @Test public void switchTimeoutDefersRemoteReleaseUntilStopReturns() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        NvConnection connection = mock(NvConnection.class);
        doAnswer(call -> { release.await(); return null; }).when(connection).stop();
        Game game = game(connection);
        HubSessionLease lease = playing(game, "remote");
        try {
            Intent intent = switchStream(game, HubSessionLease.StopSource.RESOLUTION);
            try {
                reconnect(game, new CountDownLatch(1)).prepare("remote", 0, "auto", false, "",
                        HubSessionLease.takeReconnect(intent), 1280, 770, 60);
                fail("native stop timeout expected");
            } catch (java.io.IOException expected) {
                assertTrue(expected.getMessage().contains("上次串流"));
            }
            assertTrue(HubSessionLease.active());
            assertEquals("", pendingEnd(game));
            release.countDown();
            assertTrue(Game.awaitHubConnectionStop(2000));
            assertFalse(HubSessionLease.active());
            assertEquals("test-playing", new JSONObject(pendingEnd(game)).getString("leaseId"));
        } finally {
            release.countDown();
            assertTrue(Game.awaitHubConnectionStop(2000));
            lease.end();
        }
    }

    @Test public void reconnectWaitsForRemoteEndBeyondTheNativeStopBudget() throws Exception {
        reconnectWaitsForEnd("remote");
    }

    @Test public void remoteAfterTabletWaitsForTabletEndBeyondTheNativeStopBudget() throws Exception {
        reconnectWaitsForEnd("tablet");
    }

    private void reconnectWaitsForEnd(String previousMode) throws Exception {
        cleanup.countDown();
        Game game = game(mock(NvConnection.class));
        HubSessionLease lease = mock(HubSessionLease.class);
        NvHTTP http = mock(NvHTTP.class);
        when(http.quitApp()).thenReturn(true);
        ReflectionHelpers.setField(game, "httpConn", http);
        ReflectionHelpers.setField(game, "streamHubMode", previousMode);
        ReflectionHelpers.setField(game, "hubSessionLease", lease);
        CountDownLatch ending = new CountDownLatch(1), reply = new CountDownLatch(1);
        doAnswer(call -> { ending.countDown(); reply.await(); return null; }).when(lease).endAfterStream();
        CountDownLatch waiting = new CountDownLatch(1);
        HubSessionCoordinator coordinator = reconnect(game, waiting);
        FutureTask<Boolean> result = new FutureTask<>(() -> {
            try { coordinator.prepare("remote", 0, "auto", false); }
            catch (DiscoveryReached expected) { return !Game.isHubConnectionStopping(); }
            return false;
        });
        try {
            game.finish(); pause(game);
            assertTrue(ending.await(2, TimeUnit.SECONDS));
            new Thread(result).start();
            assertTrue(waiting.await(2, TimeUnit.SECONDS));
            Thread.sleep(5250);
            assertTrue(Game.isHubConnectionStopping());
            assertFalse("reconnect abandoned the outstanding " + previousMode + " end", result.isDone());
            reply.countDown();
            assertTrue(result.get(2, TimeUnit.SECONDS));
            JSONObject phases = new JSONObject(HubSessionDiagnostics.read(game)).getJSONObject("phases");
            assertEquals("remote".equals(previousMode), phases.has("previous-stop-remote"));
            assertEquals("tablet".equals(previousMode), phases.has("previous-stop-tablet"));
            assertTrue(phases.has("previous-stop-complete"));
            assertFalse(phases.has("previous-stop-timeout"));
        } finally {
            reply.countDown();
            assertTrue(Game.awaitHubConnectionStop(2000));
            result.cancel(true);
        }
        verify(http, times("tablet".equals(previousMode) ? 1 : 0)).quitApp();
        verify(lease, times(1)).endAfterStream();
    }

    @Test public void stalledTabletMediaQuitCannotBorrowLeaseEndTime() throws Exception {
        cleanup.countDown();
        Game game = game(mock(NvConnection.class));
        HubSessionLease lease = mock(HubSessionLease.class);
        NvHTTP http = mock(NvHTTP.class);
        CountDownLatch quitting = new CountDownLatch(1), reply = new CountDownLatch(1);
        when(http.quitApp()).thenAnswer(call -> { quitting.countDown(); reply.await(); return true; });
        ReflectionHelpers.setField(game, "httpConn", http);
        ReflectionHelpers.setField(game, "streamHubMode", "tablet");
        ReflectionHelpers.setField(game, "hubSessionLease", lease);
        try {
            game.finish(); pause(game);
            assertTrue(quitting.await(2, TimeUnit.SECONDS));
            assertStopTimeout(game, true);
            verify(lease, never()).endAfterStream();
        } finally {
            reply.countDown();
            assertTrue(Game.awaitHubConnectionStop(2000));
        }
        verify(lease).endAfterStream();
    }

    @Test public void newTabletConnectionCanBeCancelledWhilePreviousEndContinues() throws Exception {
        interruptTabletWait(false);
    }

    @Test public void changingTransportDuringTabletEndPreventsDiscovery() throws Exception {
        interruptTabletWait(true);
    }

    private void interruptTabletWait(boolean changeTransport) throws Exception {
        cleanup.countDown();
        Game game = game(mock(NvConnection.class));
        HubSessionLease lease = mock(HubSessionLease.class);
        ReflectionHelpers.setField(game, "streamHubMode", "tablet");
        ReflectionHelpers.setField(game, "hubSessionLease", lease);
        CountDownLatch waiting = new CountDownLatch(1), reply = new CountDownLatch(1);
        doAnswer(call -> { reply.await(); return null; }).when(lease).endAfterStream();
        HubSessionCoordinator coordinator = new HubSessionCoordinator(game, message -> {
            if (message.equals("正在检查已绑定的电脑…")) fail("stale discovery");
            if (message.equals("正在等电脑确认上次副屏已结束…")) waiting.countDown();
        });
        FutureTask<Boolean> result = new FutureTask<>(() -> {
            try { coordinator.prepare("tablet", 0, "auto", true); }
            catch (CancellationException expected) { return !changeTransport || expected.getMessage().contains("通道"); }
            return false;
        });
        try {
            game.finish(); pause(game);
            new Thread(result).start();
            assertTrue(waiting.await(2, TimeUnit.SECONDS));
            if (changeTransport) new HubStore(game).put("transportRevision", "changed");
            else coordinator.cancel();
            assertTrue(result.get(1, TimeUnit.SECONDS));
            assertTrue(Game.isHubConnectionStopping());
        } finally {
            reply.countDown();
            assertTrue(Game.awaitHubConnectionStop(2000));
            result.cancel(true);
        }
        verify(lease).endAfterStream();
    }

    @Test public void successfulRotationDoesNotQuitOrStartTabletEnd() throws Exception {
        Game game = game(mock(NvConnection.class));
        HubSessionLease lease = playing(game, "tablet");
        NvHTTP http = mock(NvHTTP.class);
        ReflectionHelpers.setField(game, "httpConn", http);
        try {
            Intent intent = switchStream(game, HubSessionLease.StopSource.ROTATION);
            assertTrue(Game.awaitHubConnectionStop(2000));
            verify(http, never()).quitApp();
            assertTrue(HubSessionLease.active());
            HubSessionLease.Reconnect next = HubSessionLease.takeReconnect(intent);
            assertSame(lease, next.resume("127.0.0.1", 200));
            next.delivered();
        } finally {
            lease.end();
        }
    }

    @Test public void cancelReconnectDoesNotCancelThePreviousStop() throws Exception {
        CountDownLatch waiting = new CountDownLatch(1);
        HubSessionCoordinator coordinator = reconnect(game(mock(NvConnection.class)), waiting);
        FutureTask<Boolean> result = new FutureTask<>(() -> {
            try { coordinator.prepare("remote", 0, "auto", false); }
            catch (CancellationException expected) { return true; }
            return false;
        });
        new Thread(result).start();
        try {
            assertTrue(waiting.await(2, TimeUnit.SECONDS));
            coordinator.cancel();
            assertTrue(result.get(1, TimeUnit.SECONDS));
            assertTrue(Game.isHubConnectionStopping());
        } finally {
            result.cancel(true);
        }
    }

    @Test public void stalledNativeStopKeepsItsOwnTimeout() throws Exception {
        assertStopTimeout(game(mock(NvConnection.class)), false);
    }

    private void assertStopTimeout(Game game, boolean quitting) throws Exception {
        HubSessionCoordinator coordinator = reconnect(game, new CountDownLatch(1));
        long start = System.nanoTime();
        try {
            coordinator.prepare("remote", 0, "auto", false);
            fail("native stop did not block discovery");
        } catch (java.io.IOException expected) {
            assertTrue(expected.getMessage().contains("上次串流"));
        }
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue("native wait ms=" + elapsed, elapsed >= 5000 && elapsed < 7500);
        JSONObject phases = new JSONObject(HubSessionDiagnostics.read(game)).getJSONObject("phases");
        assertTrue(phases.has("previous-stop-timeout"));
        assertEquals(quitting, phases.has("previous-stop-quit"));
        assertFalse(phases.has("previous-stop-remote"));
        assertFalse(phases.has("previous-stop-tablet"));
        assertTrue(Game.isHubConnectionStopping());
    }

    @Test public void bindingChangeWhileWaitingCannotProceedToDiscovery() throws Exception {
        Game game = game(mock(NvConnection.class));
        HubSessionCoordinator coordinator = new HubSessionCoordinator(game, message -> {
            if (message.equals("正在检查已绑定的电脑…")) fail("stale discovery");
            new HubStore(game).put("bindingRevision", "changed");
            cleanup.countDown();
        });
        try {
            coordinator.prepare("remote", 0, "auto", false);
            fail("binding change ignored");
        } catch (CancellationException expected) {
            assertTrue(expected.getMessage().contains("绑定"));
        }
    }

    @Test public void rotationFinishKeepsItsExistingReconnectPath() throws Exception {
        cleanup.countDown();
        NvConnection connection = mock(NvConnection.class);
        Game game = game(connection);
        ReflectionHelpers.setField(game, "hubReconnect", mock(HubSessionLease.Reconnect.class));
        game.finish(); pause(game);
        assertFalse(Game.isHubConnectionStopping());
        assertFalse(ReflectionHelpers.getField(game, "connectionStopRequested"));
        verify(connection, never()).stop();
    }
}
