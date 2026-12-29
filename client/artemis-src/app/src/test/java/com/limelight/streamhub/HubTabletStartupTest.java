package com.limelight.streamhub;

import android.app.Application;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.view.PixelCopy;
import android.view.Surface;
import android.view.SurfaceView;
import android.widget.FrameLayout;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.LooperMode;
import java.util.concurrent.TimeUnit;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk=28, manifest=Config.NONE, application=Application.class,
        shadows={HubTabletStartupTest.Copy.class,HubTabletStartupTest.Valid.class})
public class HubTabletStartupTest {
    @Implements(Surface.class)
    public static class Valid {
        @Implementation protected boolean isValid() { return true; }
    }

    @Implements(PixelCopy.class)
    public static class Copy {
        static int reads, pixel, result;
        static boolean stalled;
        static PixelCopy.OnPixelCopyFinishedListener listener;

        @Implementation protected static void request(SurfaceView source, Bitmap bitmap,
                PixelCopy.OnPixelCopyFinishedListener callback, Handler handler) {
            reads++;
            listener = callback;
            bitmap.eraseColor(Color.BLACK);
            bitmap.setPixel(31, 23, pixel);
            if (!stalled) handler.post(() -> callback.onPixelCopyFinished(result));
        }
    }

    private FrameLayout parent;
    private SurfaceView video;
    private HubStartupTrace startup;
    @Before public void setup() {
        parent = new FrameLayout(RuntimeEnvironment.getApplication());
        video = new SurfaceView(parent.getContext()) {
            private final android.view.SurfaceHolder holder = new org.robolectric.shadows.ShadowSurfaceView.FakeSurfaceHolder() {
                private final Surface surface = org.robolectric.util.ReflectionHelpers.callConstructor(Surface.class);
                @Override public Surface getSurface() { return surface; }
            };
            @Override public android.view.SurfaceHolder getHolder() { return holder; }
        };
        parent.addView(video);
        HubSessionDiagnostics.begin(parent.getContext(), "tablet", "lan");
        startup = new HubStartupTrace(parent.getContext(), android.os.SystemClock.elapsedRealtime() - 2199);
        startup.firstFrame();
        Copy.reads = 0;
        Copy.pixel = Color.BLACK;
        Copy.result = PixelCopy.SUCCESS;
        Copy.stalled = false;
    }

