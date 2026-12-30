package com.limelight.streamhub;

import static android.view.MotionEvent.*;
import static com.limelight.nvstream.input.MouseButtonPacket.*;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.app.Application;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Insets;
import android.graphics.PointF;
import android.graphics.Rect;
import android.os.Looper;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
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
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.LooperMode;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, manifest = Config.NONE, application = Application.class, qualifiers = "w400dp-h800dp-port-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
public class HubFloatingMouseTest implements RtInputToolbar.Callbacks {
    private static final String OPEN = "展开悬浮鼠标", CLOSE = "收起悬浮鼠标";
    private static final int SECOND_DOWN = ACTION_POINTER_DOWN | (1 << ACTION_POINTER_INDEX_SHIFT);
    private static final int SECOND_UP = ACTION_POINTER_UP | (1 << ACTION_POINTER_INDEX_SHIFT);
    private static final String[] KEYS = {"左键", "中键", "右键"};
    private static final byte[] BUTTONS = {BUTTON_LEFT, BUTTON_MIDDLE, BUTTON_RIGHT};
    private final List<String> events = new ArrayList<>();
    private ActivityController<Activity> host;
    private FrameLayout root;
    private SharedPreferences prefs;
    private RtInputToolbar toolbar;
    private boolean remote = true, trackpad = true, readOnly;
    private WindowInsets insets;
    private int frameCut;
    private long downTime;

