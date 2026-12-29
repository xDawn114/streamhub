package com.limelight.streamhub;

import static android.view.MotionEvent.*;
import static com.limelight.nvstream.input.MouseButtonPacket.BUTTON_LEFT;
import static com.limelight.nvstream.input.MouseButtonPacket.BUTTON_RIGHT;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.robolectric.Shadows.shadowOf;
import static org.robolectric.util.ReflectionHelpers.callInstanceMethod;
import static org.robolectric.util.ReflectionHelpers.getField;
import static org.robolectric.util.ReflectionHelpers.setField;

import android.app.Activity;
import android.app.Application;
import android.content.Intent;
import android.graphics.Point;
import android.graphics.Rect;
import android.os.Looper;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import com.limelight.Game;
import com.limelight.binding.input.capture.InputCaptureProvider;
import com.limelight.nvstream.NvConnection;
import com.limelight.nvstream.jni.MoonBridge;
import com.limelight.preferences.PreferenceConfiguration;
import com.limelight.ui.StreamView;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, manifest = Config.NONE, application = Application.class, qualifiers = "w400dp-h800dp-port-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
public class HubMouseDispatchTest {
    private static final int SECOND_DOWN = ACTION_POINTER_DOWN | (1 << ACTION_POINTER_INDEX_SHIFT);
    private static final int SECOND_UP = ACTION_POINTER_UP | (1 << ACTION_POINTER_INDEX_SHIFT);
    private final Point surface = new Point(150, 240);
    private final Point moved = new Point(214, 240);
    private final List<String> events = new ArrayList<>();
    private ActivityController<Activity> host;
    private Game game;
    private FrameLayout root;
    private RtInputToolbar toolbar;
    private long downTime;

    @Before public void setUp() {
        // Attach the sibling views without starting Game's streaming session.
        host = Robolectric.buildActivity(Activity.class).setup();
        game = Robolectric.buildActivity(Game.class, new Intent().putExtra("HubManaged", true)).get();
        root = new FrameLayout(host.get());
        root.setMotionEventSplittingEnabled(true);
        View background = new View(game);
        background.setOnTouchListener(game);
        root.addView(background);
        StreamView stream = new StreamView(game);
        root.addView(stream);
        host.get().setContentView(root);
        host.windowFocusChanged(true);

        NvConnection conn = mock(NvConnection.class);
        when(conn.isInputEnabled()).thenReturn(true);
        doAnswer(i -> events.add("down" + i.getArgument(0))).when(conn).sendMouseButtonDown(anyByte());
        doAnswer(i -> events.add("up" + i.getArgument(0))).when(conn).sendMouseButtonUp(anyByte());
        doAnswer(i -> events.add("move")).when(conn).sendMouseMove(anyShort(), anyShort());
        doAnswer(i -> events.add("scroll" + i.getArgument(0))).when(conn).sendMouseHighResScroll(anyShort());
        PreferenceConfiguration prefs = new PreferenceConfiguration();
        prefs.ignoreSynthEvents = false;
        prefs.touchPadSensitivity = prefs.touchPadYSensitity = 100;
        setField(game, "prefConfig", prefs);
        setField(game, "conn", conn);
        setField(game, "connected", true);
        setField(game, "grabbedInput", true);
        setField(game, "rootView", root);
        setField(game, "streamView", stream);
        setField(game, "streamHubMode", "remote");
        setField(game, "inputCaptureProvider", mock(InputCaptureProvider.class));
        setField(game, "hubWarnings", new HubStreamWarnings(game));
        callInstanceMethod(game, "applyMouseMode", ClassParameter.from(int.class, 2));
        toolbar = callInstanceMethod(game, "createHubInputToolbar");
        setField(game, "streamHubInputToolbar", toolbar);
        toolbar.refreshLayout();
        advance(500);
    }

    @After public void tearDown() {
        if (toolbar != null) toolbar.dispose();
        host.close();
    }

