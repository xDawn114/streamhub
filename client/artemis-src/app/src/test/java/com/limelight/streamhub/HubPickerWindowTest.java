package com.limelight.streamhub;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Intent;
import android.os.Looper;
import android.provider.MediaStore;
import android.view.Surface;
import android.view.SurfaceHolder;
import com.limelight.Game;
import com.limelight.binding.input.capture.InputCaptureProvider;
import com.limelight.binding.video.MediaCodecDecoderRenderer;
import com.limelight.nvstream.NvConnection;
import com.limelight.preferences.PreferenceConfiguration;
import com.limelight.shadows.ShadowMoonBridge;
import com.limelight.ui.StreamView;
import com.limelight.utils.PanZoomHandler;
import java.time.Duration;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;
import org.robolectric.shadows.ShadowSystemClock;
import org.robolectric.shadows.ShadowToast;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.robolectric.Shadows.shadowOf;
import static org.robolectric.util.ReflectionHelpers.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE, application = android.app.Application.class)
public class HubPickerWindowTest {
    static class Fixture implements AutoCloseable {
        final org.robolectric.android.controller.ActivityController<Activity> controller = Robolectric.buildActivity(Activity.class).setup();
        final Activity activity = controller.get();
        final KeyguardManager keyguard = activity.getSystemService(KeyguardManager.class);
        int changes, stops;
        final HubPickerWindow picker = new HubPickerWindow(activity, () -> changes++, () -> stops++);
        boolean launch() { return picker.launch(new Intent(Intent.ACTION_OPEN_DOCUMENT), 45, () -> true); }
        String notice() { return HubPickerWindow.consumeStopNotice(activity, new HubStore(activity)); }
        @Override public void close() { picker.close(); controller.close(); }
    }

    private static class Stream {
        final Game game = spy(Robolectric.buildActivity(Game.class, new Intent().putExtra("HubManaged", true)).get());
        final NvConnection connection = mock(NvConnection.class);
        final HubSessionLease lease = mock(HubSessionLease.class);
        final HubStartupTrace trace = mock(HubStartupTrace.class);
        final HubQuickTransfer transfer = mock(HubQuickTransfer.class);
        final MediaCodecDecoderRenderer decoder = mock(MediaCodecDecoderRenderer.class);
        final SurfaceHolder holder = mock(SurfaceHolder.class);
        final Surface replacement = mock(Surface.class);
        final HubPickerWindow picker;

        Stream(String action) {
            this(action, () -> fail("expired"));
        }

        Stream(String action, Runnable stop) {
            picker = new HubPickerWindow(game, () -> {}, stop);
            // Attach the host without starting native media or a heartbeat worker.
            androidx.savedstate.SavedStateRegistryController state = getField(game, "mSavedStateRegistryController");
            state.performRestore(null);
            androidx.fragment.app.FragmentController fragments = getField(game, "mFragments");
            fragments.attachHost(null);
            doNothing().when(game).updatePipAutoEnter();
            doNothing().when(game).startActivityForResult(any(Intent.class), anyInt());
            when(trace.acceptsMedia()).thenReturn(true);
            when(lease.isActiveVideo(trace)).thenReturn(true);
            when(connection.isInputEnabled()).thenReturn(true);
            StreamView view = mock(StreamView.class);
            when(view.getHolder()).thenReturn(holder);
            when(holder.getSurface()).thenReturn(mock(Surface.class));
            when(replacement.isValid()).thenReturn(true);
            when(decoder.suspendPickerOutput()).thenReturn(true);
            when(decoder.resumePickerOutput(replacement)).thenReturn(true);
            setField(game, "conn", connection);
            setField(game, "connected", true);
            setField(game, "attemptedConnection", true);
            setField(game, "prefConfig", new PreferenceConfiguration());
            setField(game, "hubSessionLease", lease);
            setField(game, "hubStartupTrace", trace);
            setField(game, "hubShortcutForeground", true);
            setField(game, "inputCaptureProvider", mock(InputCaptureProvider.class));
            setField(game, "hubPicker", picker);
            setField(game, "hubTransfer", transfer);
            setField(game, "decoderRenderer", decoder);
            setField(game, "panZoomHandler", mock(PanZoomHandler.class));
            setField(game, "streamView", view);
            setField(game, "surfaceCreated", true);
            assertTrue(callInstanceMethod(game, "launchPicker", ClassParameter.from(Intent.class, new Intent(action)),
                    ClassParameter.from(int.class, 45)));
            callInstanceMethod(game, "onPause");
            verify(transfer).onRemoteFocusLost();
            verify(decoder, never()).suspendPickerOutput();
        }