    @Before public void start() {
        host = Robolectric.buildActivity(Activity.class).setup();
        Activity activity = host.get();
        root = new FrameLayout(activity) {
            @Override public WindowInsets getRootWindowInsets() { return insets; }
            @Override public void getWindowVisibleDisplayFrame(Rect out) {
                int[] origin = new int[2];
                getLocationOnScreen(origin);
                out.set(0, 0, getWidth(), getHeight() - frameCut);
                out.offset(origin[0], origin[1]);
            }
        };
        root.setMotionEventSplittingEnabled(true);
        View surface = new View(activity);
        surface.setBackgroundColor(HubStreamUi.BACKGROUND);
        surface.setOnTouchListener((view, e) -> toolbar.dragHeldMouse(e));
        root.addView(surface);
        activity.setContentView(root);
        host.windowFocusChanged(true);
        prefs = activity.getSharedPreferences("streamhub_controls", 0);
        toolbar = new RtInputToolbar(activity, root, this);
        assertFalse(toolbar.floatingMouseEnabled());
        toolbar.setFloatingMouseEnabled(true);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500));
        layout(400, 800);
    }

    @After public void stop() {
        if (toolbar != null) toolbar.dispose();
        host.close();
    }

    @Test public void wheelReturnNeverSendsInputAndCanBeCaughtOrCancelled() throws IOException {
        HubMotionClock.start();
        expand();
        HubMotionClock.frames(22);
        View wheel = control("滚轮");
        View panel = (View) wheel.getParent();
        Bitmap idle = render(panel, "wheel-rest", 2);
        PointF p = center(wheel);
        touch(ACTION_DOWN, p);
        p.offset(0, -20);
        touch(ACTION_MOVE, p);
        assertEquals(List.of("scroll 120"), events);
        Bitmap held = render(panel, "wheel-held", 2);
        assertEquals(HubStreamUi.PRIMARY, held.getPixel(240, 52));
        touch(ACTION_UP, p);
        assertFalse(wheel.isPressed());
        Bitmap start = render(panel, "wheel-release", 2);
        assertFalse(idle.sameAs(start));
        android.animation.ValueAnimator settle = org.robolectric.util.ReflectionHelpers.getField(panel, "wheelReturn");
        assertTrue(settle.isRunning());
        HubMotionClock.frames(4);
        Bitmap returning = render(panel, "wheel-return", 2);
        assertFalse(start.sameAs(returning));
        assertFalse(idle.sameAs(returning));
        assertEquals(List.of("scroll 120"), events);

        touch(ACTION_DOWN, p);
        assertFalse(settle.isRunning());
        p.offset(0, .125f);
        touch(ACTION_MOVE, p);
        assertEquals(1, events.size());
        p.offset(0, .125f);
        touch(ACTION_MOVE, p);
        assertEquals(List.of("scroll 120", "scroll -1"), events);
        touch(ACTION_CANCEL, p);
        assertTrue(idle.sameAs(render(panel, "wheel-cancel", 2)));
        drag(wheel, 0, 12, ACTION_UP);
        HubMotionClock.frames(22);
        assertTrue(idle.sameAs(render(panel, "wheel-settled", 2)));
        assertEquals(List.of("scroll 120", "scroll -1", "scroll -72"), events);
    }

    @Test public void wheelResetsImmediatelyWithoutMotionAndStillSendsFullDelta() throws IOException {
        expand();
        View wheel = control("滚轮");
        View panel = (View) wheel.getParent();
        var resolver = host.get().getContentResolver();
        for (int contrast : new int[]{0, 1}) {
            android.provider.Settings.Global.putFloat(resolver,
                    android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, contrast);
            android.provider.Settings.Secure.putInt(resolver, "high_text_contrast_enabled", contrast);
            Bitmap idle = render(panel, "static-" + contrast, 1);
            drag(wheel, 0, 21, ACTION_UP);
            assertTrue(idle.sameAs(render(panel, "static-released-" + contrast, 1)));
        }
        assertEquals(List.of("scroll -126", "scroll -126"), events);
    }

    @Test public void nativeArtworkSinglePanelAndAccessibleActions() throws IOException {
        View handle = control(OPEN);
        ViewGroup panel = (ViewGroup) handle.getParent();
        Rect dock = bounds(handle);
        assertEquals(dock, bounds(panel));
        assertEquals(48, dock.width());
        assertEquals(48, dock.height());
        assertNull(find("左键"));
        assertNull(find("滚轮"));
        render(root, "collapsed", 1);
        render(panel, "icon", 3);
        expand();
        assertSame(handle, control(CLOSE));
        checkTargets();
        assertEquals(bounds(control("左键")).right, bounds(control("中键")).centerX());
        assertEquals(bounds(control("中键")).bottom, bounds(control("右键")).top);
        assertEquals(bounds(control("左键")).right, bounds(control("右键")).left);
        assertEquals(bounds(control("右键")).right, bounds(control("滚轮")).left);
        assertTrue(control("滚轮").getHeight() > control("滚轮").getWidth());
        render(root, "expanded", 1);
        Bitmap idle = render(panel, "shell", 3);
        assertEquals(144, panel.getWidth());
        assertEquals(144, panel.getHeight());
        assertEquals(HubStreamUi.TEXT, idle.getPixel(8 * 3, 64 * 3));
        assertEquals(HubStreamUi.MUTED, idle.getPixel(48 * 3, 32 * 3));
        assertEquals(0xff39393c, idle.getPixel(120 * 3, 55 * 3));
        for (int y = 0; y < idle.getHeight(); y += 3) {
            for (int x = 0; x < idle.getWidth(); x += 3) {
                int pixel = idle.getPixel(x, y);
                int tint = android.graphics.Color.blue(pixel) - android.graphics.Color.red(pixel);
                assertTrue(tint * android.graphics.Color.alpha(pixel) <= 8 * 255);
            }
        }
        for (int i = 0; i < KEYS.length; i++) {
            View key = control(KEYS[i]);
            PointF p = center(key);
            touch(ACTION_DOWN, p);
            assertTrue(key.isPressed());
            assertEquals(List.of("down " + BUTTONS[i]), events);
            Bitmap held = render(panel, "pressed-" + (i + 1), 3);
            assertFalse(idle.sameAs(held));
            for (int j = 0; j < KEYS.length; j++) {
                int x = (24 + 24 * j) * 3;
                int y = (j == 1 ? 32 : 72) * 3;
                assertEquals(i == j, held.getPixel(x, y) != idle.getPixel(x, y));
                if (i == j) assertEquals(HubStreamUi.PRIMARY, held.getPixel(x, y));
            }
            touch(ACTION_UP, p);
            assertFalse(key.isPressed());
            assertEquals(List.of("down " + BUTTONS[i], "up " + BUTTONS[i]), events);
            events.clear();
            assertTrue(key.performClick());
            assertEquals(List.of("click " + BUTTONS[i]), events);
            events.clear();
        }
        View wheel = control("滚轮");
        assertTrue(wheel.createAccessibilityNodeInfo().isScrollable());
        assertTrue(wheel.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null));
        assertTrue(wheel.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, null));
        assertTrue(wheel.performClick());
        assertEquals(List.of("scroll -120", "scroll 120", "scroll 120"), events);
        tap(handle);
        assertEquals(dock, bounds(control(OPEN)));
        assertFalse(wheel.isShown());
        wheel.performClick();
        assertEquals(3, events.size());
    }

    @Test public void slenderMouseShouldersHoldTheCorrectButtonWhileScrolling() {
        expand();
        View panel = (View) control("中键").getParent();
        Rect box = bounds(panel);
        for (int i : new int[]{0, 2}) {
            PointF edge = new PointF(box.left + (i == 0 ? 18 : 78), box.top + 36);
            PointF wheel = center(control("滚轮"));
            touch(ACTION_DOWN, edge);
            assertTrue(control(KEYS[i]).isPressed());
            touch(SECOND_DOWN, edge, wheel);
            wheel.offset(0, -10);
            touch(ACTION_MOVE, edge, wheel);
            touch(SECOND_UP, edge, wheel);
            assertTrue(control(KEYS[i]).isPressed());
            touch(ACTION_UP, edge);
            assertEquals(List.of("down " + BUTTONS[i], "scroll 60", "up " + BUTTONS[i]), events);
            events.clear();
        }
    }

    @Test public void splitWheelPreservesFractionDirectionAndHeldButton() throws IOException {
        expand();
        View key = control("右键"), wheel = control("滚轮");
        PointF k = center(key), w = center(wheel);
        touch(ACTION_DOWN, k);
        touch(SECOND_DOWN, k, w);
        assertTrue(key.isPressed() && wheel.isPressed());
        w.offset(0, -.125f);
        touch(ACTION_MOVE, k, w);
        assertEquals(List.of("down " + BUTTON_RIGHT), events);
        w.offset(0, -.125f);
        touch(ACTION_MOVE, k, w);
        w.offset(0, -.25f);
        touch(ACTION_MOVE, k, w);
        w.offset(0, -20);
        touch(ACTION_MOVE, k, w);
        render((View) key.getParent(), "hold-and-scroll", 3);
        w.offset(0, 6);
        touch(ACTION_MOVE, k, w);
        touch(SECOND_UP, k, w);
        assertFalse(wheel.isPressed());
        assertTrue(key.isPressed());
        touch(ACTION_UP, k);
        assertEquals(List.of("down " + BUTTON_RIGHT, "scroll 1", "scroll 2", "scroll 120",
                "scroll -36", "up " + BUTTON_RIGHT), events);
        events.clear();
        for (int end : new int[]{ACTION_CANCEL, ACTION_UP}) {
            touch(ACTION_DOWN, w);
            w.offset(0, -.125f);
            touch(ACTION_MOVE, w);
            touch(end, w);
            assertFalse(wheel.isPressed());
        }
        assertTrue(events.isEmpty());
    }

    @Test public void heldSurfaceDragEndsOnceAndDoesNotTurnIntoATap() {
        expand();
        PointF k = center(control("中键")), finger = new PointF(280, 200);
        touch(ACTION_DOWN, k);
        touch(SECOND_DOWN, k, finger);
        finger.offset(12, -5);
        touch(ACTION_MOVE, k, finger);
        finger.offset(3, 8);
        touch(ACTION_MOVE, k, finger);
        touch(ACTION_CANCEL, k, finger);
        toolbar.releaseMouse();
        assertEquals(List.of("down " + BUTTON_MIDDLE, "move 12.0 -5.0", "move 3.0 8.0",
                "up " + BUTTON_MIDDLE), events);
        assertFalse(control("中键").isPressed());
        events.clear();
        touch(ACTION_DOWN, k);
        touch(SECOND_DOWN, k, finger);
        toolbar.releaseMouse();
        finger.offset(20, 0);
        touch(ACTION_MOVE, k, finger);
        touch(SECOND_UP, k, finger);
        touch(ACTION_UP, k);
        assertEquals(List.of("down " + BUTTON_MIDDLE, "up " + BUTTON_MIDDLE), events);
    }

    @Test @Config(qualifiers = "w400dp-h800dp-port-xhdpi")
    public void denseScreenScalesHitTargetsButNotWheelSpeed() throws IOException {
        layout(800, 1600);
        assertEquals(96, control(OPEN).getWidth());
        expand();
        for (String name : new String[]{CLOSE, "左键", "中键", "右键", "滚轮"}) {
            Rect hit = bounds(control(name));
            assertTrue(name + hit, hit.width() >= 96 && hit.height() >= 96);
        }
        PointF w = center(control("滚轮"));
        touch(ACTION_DOWN, w);
        w.offset(0, -40);
        touch(ACTION_MOVE, w);
        touch(ACTION_UP, w);
        assertEquals(List.of("scroll 120"), events);
        render(root, "xhdpi", 1);
    }

    @Test public void onlyInteractiveRemoteTrackpadCanSendEvenBeforeNextLayout() {
        expand();
        View left = control("左键"), wheel = control("滚轮");
        for (int mode = 0; mode < 3; mode++) {
            PointF k = center(left), w = center(wheel);
            touch(ACTION_DOWN, k);
            touch(SECOND_DOWN, k, w);
            remote = mode != 0;
            trackpad = mode != 1;
            readOnly = mode == 2;
            w.offset(0, -20);
            touch(ACTION_MOVE, k, w);
            toolbar.refreshLayout();
            assertFalse(left.isShown() || left.isPressed() || wheel.isShown() || wheel.isPressed());
            wheel.performClick();
            left.performClick();
            assertTrue(toolbar.floatingMouseEnabled());
            assertTrue(prefs.getBoolean("floating_mouse_enabled", false));
            assertEquals(List.of("down " + BUTTON_LEFT, "up " + BUTTON_LEFT), events);
            remote = trackpad = true;
            readOnly = false;
            layout(400, 800);
            assertTrue(left.isShown() && wheel.isShown());
            touch(ACTION_CANCEL, k, w);
            assertEquals(2, events.size());
            events.clear();
        }
        trackpad = false;
        toolbar.refreshLayout();
        toolbar.setFloatingMouseEnabled(false);
        trackpad = true;
        toolbar.refreshLayout();
        assertFalse(toolbar.floatingMouseEnabled());
        assertFalse(left.isShown());
    }

    @Test public void focusLossReleasesBothAndTheOldGestureCannotResume() {
        expand();
        View key = control("中键"), wheel = control("滚轮");
        PointF k = center(key), w = center(wheel);
        touch(ACTION_DOWN, k);
        touch(SECOND_DOWN, k, w);
        host.windowFocusChanged(false);
        assertFalse(key.isPressed() || wheel.isPressed());
        key.performClick();
        wheel.performClick();
        host.windowFocusChanged(true);
        w.offset(0, -20);
        touch(ACTION_MOVE, k, w);
        touch(ACTION_CANCEL, k, w);
        assertEquals(List.of("down " + BUTTON_MIDDLE, "up " + BUTTON_MIDDLE), events);
        tap(key);
        assertEquals(List.of("down " + BUTTON_MIDDLE, "up " + BUTTON_MIDDLE,
                "down " + BUTTON_MIDDLE, "up " + BUTTON_MIDDLE), events);
    }

    @Test public void insufficientSpaceNeverShrinksTargetsOrOverwritesTheExpandedPreference() {
        expand();
        View key = control("左键"), wheel = control("滚轮");
        PointF k = center(key);
        touch(ACTION_DOWN, k);
        layout(170, 84);
        assertFalse(key.isShown() || key.isPressed());
        assertEquals(List.of("down " + BUTTON_LEFT, "up " + BUTTON_LEFT), events);
        assertTrue(wheel.isShown());
        assertSame(control(CLOSE).getParent(), wheel.getParent());
        assertEquals(48, wheel.getHeight());
        assertEquals(48, wheel.getWidth());
        touch(ACTION_CANCEL, k);
        layout(60, 84);
        assertFalse(wheel.isShown());
        assertNull(find(OPEN));
        assertNull(find(CLOSE));
        assertTrue(prefs.getBoolean("floating_mouse_expanded", false));
        layout(400, 800);
        checkTargets();
        assertEquals(2, events.size());
    }

    @Test public void hidingAndDisposalReleaseOnceAndBlockStaleTargets() {
        expand();
        View key = control("左键"), wheel = control("滚轮");
        for (int action = 0; action < 5; action++) {
            PointF k = center(key), w = center(wheel);
            touch(ACTION_DOWN, k);
            touch(SECOND_DOWN, k, w);
            switch (action) {
                case 0: control(CLOSE).performClick(); break;
                case 1: toolbar.setPictureInPicture(true); break;
                case 2: toolbar.show(); break;
                case 3: toolbar.setFloatingMouseEnabled(false); break;
                case 4: toolbar.dispose(); break;
            }
            toolbar.releaseMouse();
            assertFalse(key.isPressed() || wheel.isPressed());
            assertFalse(key.isShown() || wheel.isShown());
            key.performClick();
            wheel.performClick();
            assertEquals(List.of("down " + BUTTON_LEFT, "up " + BUTTON_LEFT), events);
            if (action == 4) {
                assertNull(((View) key.getParent()).getParent());
                toolbar = null;
                return;
            }
            touch(ACTION_CANCEL, k, w);
            if (action == 0) control(OPEN).performClick();
            if (action == 1) toolbar.setPictureInPicture(false);
            if (action == 2) toolbar.collapse();
            if (action == 3) toolbar.setFloatingMouseEnabled(true);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500));
            layout(400, 800);
            assertTrue(key.isShown() && wheel.isShown());
            assertEquals(2, events.size());
            events.clear();
        }
    }

    @Test public void oneDragDockSurvivesFoldingRotationKeyboardAndRecreation() {
        int start = bounds(control(OPEN)).top;
        assertEquals(800 - 8 - 48 - 8 - 48, start);
        drag(control(OPEN), 270, -218, ACTION_UP);
        Rect dock = bounds(control(OPEN));
        assertEquals(392, dock.right);
        assertEquals(start - 218, dock.top);
        drag(control(OPEN), -270, -100, ACTION_CANCEL);
        assertEquals(dock, bounds(control(OPEN)));
        expand();
        ViewGroup panel = (ViewGroup) control(CLOSE).getParent();
        assertEquals(dock.right, panel.getRight());
        assertEquals(dock.bottom, panel.getBottom());
        Rect initial = bounds(panel);
        layout(800, 400);
        assertEquals(792, panel.getRight());
        checkTargets();
        assertEquals(8 + Math.round((dock.top - 8) * (400 - 64f) / (800 - 64)), panel.getBottom() - 48);
        layout(400, 800);
        assertEquals(initial, bounds(panel));
        ime(true, 320, 340);
        checkTargets();
        ime(false, 0, 0);
        assertEquals(initial, bounds(panel));
        tap(control(CLOSE));
        assertEquals(dock, bounds(control(OPEN)));
        expand();
        drag(control(CLOSE), -180, -70, ACTION_UP);
        checkTargets();
        assertEquals(8, panel.getLeft());
        assertEquals(initial.top - 70, panel.getTop());
        Rect movedPanel = bounds(panel);
        tap(control(CLOSE));
        Rect moved = bounds(control(OPEN));
        assertEquals(movedPanel.left, moved.left);
        assertEquals(movedPanel.bottom, moved.bottom);
        assertEquals(dock.bottom - 70, moved.bottom);
        toolbar.dispose();
        toolbar = new RtInputToolbar(host.get(), root, this);
        layout(400, 800);
        assertEquals(moved, bounds(control(OPEN)));
        assertTrue(events.isEmpty());
        assertFalse(prefs.getAll().keySet().stream().anyMatch(k -> k.startsWith("floating_wheel")));
    }

    @Test public void floatingImePreservesHoldButDockingReleasesBothInputsAndRestoresLayout() throws IOException {
        expand();
        View key = control("右键"), wheel = control("滚轮");
        Rect before = bounds(key);
        PointF k = center(key), w = center(wheel);
        touch(ACTION_DOWN, k);
        touch(SECOND_DOWN, k, w);
        ime(true, 0, 0);
        checkTargets();
        assertEquals(before, bounds(key));
        assertTrue(key.isPressed() && wheel.isPressed());
        ime(true, 260, 290);
        checkTargets();
        assertEquals(before.bottom - 290, bounds(key).bottom);
        assertFalse(key.isPressed() || wheel.isPressed());
        w.offset(0, -10);
        touch(ACTION_MOVE, k, w);
        touch(ACTION_CANCEL, k, w);
        shadowOf(Looper.getMainLooper()).idle();
        layout(400, 800);
        checkTargets();
        render(root, "ime-docked", 1);
        ime(false, 0, 0);
        assertEquals(before, bounds(key));
        assertEquals(List.of("down " + BUTTON_RIGHT, "up " + BUTTON_RIGHT), events);
    }

    @Test public void keyboardReflowCancelsInFlightDragWithoutSavingTemporaryCoordinates() {
        View handle = control(OPEN);
        Rect original = bounds(handle);
        PointF p = center(handle);
        touch(ACTION_DOWN, p);
        p.offset(258, -105);
        touch(ACTION_MOVE, p);
        layout(400, 800);
        Rect drag = new Rect(original);
        drag.offset(258, -105);
        assertEquals(drag, bounds(handle));
        ime(true, 240, 0);
        assertFalse(handle.isPressed());
        touch(ACTION_UP, p);
        ime(false, 0, 0);
        assertEquals(original, bounds(control(OPEN)));
        assertTrue(events.isEmpty());
    }

    @Test @Config(qualifiers = "w800dp-h360dp-land-mdpi")
    public void movedSideBarAndExpandedMouseStaySeparate() throws IOException {
        layout(800, 360);
        expand();
        View grip = find("拖动快捷栏");
        assertNotNull(grip);
        Rect before = bounds(grip);
        drag(grip, 248, -14, ACTION_UP);
        assertEquals(before.left + 248, bounds(grip).left);
        checkTargets();
        assertTrue(events.isEmpty());
        render(root, "phone-side-bar-moved", 1);
    }

    @Test public void tightWindowsKeepAllTargetsAndNeverCoverEntryOrBar() throws IOException {
        expand();
        for (int[] size : new int[][]{{320, 480}, {208, 240}, {172, 420}, {120, 420}, {800, 120}}) {
            layout(size[0], size[1]);
            checkTargets();
            render(root, "window-" + size[0] + "x" + size[1], 1);
            tap(control("中键"));
            assertEquals(List.of("down " + BUTTON_MIDDLE, "up " + BUTTON_MIDDLE), events);
            events.clear();
        }
        layout(800, 360);
        ime(true, 240, 0);
        checkTargets();
        PointF wheel = center(control("滚轮"));
        touch(ACTION_DOWN, wheel);
        wheel.offset(0, -10);
        touch(ACTION_MOVE, wheel);
        touch(ACTION_UP, wheel);
        assertEquals(List.of("scroll 60"), events);
        ime(false, 0, 0);
        layout(400, 800);
        checkTargets();
        assertEquals(96, control("滚轮").getHeight());
    }

    private void checkTargets() {
        ViewGroup panel = (ViewGroup) control(CLOSE).getParent();
        Rect box = bounds(panel);
        assertTrue(box.toString(), new Rect(8, 8, root.getWidth() - 8,
                root.getHeight() - 8 - Math.max(frameCut, insets == null ? 0 :
                insets.getInsets(WindowInsets.Type.ime()).bottom)).contains(box));
        View entry = find("展开电脑控制");
        assertNotNull(entry);
        assertFalse(Rect.intersects(box, bounds(entry)));
        View bar = find("拖动快捷栏");
        if (bar != null) assertFalse(Rect.intersects(box, bounds((View) bar.getParent())));
        int controls = 0;
        for (int i = 0; i < panel.getChildCount(); i++) {
            View child = panel.getChildAt(i);
            if (child instanceof ImageButton) controls++;
            else {
                assertFalse(child.isFocusable());
                assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, child.getImportantForAccessibility());
            }
        }
        assertEquals(5, controls);
        List<Rect> occupied = new ArrayList<>();
        for (String name : new String[]{CLOSE, "左键", "中键", "右键", "滚轮"}) {
            View view = control(name);
            assertSame(panel, view.getParent());
            assertTrue(view instanceof ImageButton && view.isClickable() && view.isFocusable());
            Rect rect = bounds(view);
            assertTrue(name + rect, rect.width() >= 48 && rect.height() >= 48 && box.contains(rect));
            for (Rect other : occupied) assertFalse(name + rect, Rect.intersects(rect, other));
            occupied.add(rect);
        }
    }

    private void expand() {
        tap(control(OPEN));
        assertNotNull(control(CLOSE));
    }

    private void tap(View view) {
        drag(view, 0, 0, ACTION_UP);
    }

    private void drag(View view, int dx, int dy, int end) {
        PointF p = center(view);
        touch(ACTION_DOWN, p);
        p.offset(dx, dy);
        touch(ACTION_MOVE, p);
        touch(end, p);
        layout(root.getWidth(), root.getHeight());
    }

    private void ime(boolean visible, int bottom, int cut) {
        insets = new WindowInsets.Builder().setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, bottom))
                .setVisible(WindowInsets.Type.ime(), visible).build();
        frameCut = cut;
        layout(root.getWidth(), root.getHeight());
    }

    private void layout(int width, int height) {
        for (int i = 0; i < 3; i++) {
            root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
            root.layout(0, 0, width, height);
            toolbar.refreshLayout();
        }
    }

    private View find(String description) {
        ArrayList<View> views = new ArrayList<>();
        root.findViewsWithText(views, description, View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION);
        for (View view : views) if (view.isShown()) return view;
        return null;
    }

    private View control(String name) {
        View view = find(name);
        assertNotNull(name, view);
        assertEquals(name, view.getContentDescription());
        return view;
    }

    private Rect bounds(View view) {
        Rect rect = new Rect(0, 0, view.getWidth(), view.getHeight());
        root.offsetDescendantRectToMyCoords(view, rect);
        return rect;
    }

    private PointF center(View view) {
        Rect hit = bounds(view);
        return new PointF(hit.centerX(), hit.centerY());
    }

    private void touch(int action, PointF... points) {
        long now = SystemClock.uptimeMillis();
        if (action == ACTION_DOWN) downTime = now;
        PointerProperties[] ids = new PointerProperties[points.length];
        PointerCoords[] xy = new PointerCoords[points.length];
        for (int i = 0; i < points.length; i++) {
            ids[i] = new PointerProperties();
            ids[i].id = i + 3;
            ids[i].toolType = TOOL_TYPE_FINGER;
            xy[i] = new PointerCoords();
            xy[i].x = points[i].x;
            xy[i].y = points[i].y;
        }
        MotionEvent event = MotionEvent.obtain(downTime, now, action, points.length, ids, xy,
                0, 0, 1, 1, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
        try {
            assertTrue(MotionEvent.actionToString(action), root.dispatchTouchEvent(event));
        } finally {
            event.recycle();
        }
    }

    private Bitmap render(View view, String name, int scale) throws IOException {
        Bitmap bitmap = Bitmap.createBitmap(view.getWidth() * scale, view.getHeight() * scale, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        canvas.scale(scale, scale);
        view.draw(canvas);
        String folder = System.getenv("STREAMHUB_RENDER_ROOT");
        if (folder != null) {
            try (FileOutputStream out = new FileOutputStream(new File(folder, "mouse-" + name + ".png"))) {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out));
            }
        }
        return bitmap;
    }

    @Override public boolean remoteDesktop() { return remote; }
    @Override public boolean trackpadMode() { return trackpad; }
    @Override public boolean viewOnly() { return readOnly; }
    @Override public void showKeyboard() { fail(); }
    @Override public void showFullKeyboard() { fail(); }
    @Override public void sendText(String text) { fail(); }
    @Override public void sendKeys(short[] keys) { fail(); }
    @Override public void sendMouseButton(byte key) { events.add("click " + key); }
    @Override public void mouseButtonState(byte key, boolean down) { events.add((down ? "down " : "up ") + key); }
    @Override public void moveHeldMouse(float dx, float dy) { events.add("move " + dx + " " + dy); }
    @Override public void sendMouseHighResScroll(short units) { events.add("scroll " + units); }
}