    @Test public void pendingTapReleasesBeforeFloatingLeftDragAndNeverDuringIt() {
        expandMouse();
        touch(ACTION_DOWN, surface);
        touch(ACTION_UP, surface);
        advance(100);
        Point left = center("左键");
        touch(ACTION_DOWN, left);
        touch(SECOND_DOWN, left, surface);
        touch(ACTION_MOVE, left, moved);
        advance(300);
        touch(ACTION_MOVE, left, surface);
        touch(SECOND_UP, left, surface);
        touch(ACTION_UP, left);
        advance(300);
        assertDragAfterTap();
    }

    @Test public void compatibilityTapAlsoReleasesBeforeFloatingDrag() {
        callInstanceMethod(game, "applyMouseMode", ClassParameter.from(int.class, 1));
        touch(ACTION_DOWN, surface);
        touch(ACTION_UP, surface);
        advance(50);
        // The panel is trackpad-only; exercise the same input boundary without forcing it visible.
        RtInputToolbar.Callbacks callbacks = getField(toolbar, "callbacks");
        callbacks.mouseButtonState(BUTTON_LEFT, true);
        callbacks.moveHeldMouse(64, 0);
        advance(300);
        callbacks.moveHeldMouse(-64, 0);
        callbacks.mouseButtonState(BUTTON_LEFT, false);
        advance(300);
        assertDragAfterTap();
    }

    @Test public void secondaryDisplayKeepsNativeSwipeInsteadOfDesktopWheel() {
        setField(game, "streamHubMode", "tablet");
        callInstanceMethod(game, "applyMouseMode", ClassParameter.from(int.class, 0));
        NvConnection conn = org.robolectric.util.ReflectionHelpers.getField(game, "conn");
        Point end = new Point(surface.x, surface.y - 64);
        touch(ACTION_DOWN, surface);
        touch(ACTION_MOVE, end);
        touch(ACTION_UP, end);
        for (byte type : new byte[]{MoonBridge.LI_TOUCH_EVENT_DOWN, MoonBridge.LI_TOUCH_EVENT_MOVE,
                MoonBridge.LI_TOUCH_EVENT_UP}) {
            verify(conn).sendTouchEvent(eq(type), eq(3), anyFloat(), anyFloat(), anyFloat(),
                    anyFloat(), anyFloat(), anyShort());
        }
        assertTrue(events.toString(), events.isEmpty());
    }

    @Test public void remoteVerticalSwipeWheelsAtStartWithoutTouchOrMouseDownInBothScreenModes() {
        NvConnection conn = getField(game, "conn");
        for (int mode : new int[]{0, 1}) {
            game.getSharedPreferences("streamhub_controls", 0).edit()
                    .putBoolean("touch_compatibility", mode == 1).apply();
            callInstanceMethod(game, "applyMouseMode", ClassParameter.from(int.class, mode));
            clearInvocations(conn);
            events.clear();
            touch(ACTION_DOWN, surface);
            advance(150);
            touch(ACTION_MOVE, new Point(surface.x + 3, surface.y - 64));
            advance(700);
            touch(ACTION_MOVE, new Point(surface.x + 8, surface.y - 44));
            touch(ACTION_UP, new Point(surface.x + 8, surface.y - 44));
            advance(700);
            assertEquals(List.of("scroll-384", "scroll120"), events);
            org.mockito.InOrder order = inOrder(conn);
            order.verify(conn).sendMousePosition(eq((short)surface.x), eq((short)surface.y), anyShort(), anyShort());
            order.verify(conn).sendMouseHighResScroll((short)-384);
            verify(conn, never()).sendTouchEvent(anyByte(), anyInt(), anyFloat(), anyFloat(),
                    anyFloat(), anyFloat(), anyFloat(), anyShort());
        }
    }

    @Test public void screenHoldUsesRightClickOrDragAndReleasesOnCancellation() {
        callInstanceMethod(game, "applyMouseMode", ClassParameter.from(int.class, 0));
        holdSurface();
        touch(ACTION_UP, surface);
        assertEquals(List.of("down" + BUTTON_RIGHT, "up" + BUTTON_RIGHT), events);
        events.clear();
        holdSurface();
        touch(ACTION_MOVE, new Point(surface.x, surface.y + 70));
        touch(ACTION_CANCEL, surface);
        advance(700);
        assertEquals(List.of("down" + BUTTON_LEFT, "up" + BUTTON_LEFT), events);
    }