        void result(int status) {
            Intent data = status == Activity.RESULT_OK ? new Intent() : null;
            callInstanceMethod(game, "onActivityResult", ClassParameter.from(int.class, 45),
                    ClassParameter.from(int.class, status), ClassParameter.from(Intent.class, data));
            verify(transfer).result(45, status, data);
            assertFalse(picker.pending());
            assertFalse(picker.retain());
            callInstanceMethod(game, "onResume");
        }

        void replaceSurface() {
            when(holder.getSurface()).thenReturn(replacement);
            game.surfaceCreated(holder);
            game.surfaceChanged(holder, 1, 1280, 720);
        }

        void assertRestored() {
            verify(trace, never()).awaitPickerFrame(any());
            game.onWindowFocusChanged(true);
            verify(trace).awaitPickerFrame(any());
            verify(trace).event("picker-return");
            assertFalse(picker.retainOnSurfaceLoss());
            verify(decoder).suspendPickerOutput();
            verify(decoder).resumePickerOutput(replacement);
            verify(decoder, never()).prepareForStop();
            verify(connection, never()).stop();
            verify(connection, never()).start(any(), any(), any());
            verify(lease, times(2)).isActiveVideo(trace);
            verifyNoMoreInteractions(lease);
            assertSame(connection, getField(game, "conn"));
            assertSame(lease, getField(game, "hubSessionLease"));
            assertTrue(getField(game, "connected"));
            assertFalse(game.isFinishing());
        }
    }

    @Test @Config(sdk = {34, 35}, shadows = ShadowMoonBridge.class)
    public void retiringVideoAfterPickerReturnBlocksFurtherFileActionsBeforeNativeStop() {
        Stream s = new Stream(Intent.ACTION_OPEN_DOCUMENT);
        s.result(Activity.RESULT_OK);
        assertTrue(callInstanceMethod(s.game, "canTransfer"));
        when(s.lease.isActiveVideo(s.trace)).thenReturn(false);
        assertFalse(callInstanceMethod(s.game, "canTransfer"));
        verify(s.connection, never()).stop();
    }

    @Test @Config(sdk = {34, 35}, shadows = ShadowMoonBridge.class)
    public void oldPickerResultCannotTransferAfterMediaOrLeaseChanges() {
        for (int change = 0; change < 3; change++) {
            Stream s = new Stream(Intent.ACTION_OPEN_DOCUMENT);
            if (change == 0) s.game.conn = mock(NvConnection.class);
            else if (change == 1) setField(s.game, "hubSessionLease", mock(HubSessionLease.class));
            else when(s.lease.isActiveVideo(s.trace)).thenReturn(false);
            callInstanceMethod(s.game, "onActivityResult", ClassParameter.from(int.class, 45),
                    ClassParameter.from(int.class, Activity.RESULT_OK), ClassParameter.from(Intent.class, new Intent()));
            verify(s.transfer).result(45, Activity.RESULT_CANCELED, null);
            verifyNoMoreInteractions(s.transfer);
            verify(s.trace, never()).event("picker-return");
            verify(s.trace, never()).awaitPickerFrame(any());
        }
    }

    @Test @Config(sdk = {34, 35}, shadows = ShadowMoonBridge.class)
    public void cameraCancelBeforeLateSurfaceLossKeepsOriginalStream() {
        Stream s = new Stream(MediaStore.ACTION_IMAGE_CAPTURE);
        callInstanceMethod(s.game, "onStop");
        callInstanceMethod(s.game, "onStart");
        s.result(Activity.RESULT_CANCELED);
        s.game.surfaceDestroyed(s.holder);
        s.replaceSurface();
        s.assertRestored();
    }