    private void advance(long ms) {
        shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS);
    }

    private org.json.JSONObject events() throws Exception {
        return new org.json.JSONObject(HubSessionDiagnostics.read(parent.getContext())).getJSONObject("mediaEventsMs");
    }

    @Test public void disconnectRejectsInFlightCopyAndCancelsTimeout() {
        Copy.stalled = true;
        new HubTabletStartup(parent, video, startup);
        startup.terminated(-1, 500, 1);
        String ended = HubSessionDiagnostics.read(parent.getContext());
        Copy.listener.onPixelCopyFinished(PixelCopy.SUCCESS);
        assertEquals(1, parent.getChildCount());
        advance(3500);
        assertEquals(1, Copy.reads);
        assertEquals(ended, HubSessionDiagnostics.read(parent.getContext()));
    }

    @Test public void disconnectClearsBlankHintBeforeRetry() {
        new HubTabletStartup(parent, video, startup);
        advance(1);
        assertEquals(2, parent.getChildCount());
        startup.terminated(-1, 500, 1);
        String ended = HubSessionDiagnostics.read(parent.getContext());
        Copy.pixel = Color.RED;
        advance(3500);
        assertEquals(1, parent.getChildCount());
        assertEquals(1, Copy.reads);
        assertEquals(ended, HubSessionDiagnostics.read(parent.getContext()));
    }

    @Test public void newVideoDoesNotInheritOldPixelCopy() throws Exception {
        Copy.stalled = true;
        new HubTabletStartup(parent, video, startup);
        HubSessionDiagnostics.begin(parent.getContext(), "tablet", "lan");
        Copy.listener.onPixelCopyFinished(PixelCopy.SUCCESS);
        assertEquals(1, parent.getChildCount());
        advance(3500);
        assertEquals(1, Copy.reads);
        assertEquals(0, events().length());
    }

    @Test public void replacementBeforeRetryClearsOldHintWithoutReadingNewSurface() throws Exception {
        new HubTabletStartup(parent, video, startup);
        advance(1);
        assertEquals(2, parent.getChildCount());
        HubSessionDiagnostics.begin(parent.getContext(), "tablet", "lan");
        advance(120);
        assertEquals(1, parent.getChildCount());
        assertEquals(1, Copy.reads);
        assertEquals(0, events().length());
    }

    @Test public void visibleFrameNeedsNoHintOrMoreCopies() throws Exception {
        Copy.pixel = Color.RED;
        new HubTabletStartup(parent, video, startup);
        advance(3500);
        assertEquals(1, Copy.reads);
        assertFalse(events().has("tablet-blank"));
        assertEquals(2199, events().getLong("tablet-content"));
        assertEquals(1, parent.getChildCount());
    }

    @Test public void darkStartKeepsInputAndDropsHintOnContent() throws Exception {
        new HubTabletStartup(parent, video, startup);
        advance(1);
        assertEquals(2, parent.getChildCount());
        assertFalse(parent.getChildAt(1).isClickable());
        assertFalse(parent.getChildAt(1).isFocusable());
        Copy.pixel = Color.BLUE;
        advance(160);
        assertEquals(1, parent.getChildCount());
        assertSame(video,parent.getChildAt(0));
        advance(3100);
        assertEquals(2, Copy.reads);
        assertEquals(2199, events().getLong("tablet-blank"));
        assertEquals(2319, events().getLong("tablet-content"));
        assertFalse(events().has("tablet-timeout"));
    }

    @Test public void pureBlackDesktopDoesNotCauseInfiniteWait() throws Exception {
        new HubTabletStartup(parent, video, startup);
        advance(2999);
        assertEquals(2,parent.getChildCount());
        advance(1);
        assertEquals(1,parent.getChildCount());
        int stopped = Copy.reads;
        advance(2000);
        assertEquals(stopped,Copy.reads);
        assertEquals(5199, events().getLong("tablet-timeout"));
        assertFalse(events().has("tablet-content"));
        assertTrue(HubSessionDiagnostics.detail(parent.getContext()).contains("可拖入窗口确认"));
    }

    @Test public void noSamplesAreNotADarkDesktop() throws Exception {
        Copy.result = PixelCopy.ERROR_SOURCE_NO_DATA;
        new HubTabletStartup(parent, video, startup);
        advance(3000);
        assertEquals(1, parent.getChildCount());
        assertFalse(events().has("tablet-blank"));
        assertFalse(events().has("tablet-content"));
        String detail = HubSessionDiagnostics.detail(parent.getContext());
        assertTrue(detail.contains("副屏画面采样超时"));
        assertFalse(detail.contains("可拖入窗口确认"));
    }

    @Test public void noDataRetriesWithoutAnIncorrectHint() throws Exception {
        Copy.result = PixelCopy.ERROR_SOURCE_NO_DATA;
        new HubTabletStartup(parent, video, startup);
        advance(1);
        assertEquals(1,parent.getChildCount());
        Copy.result = PixelCopy.SUCCESS;
        advance(120);
        assertEquals(2,parent.getChildCount());
        Copy.result = PixelCopy.ERROR_SOURCE_INVALID;
        advance(120);
        assertTrue(events().has("tablet-unavailable"));
        assertFalse(events().has("tablet-content"));
        assertEquals(1,parent.getChildCount());
    }

    @Test public void lateCopyAfterCloseCannotReattach() {
        Copy.stalled = true;
        HubTabletStartup probe = new HubTabletStartup(parent, video, startup);
        probe.close();
        Copy.listener.onPixelCopyFinished(PixelCopy.SUCCESS);
        advance(3500);
        assertEquals(1,Copy.reads);
        assertEquals(1,parent.getChildCount());
    }
}