    @Test public void compatibleHoldDragsWithOneFingerAndWheelsWithTwo() {
        android.widget.RadioGroup choices = callInstanceMethod(game, "hubTouchModes",
                ClassParameter.from(Runnable.class, () -> {}));
        choices.getChildAt(0).performClick();
        assertTrue(HubGamePanelBridge.compatibleTouch(game));
        NvConnection conn = org.robolectric.util.ReflectionHelpers.getField(game, "conn");
        events.clear();
        Point end = new Point(surface.x, surface.y - 64);
        holdSurface();
        touch(ACTION_MOVE, end);
        touch(ACTION_UP, end);
        advance(250);
        assertEquals(List.of("down" + BUTTON_LEFT, "up" + BUTTON_LEFT), events);
        org.mockito.InOrder order = inOrder(conn);
        order.verify(conn).sendMouseButtonDown(BUTTON_LEFT);
        order.verify(conn).sendMousePosition(eq((short)end.x), eq((short)end.y), anyShort(), anyShort());
        order.verify(conn).sendMouseButtonUp(BUTTON_LEFT);
        events.clear();
        Point second = new Point(moved.x, end.y);
        touch(ACTION_DOWN, surface);
        touch(SECOND_DOWN, surface, moved);
        touch(ACTION_MOVE, end, second);
        touch(SECOND_UP, end, second);
        touch(ACTION_UP, end);
        advance(250);
        assertEquals(List.of("scroll-384"), events);
    }

    private void assertDragAfterTap() {
        assertEquals(List.of("down" + BUTTON_LEFT, "up" + BUTTON_LEFT, "down" + BUTTON_LEFT,
                "move", "move", "up" + BUTTON_LEFT), events);
    }

    @Test public void focusLossFinishesPendingRightTapAfterBothFingersLifted() {
        expandMouse();
        touch(ACTION_DOWN, surface);
        touch(SECOND_DOWN, surface, moved);
        touch(SECOND_UP, surface, moved);
        touch(ACTION_UP, surface);
        assertEquals(List.of("down" + BUTTON_RIGHT), events);
        game.onWindowFocusChanged(false);
        assertEquals(List.of("down" + BUTTON_RIGHT, "up" + BUTTON_RIGHT), events);
        game.onWindowFocusChanged(true);
        Point right = center("右键");
        touch(ACTION_DOWN, right);
        touch(SECOND_DOWN, right, surface);
        touch(ACTION_MOVE, right, moved);
        advance(300);
        touch(ACTION_CANCEL, right, moved);
        assertEquals(List.of("down" + BUTTON_RIGHT, "up" + BUTTON_RIGHT, "down" + BUTTON_RIGHT,
                "move", "up" + BUTTON_RIGHT), events);
    }

    @Test public void wheelSurvivesSplitSurfaceDownAndMoveUntilCancellation() {
        expandMouse();
        Point wheel = center("滚轮");
        touch(ACTION_DOWN, wheel);
        wheel.offset(0, -10);
        touch(ACTION_MOVE, wheel);
        touch(SECOND_DOWN, wheel, surface);
        touch(ACTION_MOVE, wheel, moved);
        wheel.offset(0, -7);
        touch(ACTION_MOVE, wheel, moved);
        touch(ACTION_CANCEL, wheel, moved);
        advance(300);
        assertEquals(List.of("scroll60", "move", "scroll42"), events);
    }

    @Test public void focusLossStopsWheelEvenIfTheFingerKeepsMoving() {
        expandMouse();
        Point wheel = center("滚轮");
        touch(ACTION_DOWN, wheel);
        wheel.offset(0, -10);
        touch(ACTION_MOVE, wheel);
        game.onWindowFocusChanged(false);
        wheel.offset(0, -10);
        touch(ACTION_MOVE, wheel);
        touch(ACTION_UP, wheel);
        assertEquals(List.of("scroll60"), events);
    }

    private void holdSurface() {
        touch(ACTION_DOWN, surface);
        advance(android.view.ViewConfiguration.getLongPressTimeout());
    }