    @Test @Config(sdk = {34, 35}, shadows = ShadowMoonBridge.class)
    public void newPauseBeforeFocusEndsReturnWithoutSwitchingAttachedOutput() {
        Stream s = new Stream(Intent.ACTION_OPEN_DOCUMENT);
        s.result(Activity.RESULT_OK);
        assertTrue(s.picker.retainOnSurfaceLoss());
        callInstanceMethod(s.game, "onPause");
        assertFalse(s.picker.retainOnSurfaceLoss());
        s.game.onWindowFocusChanged(true);
        verify(s.trace, never()).awaitPickerFrame(any());
        verifyNoInteractions(s.decoder);
        verify(s.lease, times(2)).isActiveVideo(s.trace);
        verifyNoMoreInteractions(s.lease);
    }

    @Test @Config(sdk = {34, 35}, shadows = ShadowMoonBridge.class)
    public void stoppedBeforeSurfaceLossWaitsForReplacementAfterSelection() {
        Stream s = new Stream(Intent.ACTION_OPEN_DOCUMENT);
        callInstanceMethod(s.game, "onStop");
        s.game.surfaceDestroyed(s.holder);
        callInstanceMethod(s.game, "onStart");
        s.result(Activity.RESULT_OK);
        verify(s.decoder, never()).resumePickerOutput(any());
        s.replaceSurface();
        s.assertRestored();
    }

    @Test @Config(sdk = {34, 35}, shadows = ShadowMoonBridge.class)
    public void surfaceLostBeforeStopAndRecreatedBeforeCancelWaitsForResult() {
        Stream s = new Stream(Intent.ACTION_OPEN_DOCUMENT);
        s.game.surfaceDestroyed(s.holder);
        callInstanceMethod(s.game, "onStop");
        callInstanceMethod(s.game, "onStart");
        s.replaceSurface();
        verify(s.decoder, never()).resumePickerOutput(any());
        s.result(Activity.RESULT_CANCELED);
        s.assertRestored();
    }

    @Test @Config(sdk = {28, 33}, shadows = ShadowMoonBridge.class)
    public void visibleStreamBehindPartialPickerNeverSwitchesDecoderOutput() {
        Stream s = new Stream(Intent.ACTION_OPEN_DOCUMENT);
        s.result(Activity.RESULT_OK);
        s.game.onWindowFocusChanged(true);
        verifyNoInteractions(s.decoder);
        verify(s.trace).awaitPickerFrame(any());
        verify(s.connection, never()).stop();
        assertFalse(s.game.isFinishing());
    }

    @Test @Config(sdk = {28, 34}, shadows = ShadowMoonBridge.class)
    public void invalidReturningSurfaceWaitsForValidChangeOnOriginalStream() {
        Stream s = new Stream(Intent.ACTION_OPEN_DOCUMENT);
        s.game.surfaceDestroyed(s.holder);
        when(s.replacement.isValid()).thenReturn(false);
        when(s.decoder.resumePickerOutput(s.replacement)).thenAnswer(i -> s.replacement.isValid());
        s.replaceSurface();
        s.result(Activity.RESULT_OK);
        verify(s.decoder, never()).resumePickerOutput(any());
        assertFalse(s.game.isFinishing());
        when(s.replacement.isValid()).thenReturn(true);
        s.game.surfaceChanged(s.holder, 1, 1280, 720);
        s.assertRestored();
    }

    @Test @Config(sdk = 34, shadows = ShadowMoonBridge.class)
    public void regainedFocusBeforeNewFrameDoesNotAuthorizeDesktopDelivery() {
        Stream s = new Stream(Intent.ACTION_OPEN_DOCUMENT);
        s.result(Activity.RESULT_OK);
        doReturn(true).when(s.game).hasWindowFocus();
        assertFalse(callInstanceMethod(s.game, "canPasteFromRemote"));
        s.game.onWindowFocusChanged(true);
        verify(s.trace).awaitPickerFrame(any());
        assertFalse(callInstanceMethod(s.game, "canPasteFromRemote"));
        java.util.function.BooleanSupplier stream = getField(s.game, "pickerStream");
        java.util.function.BooleanSupplier stale = () -> true;
        callInstanceMethod(s.game, "finishPickerFrame", ClassParameter.from(java.util.function.BooleanSupplier.class, stale));
        assertFalse(callInstanceMethod(s.game, "canPasteFromRemote"));
        callInstanceMethod(s.game, "finishPickerFrame", ClassParameter.from(java.util.function.BooleanSupplier.class, stream));
        assertTrue(callInstanceMethod(s.game, "canPasteFromRemote"));
        verify(s.connection, never()).stop();
    }