    @Test public void longPressDragsFromFirstMoveAndDropsImmediatelyEvenAtFlickSpeed() {
        holdSurface();
        assertTrue(events.isEmpty());
        touch(ACTION_MOVE, moved);
        advance(5);
        touch(ACTION_MOVE, surface);
        assertEquals(List.of("down" + BUTTON_LEFT, "move", "move"), events);
        touch(ACTION_UP, surface);
        assertEquals(List.of("down" + BUTTON_LEFT, "move", "move", "up" + BUTTON_LEFT), events);
        advance(1000);
        assertEquals(4, events.size());
    }

    @Test public void holdingStillOrJitteringAfterTimeoutNeverClicks() {
        holdSurface();
        touch(ACTION_UP, surface);
        holdSurface();
        Point jitter = new Point(surface.x + 2, surface.y - 2);
        touch(ACTION_MOVE, jitter);
        touch(ACTION_UP, jitter);
        advance(1000);
        assertTrue(events.toString(), events.isEmpty());
    }

    @Test public void movingBeforeHoldDeadlineStaysAMoveEvenAfterAPause() {
        touch(ACTION_DOWN, surface);
        advance(50);
        touch(ACTION_MOVE, new Point(surface.x + 16, surface.y));
        advance(1000);
        touch(ACTION_MOVE, moved);
        touch(ACTION_UP, moved);
        advance(500);
        assertEquals(List.of("move", "move"), events);
    }

    @Test public void cancelAndFocusLossDiscardTheRestOfTheDrag() {
        holdSurface();
        touch(ACTION_CANCEL, surface);
        holdSurface();
        touch(ACTION_MOVE, moved);
        touch(ACTION_CANCEL, moved);
        holdSurface();
        touch(ACTION_MOVE, moved);
        game.onWindowFocusChanged(false);
        touch(ACTION_MOVE, surface);
        touch(ACTION_UP, surface);
        game.onWindowFocusChanged(true);
        touch(ACTION_DOWN, surface);
        touch(ACTION_UP, surface);
        advance(500);
        assertEquals(List.of("down" + BUTTON_LEFT, "move", "up" + BUTTON_LEFT,
                "down" + BUTTON_LEFT, "move", "up" + BUTTON_LEFT, "down" + BUTTON_LEFT, "up" + BUTTON_LEFT), events);
    }

    @Test public void exitingTrackpadModeReleasesTheDragOnce() {
        holdSurface();
        touch(ACTION_MOVE, moved);
        callInstanceMethod(game, "applyMouseMode", ClassParameter.from(int.class, 1));
        touch(ACTION_UP, moved);
        advance(500);
        assertEquals(List.of("down" + BUTTON_LEFT, "move", "up" + BUTTON_LEFT), events);
    }

    @Test public void secondFingerEndsDragWithoutRightClickInEitherLiftOrder() {
        for (boolean primaryFirst : new boolean[] {false, true}) {
            events.clear();
            holdSurface();
            touch(ACTION_MOVE, moved);
            touch(SECOND_DOWN, moved, surface);
            assertEquals(List.of("down" + BUTTON_LEFT, "move", "up" + BUTTON_LEFT), events);
            touch(primaryFirst ? ACTION_POINTER_UP : SECOND_UP, moved, surface);
            touchWithFirstId(ACTION_UP, primaryFirst ? 4 : 3, primaryFirst ? surface : moved);
            advance(500);
            assertEquals(3, events.size());
        }
    }

    @Test public void twoFingerScrollCannotRearmDragOnRemainingFinger() {
        holdSurface();
        touch(SECOND_DOWN, surface, moved);
        Point scrolled = new Point(moved.x, moved.y + 64);
        advance(100);
        touch(ACTION_MOVE, surface, scrolled);
        advance(100);
        touch(SECOND_UP, surface, scrolled);
        advance(1000);
        touch(ACTION_MOVE, moved);
        touch(ACTION_UP, moved);
        advance(500);
        assertEquals(List.of("scroll384", "move"), events);
    }