    @Test public void lateFramesCannotClaimFirstPictureOrCompletePickerReturn() {
        var renderer = mock(MediaCodecDecoderRenderer.class, CALLS_REAL_METHODS);
        var codec = mock(android.media.MediaCodec.class);
        var first = mock(Runnable.class);
        var timeline = mock(MediaCodecDecoderRenderer.DecoderTimelineListener.class);
        setField(renderer, "videoDecoder", codec);
        setField(renderer, "firstFrameRendered", new java.util.concurrent.atomic.AtomicBoolean());
        renderer.setFirstFrameRenderedListener(first);
        renderer.setDecoderTimelineListener(timeline);
        callInstanceMethod(renderer, "listenForRenderedFrames");
        // Restarting the same codec leaves its old callback queued on the main looper.
        callInstanceMethod(renderer, "listenForRenderedFrames");
        var listener = org.mockito.ArgumentCaptor.forClass(android.media.MediaCodec.OnFrameRenderedListener.class);
        verify(codec, times(2)).setOnFrameRenderedListener(listener.capture(), any());
        var current = listener.getValue();
        listener.getAllValues().get(0).onFrameRendered(codec, 1L, 100L);
        current.onFrameRendered(mock(android.media.MediaCodec.class), 1L, 200L);
        setField(renderer, "pickerOutput", mock(Surface.class));
        current.onFrameRendered(codec, 1L, 300L);
        setField(renderer, "pickerOutput", null);
        verifyNoInteractions(first, timeline);
        current.onFrameRendered(codec, 1L, 400L);
        current.onFrameRendered(codec, 1L, 500L);
        verify(first, times(1)).run();
        verify(timeline).frameRendered(400L);
        verify(timeline).frameRendered(500L);
        setField(renderer, "stopping", true);
        current.onFrameRendered(codec, 1L, 600L);
        verifyNoMoreInteractions(first, timeline);
    }

    @Test public void rejectedSurfaceSwitchReconfiguresOnlyDecoderOnLatestSurface() {
        verifyReconfiguration(false);
    }

    @Test public void resetAfterFailedRestartRebindsFrameListenerToMainLooper() {
        verifyReconfiguration(true);
    }

    private void verifyReconfiguration(boolean reset) {
        var renderer = mock(MediaCodecDecoderRenderer.class, CALLS_REAL_METHODS);
        var codec = mock(android.media.MediaCodec.class);
        var format = android.media.MediaFormat.createVideoFormat("video/avc", 1280, 720);
        var recovery = new java.util.concurrent.atomic.AtomicInteger();
        setField(renderer, "codecRecoveryMonitor", new Object());
        setField(renderer, "codecRecoveryType", recovery);
        setField(renderer, "videoDecoder", codec);
        var timeline = mock(MediaCodecDecoderRenderer.DecoderTimelineListener.class);
        renderer.setDecoderTimelineListener(timeline);
        if (reset) doThrow(new IllegalStateException()).when(codec).stop();
        setField(renderer, "configuredFormat", format);
        setField(renderer, "outputBufferQueue", new java.util.concurrent.LinkedBlockingQueue<Integer>());
        for (String name : new String[]{"vpsBuffers", "spsBuffers", "ppsBuffers"})
            setField(renderer, name, new java.util.ArrayList<byte[]>());
        Surface target = mock(Surface.class);
        when(target.isValid()).thenReturn(true);
        doThrow(new IllegalArgumentException()).when(codec).setOutputSurface(target);
        assertTrue(renderer.suspendPickerOutput());
        assertTrue(renderer.resumePickerOutput(target));
        assertSame(target, getField(renderer, "renderTarget"));
        assertNotEquals(0, recovery.get());
        // A second trip may finish before the codec threads meet at their recovery barrier.
        Surface latest = mock(Surface.class);
        when(latest.isValid()).thenReturn(true);
        assertTrue(renderer.suspendPickerOutput());
        assertTrue(renderer.resumePickerOutput(latest));
        assertTrue(callInstanceMethod(renderer, "doCodecRecoveryIfRequired", ClassParameter.from(int.class, 1 | 2)));
        verify(codec).stop();
        verify(codec, times(reset ? 1 : 0)).reset();
        verify(codec).configure(format, latest, null, 0);
        verify(codec).start();
        var listener = org.mockito.ArgumentCaptor.forClass(android.media.MediaCodec.OnFrameRenderedListener.class);
        verify(codec).setOnFrameRenderedListener(listener.capture(), argThat(h -> h != null && h.getLooper() == Looper.getMainLooper()));
        listener.getValue().onFrameRendered(codec, 1L, 456L);
        verify(timeline).frameRendered(456L);
        verify(codec, never()).release();
        assertNull(getField(renderer, "pickerOutput"));
        assertEquals(0, recovery.get());
        assertFalse(getField(renderer, "stopping"));
    }