    @Test public void promotionWithoutASecondaryDownDoesNotClick() {
        // Pointer ID 3 shifts to index 1 without a DOWN for the secondary context.
        touch(ACTION_DOWN, surface);
        touchWithFirstId(ACTION_POINTER_DOWN, 2, moved, surface);
        touchWithFirstId(ACTION_POINTER_UP, 2, moved, surface);
        touch(ACTION_UP, surface);
        advance(500);
        assertTrue(events.toString(), events.isEmpty());
    }

    @Test public void primaryLiftAfterTwoFingerHoldOrScrollIsNotARightTap() {
        for (boolean scroll : new boolean[] {false, true}) {
            holdSurface();
            touch(SECOND_DOWN, surface, moved);
            Point end = new Point(moved.x, moved.y + (scroll ? 64 : 0));
            advance(scroll ? 100 : 1000);
            touch(ACTION_MOVE, surface, end);
            touch(ACTION_POINTER_UP, surface, end);
            touchWithFirstId(ACTION_UP, 4, end);
            advance(500);
        }
        assertEquals(List.of("scroll384"), events);
        events.clear();
        touch(ACTION_DOWN, surface);
        touch(SECOND_DOWN, surface, moved);
        touch(ACTION_POINTER_UP, surface, moved);
        touchWithFirstId(ACTION_UP, 4, moved);
        advance(500);
        assertEquals(List.of("down" + BUTTON_RIGHT, "up" + BUTTON_RIGHT), events);
    }

    @Test public void newHoldStopsTapDragMomentumAndReleasesItsButtonOnlyOnce() {
        touch(ACTION_DOWN, surface);
        touch(ACTION_UP, surface);
        advance(100);
        touch(ACTION_DOWN, surface);
        advance(5);
        touch(ACTION_MOVE, moved);
        touch(ACTION_UP, moved);
        assertEquals(List.of("down" + BUTTON_LEFT, "move"), events);
        advance(20);
        assertTrue(events.size() > 2);
        assertEquals("move", events.get(events.size() - 1));
        events.clear();
        holdSurface();
        touch(ACTION_UP, surface);
        advance(500);
        assertEquals(List.of("up" + BUTTON_LEFT), events);
    }

    @Test public void floatingButtonTakesOverAnActiveDragAndBlocksAPendingOne() {
        expandMouse();
        Point right = center("右键");
        holdSurface();
        touch(ACTION_MOVE, moved);
        touch(SECOND_DOWN, moved, right);
        touch(SECOND_UP, moved, right);
        touch(ACTION_UP, moved);
        holdSurface();
        touch(SECOND_DOWN, surface, right);
        touch(ACTION_MOVE, moved, right);
        touch(SECOND_UP, moved, right);
        touch(ACTION_UP, moved);
        advance(500);
        assertEquals(List.of("down" + BUTTON_LEFT, "move", "up" + BUTTON_LEFT,
                "down" + BUTTON_RIGHT, "up" + BUTTON_RIGHT, "down" + BUTTON_RIGHT, "move", "up" + BUTTON_RIGHT), events);
    }

    @Test public void tabletAndUnmanagedTrackpadsStillMoveWithoutPressing() {
        setField(game, "streamHubMode", "tablet");
        callInstanceMethod(game, "applyMouseMode", ClassParameter.from(int.class, 2));
        holdSurface();
        touch(ACTION_MOVE, moved);
        touch(ACTION_UP, moved);
        game.getIntent().putExtra("HubManaged", false);
        setField(game, "streamHubMode", "remote");
        callInstanceMethod(game, "applyMouseMode", ClassParameter.from(int.class, 2));
        holdSurface();
        touch(ACTION_MOVE, moved);
        touch(ACTION_UP, moved);
        advance(500);
        assertEquals(List.of("move", "move"), events);
    }

    @Test public void ordinaryTapThenDragKeepsButtonDownAcrossOriginalDeadline() {
        touch(ACTION_DOWN, surface);
        touch(ACTION_UP, surface);
        advance(100);
        touch(ACTION_DOWN, surface);
        touch(ACTION_MOVE, moved);
        advance(300);
        assertEquals(List.of("down" + BUTTON_LEFT, "move"), events);
        touch(ACTION_UP, moved);
        assertEquals(List.of("down" + BUTTON_LEFT, "move", "up" + BUTTON_LEFT), events);
    }

    @Test public void movingSurfaceFingerStillMovesWhenButtonGoesDownSecond() {
        expandMouse();
        Point left = center("左键");
        touch(ACTION_DOWN, surface);
        touch(ACTION_MOVE, moved);
        touch(SECOND_DOWN, moved, left);
        touch(ACTION_MOVE, surface, left);
        touch(SECOND_UP, surface, left);
        touch(ACTION_UP, surface);
        advance(300);
        assertEquals(List.of("move", "down" + BUTTON_LEFT, "move", "up" + BUTTON_LEFT), events);
    }

    @Test public void cancellingTapDragReleasesExactlyOnceAndNextTapIsFresh() {
        touch(ACTION_DOWN, surface);
        touch(ACTION_UP, surface);
        advance(100);
        touch(ACTION_DOWN, surface);
        touch(ACTION_MOVE, moved);
        touch(ACTION_CANCEL, moved);
        advance(300);
        assertEquals(List.of("down" + BUTTON_LEFT, "move", "up" + BUTTON_LEFT), events);
        events.clear();
        touch(ACTION_DOWN, surface);
        touch(ACTION_UP, surface);
        advance(300);
        assertEquals(List.of("down" + BUTTON_LEFT, "up" + BUTTON_LEFT), events);
    }

    @Test public void normalDoubleTapDoesNotLeaveAThirdClickPending() {
        touch(ACTION_DOWN, surface);
        touch(ACTION_UP, surface);
        advance(100);
        touch(ACTION_DOWN, surface);
        touch(ACTION_UP, surface);
        assertEquals(List.of("down" + BUTTON_LEFT, "up" + BUTTON_LEFT,
                "down" + BUTTON_LEFT, "up" + BUTTON_LEFT), events);
        advance(300);
        events.clear();
        touch(ACTION_DOWN, surface);
        touch(ACTION_UP, surface);
        advance(300);
        assertEquals(List.of("down" + BUTTON_LEFT, "up" + BUTTON_LEFT), events);
    }

    private static void advance(int millis) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis));
    }

    private void expandMouse() {
        toolbar.setFloatingMouseEnabled(true);
        advance(100);
        Point handle = center("展开悬浮鼠标");
        touch(ACTION_DOWN, handle);
        touch(ACTION_UP, handle);
        advance(100);
    }

    private Point center(String label) {
        ArrayList<View> matches = new ArrayList<>();
        root.findViewsWithText(matches, label, View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION);
        for (View view : matches) {
            if (!view.isShown() || !label.contentEquals(view.getContentDescription())) continue;
            Rect bounds = new Rect();
            view.getDrawingRect(bounds);
            root.offsetDescendantRectToMyCoords(view, bounds);
            assertFalse(label, bounds.isEmpty());
            return new Point(bounds.centerX(), bounds.centerY());
        }
        throw new AssertionError(label);
    }

    private void touch(int action, Point... points) {
        touchWithFirstId(action, 3, points);
    }

    private void touchWithFirstId(int action, int firstId, Point... points) {
        long now = SystemClock.uptimeMillis();
        if (action == ACTION_DOWN) downTime = now;
        PointerProperties[] pointers = new PointerProperties[points.length];
        PointerCoords[] coords = new PointerCoords[points.length];
        for (int i = 0; i < points.length; i++) {
            pointers[i] = new PointerProperties();
            pointers[i].id = firstId + i;
            pointers[i].toolType = TOOL_TYPE_FINGER;
            coords[i] = new PointerCoords();
            coords[i].x = points[i].x;
            coords[i].y = points[i].y;
            coords[i].pressure = 1;
        }
        MotionEvent event = MotionEvent.obtain(downTime, now, action, points.length, pointers, coords,
                0, 0, 1, 1, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
        try {
            assertTrue(MotionEvent.actionToString(action), root.dispatchTouchEvent(event));
        } finally {
            event.recycle();
        }
    }
}