    @Test public void onlyMatchingResultEndsTemporaryHoldIncludingCancel() {
        try (var f = new Fixture()) {
            assertFalse(f.picker.retain());
            assertTrue(f.launch());
            assertFalse(f.launch());
            f.controller.pause().stop();
            assertTrue(f.picker.retain());
            assertFalse(f.picker.complete(52));
            assertTrue(f.picker.pending());
            f.controller.restart().start();
            assertTrue(f.picker.complete(45));
            assertFalse(f.picker.complete(45));
            assertFalse(f.picker.retain());
            assertEquals(2, f.changes);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(HubPickerWindow.LIMIT_MS + 10));
            assertEquals(0, f.stops);
            assertEquals(0, ShadowToast.shownToastCount());
            assertNull(f.notice());
        }
    }

    @Test @Config(sdk = {28, 34, 35})
    public void screenOffStopsOnceAndRejectsStaleResult() {
        try (var f = new Fixture()) {
            assertTrue(f.launch());
            f.controller.pause().stop();
            f.activity.sendBroadcast(new Intent(Intent.ACTION_SCREEN_OFF));
            shadowOf(Looper.getMainLooper()).idle();
            assertEquals(1, f.stops);
            assertFalse(f.picker.complete(45));
            assertFalse(f.picker.retain());
            assertFalse(f.picker.retainOnSurfaceLoss());
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(5));
            assertEquals(1, f.stops);
            assertEquals(0, ShadowToast.shownToastCount());
            shadowOf(f.keyguard).setIsDeviceLocked(true);
            assertNull(f.notice());
            shadowOf(f.keyguard).setIsDeviceLocked(false);
            String message = f.notice();
            assertTrue(message.contains("锁定"));
            assertFalse(message.contains("超时"));
            assertNull(f.notice());
        }
    }

    @Test public void lockedOrFinishedActivitiesCannotRetainVideo() {
        try (var f = new Fixture()) {
            shadowOf(f.keyguard).setIsDeviceLocked(true);
            assertFalse(f.launch());
            shadowOf(f.keyguard).setIsDeviceLocked(false);
            assertTrue(f.launch());
            f.activity.finish();
            assertFalse(f.picker.retain());
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(5));
            assertEquals(0, ShadowToast.shownToastCount());
            assertNull(f.notice());
        }
    }

    @Test public void lockedResultAtDeadlineIsNotReportedAsTimeout() {
        try (var f = new Fixture()) {
            assertTrue(f.launch());
            shadowOf(f.keyguard).setIsDeviceLocked(true);
            ShadowSystemClock.advanceBy(Duration.ofMinutes(5));
            assertFalse(f.picker.complete(45));
            assertEquals(1, f.stops);
            shadowOf(f.keyguard).setIsDeviceLocked(false);
            assertTrue(f.notice().contains("锁定"));
        }
    }

    @Test @Config(sdk = 34, shadows = ShadowMoonBridge.class)
    public void latePhotoResultBeforeTimerDispatchNeverReachesUpload() {
        Runnable stop = mock(Runnable.class);
        Stream s = new Stream(MediaStore.ACTION_PICK_IMAGES, stop);
        ShadowSystemClock.advanceBy(Duration.ofMinutes(5));
        Intent photo = new Intent().setData(android.net.Uri.parse("content://picker/late"));
        callInstanceMethod(s.game, "onActivityResult", ClassParameter.from(int.class, 45),
                ClassParameter.from(int.class, Activity.RESULT_OK), ClassParameter.from(Intent.class, photo));
        shadowOf(Looper.getMainLooper()).idle();
        verify(stop).run();
        verifyNoMoreInteractions(s.transfer);
        verify(s.trace, never()).event("picker-return");
        verify(s.connection, never()).start(any(), any(), any());
        assertEquals(0, ShadowToast.shownToastCount());
        assertTrue(HubPickerWindow.consumeStopNotice(s.game, new HubStore(s.game)).contains("超时"));
    }

    @Test @Config(sdk = 34, shadows = ShadowMoonBridge.class)
    public void interruptedStreamDoesNotReportPickerTimeout() {
        Stream s = new Stream(Intent.ACTION_OPEN_DOCUMENT, () -> {});
        setField(s.game, "connectionStopRequested", true);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(5));
        assertEquals(0, ShadowToast.shownToastCount());
        assertNull(HubPickerWindow.consumeStopNotice(s.game, new HubStore(s.game)));
        assertFalse(s.picker.complete(45));
    }

    @Test public void completionAfterWarningCancelsTheOldDeadline() {
        try (var f = new Fixture()) {
            assertTrue(f.launch());
            var main = shadowOf(Looper.getMainLooper());
            main.idleFor(Duration.ofSeconds(290));
            assertTrue(f.picker.complete(45));
            main.idleFor(Duration.ofSeconds(20));
            assertEquals(1, ShadowToast.shownToastCount());
            assertEquals(0, f.stops);
            assertNull(f.notice());
        }
    }

    @Test public void warnsOnceInLastThirtySecondsWithoutExtendingHold() {
        try (var f = new Fixture()) {
            assertTrue(f.launch());
            f.controller.pause().stop();
            var main = shadowOf(Looper.getMainLooper());
            main.idleFor(Duration.ofSeconds(269));
            assertEquals(0, ShadowToast.shownToastCount());
            main.idleFor(Duration.ofSeconds(1));
            assertEquals(1, ShadowToast.shownToastCount());
            assertTrue(ShadowToast.getTextOfLatestToast().contains("30 秒"));
            assertTrue(ShadowToast.getTextOfLatestToast().contains("5 分钟"));
            assertTrue(ShadowToast.getTextOfLatestToast().contains("断开"));
            main.idleFor(Duration.ofMillis(29_999));
            assertEquals(1, ShadowToast.shownToastCount());
            assertTrue(f.picker.retain());
            main.idleFor(Duration.ofMillis(1));
            assertFalse(f.picker.pending());
            assertEquals(1, f.stops);
            assertFalse(f.picker.complete(45));
            assertTrue(f.notice().contains("超时"));
            assertNull(f.notice());
        }
    }

    @Test @Config(sdk = 34)
    public void timeoutExplanationWaitsForVisibleHubAndIsShownOnlyOnce() {
        try (var f = new Fixture()) {
            assertTrue(f.launch());
            assertEquals(Intent.ACTION_OPEN_DOCUMENT, shadowOf(f.activity).getNextStartedActivity().getAction());
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(5));
            assertFalse(f.picker.complete(45));
            assertEquals(1, f.stops);
        }
        // Create only: don't start the device page's network and update workers.
        try (var controller = Robolectric.buildActivity(HubActivity.class).create()) {
            HubActivity hub = controller.get();
            hub.onWindowFocusChanged(true);
            setField(hub, "foreground", true);
            hub.onWindowFocusChanged(false);
            assertNull(ShadowAlertDialog.getLatestAlertDialog());
            hub.onWindowFocusChanged(true);
            var dialog = ShadowAlertDialog.getLatestAlertDialog();
            assertNotNull(dialog);
            assertTrue(dialog.isShowing());
            assertTrue(shadowOf(dialog).getTitle().toString().contains("断开"));
            String message = shadowOf(dialog).getMessage().toString();
            assertTrue(message.contains("5 分钟"));
            assertTrue(message.contains("超时"));
            assertTrue(message.contains("未提交"));
            dialog.dismiss();
            hub.onWindowFocusChanged(true);
            assertFalse(ShadowAlertDialog.getLatestAlertDialog().isShowing());
            assertNull(shadowOf(hub).getNextStartedActivity());
        }
    }
}
