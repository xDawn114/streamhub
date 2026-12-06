package com.limelight.streamhub;

import android.app.Activity;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE, application = android.app.Application.class, qualifiers = "w1000dp-h700dp-land-mdpi")
public class HubStreamPanelTest {
    @Test public void landscapeRailIsCenteredAndScrollsOnlyWhenHeightIsLimited() {
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            HubNavigation navigation = new HubNavigation(activity, new View(activity), 2, page -> {});
            activity.setContentView(navigation.view);
            ScrollView rail = (ScrollView) navigation.view.getChildAt(1);
            measure(navigation.view, 1000, 700);
            assertEquals(350f, (rail.getTop() + rail.getBottom()) / 2f, 1f);
            assertTrue(rail.getHeight() < 240);
            assertFalse(rail.canScrollVertically(1));
            int devices = label(rail, "全部设备").getTop();
            assertEquals(devices, label(rail, "设置").getTop());
            measure(navigation.view, 640, 165);
            assertTrue(rail.getTop() >= 10);
            assertTrue(rail.getBottom() <= 155);
            assertTrue(rail.canScrollVertically(1));
        }
    }

    @Test public void subpageAndItsConfirmationReturnWithoutClosingOrLosingScroll() {
        try (var fixture = new Fixture()) {
            fixture.click("画面");
            fixture.layout();
            ScrollView body = (ScrollView) field(fixture.toolbar, "body");
            body.scrollTo(0, 120);
            int before = body.getScrollY();
            assertTrue(before > 0);
            fixture.click("当前分辨率");
            fixture.layout();
            assertTrue(label(fixture.root, "‹ 返回").isShown());
            fixture.click("立即应用");
            assertTrue(label(fixture.root, "应用并重连").isShown());
            assertTrue(fixture.toolbar.collapseOrConsumeBack());
            assertTrue(label(fixture.root, "立即应用").isShown());
            assertEquals(0, fixture.commits);
            fixture.click("‹ 返回");
            fixture.layout();
            assertTrue(label(fixture.root, "画面").isShown());
            assertEquals(before, body.getScrollY());
            fixture.click("诊断");
            assertTrue(label(fixture.root, "实时指标").isShown());
            assertTrue(fixture.toolbar.collapseOrConsumeBack());
            assertTrue(label(fixture.root, "画面").isShown());
            assertTrue(fixture.toolbar.collapseOrConsumeBack());
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1));
            assertFalse(label(fixture.root, "画面").isShown());
        }
    }

    @Test public void railNavigationHidesTheOutgoingPageBeforeTheIncomingFade() throws Exception {
        try (var controller = Robolectric.buildActivity(HubActivity.class).create()) {
            HubActivity activity = controller.get();
            var navigate = HubActivity.class.getDeclaredMethod("showPage", int.class);
            navigate.setAccessible(true);
            ViewGroup slot = (ViewGroup) field(activity, "pageSlot");
            navigate.invoke(activity, 2);
            assertEquals(View.GONE, slot.getChildAt(0).getVisibility());
            assertEquals(View.VISIBLE, slot.getChildAt(2).getVisibility());
            navigate.invoke(activity, 0);
            assertEquals(View.GONE, slot.getChildAt(2).getVisibility());
            assertEquals(View.VISIBLE, slot.getChildAt(0).getVisibility());
        }
    }

    @Test public void accordionRemainsInTheSameTabAndOnlyOneSectionExpands() {
        try (var fixture = new Fixture()) {
            fixture.click("画面");
            fixture.click("串流提示  ▾");
            assertTrue(label(fixture.root, "网络拥塞提示").isShown());
            fixture.click("面板展开方式 · 黑边展开  ▾");
            assertNull(label(fixture.root, "网络拥塞提示"));
            fixture.click("自由浮动");
            assertTrue(label(fixture.root, "面板展开方式 · 自由浮动  ▴").isShown());
            assertTrue(label(fixture.root, "画面").isShown());
            fixture.click("输入");
            fixture.click("触控与鼠标模式  ▾");
            assertTrue(label(fixture.root, "模式项").isShown());
            fixture.click("手势说明  ▾");
            assertNull(label(fixture.root, "模式项"));
            assertTrue(label(fixture.root, "输入").isShown());
        }
    }

    @Test public void snapshotMapsToItsVideoAreaAndClipsLetterboxOverlap() {
        Rect pixels = new Rect();
        RectF destination = new RectF();
        assertTrue(HubGlass.sampleRegion(300, 90, 300, 180, 960, 540, 96, 54, pixels, destination));
        assertEquals(new Rect(30, 9, 60, 27), pixels);
        assertEquals(new RectF(0, 0, 300, 180), destination);
        assertTrue(HubGlass.sampleRegion(840, -60, 200, 210, 960, 540, 96, 54, pixels, destination));
        assertEquals(new Rect(84, 0, 96, 15), pixels);
        assertEquals(new RectF(0, 60, 120, 210), destination);
        assertFalse(HubGlass.sampleRegion(960, 80, 100, 100, 960, 540, 96, 54, pixels, destination));
    }

    @Test public void floatingMouseIsSeparateAndSendsOnlyWhileEnabled() {
        try (var fixture = new Fixture()) {
            fixture.click("输入");
            assertNull(label(fixture.root, "左键"));
            fixture.click("悬浮鼠标");
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1));
            fixture.layout();
            fixture.click("鼠标");
            fixture.layout();
            fixture.click("左键");
            fixture.click("中键");
            fixture.click("右键");
            assertEquals(3, fixture.mouseButtons);
            View wheel = label(fixture.root, "↕");
            for (int action : new int[] {MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP}) {
                MotionEvent event = MotionEvent.obtain(10, 20 + action, action, 12,
                        action == MotionEvent.ACTION_DOWN ? 60 : 40, 0);
                wheel.dispatchTouchEvent(event);
                event.recycle();
            }
            assertEquals(120, fixture.wheelUnits);
            fixture.toolbar.setPictureInPicture(true);
            assertFalse(wheel.isShown());
            fixture.toolbar.setPictureInPicture(false);
            fixture.layout();
            assertTrue(wheel.isShown());
            fixture.toolbar.show();
            fixture.click("输入");
            fixture.click("悬浮鼠标");
            fixture.toolbar.collapse();
            fixture.layout();
            assertFalse(wheel.isShown());
        }
    }

    @Test public void touchDefaultIsNativeButExplicitModeIsPreserved() {
        try (var fixture = new Fixture()) {
            var preferences = fixture.activity.getSharedPreferences("streamhub_controls", 0);
            preferences.edit().remove("input_mode").remove("touch_compatibility").commit();
            assertEquals(1, HubGamePanelBridge.inputMode(fixture.activity));
            preferences.edit().putBoolean("touch_compatibility", true).commit();
            assertEquals(0, HubGamePanelBridge.inputMode(fixture.activity));
            preferences.edit().putInt("input_mode", 2).commit();
            assertEquals(2, HubGamePanelBridge.inputMode(fixture.activity));
        }
    }

    private static class Fixture implements AutoCloseable, RtInputToolbar.Callbacks {
        final org.robolectric.android.controller.ActivityController<Activity> controller = Robolectric.buildActivity(Activity.class).setup();
        final Activity activity = controller.get();
        final FrameLayout root = new FrameLayout(activity) {
            @Override public void getWindowVisibleDisplayFrame(Rect frame) { frame.set(0, 0, getWidth(), getHeight()); }
        };
        final RtInputToolbar toolbar;
        int commits, mouseButtons, wheelUnits;
        Fixture() {
            activity.setContentView(root);
            toolbar = new RtInputToolbar(activity, root, this);
            layout(); toolbar.show(); layout();
        }
        void layout() {
            for (int i = 0; i < 3; i++) {
                measure(root, 1000, 500);
                toolbar.refreshLayout();
                shadowOf(Looper.getMainLooper()).idle();
            }
        }
        void click(String text) {
            View view = label(root, text);
            assertNotNull(text, view);
            assertTrue(text, view.isShown() && view.isEnabled());
            view.performClick();
        }
        @Override public void showKeyboard() {}
        @Override public void showFullKeyboard() {}
        @Override public void sendText(String value) {}
        @Override public void sendKeys(short[] keys) {}
        @Override public boolean remoteDesktop() { return true; }
        @Override public void sendMouseButton(byte button) { mouseButtons++; }
        @Override public void sendMouseHighResScroll(short amount) { wheelUnits += amount; }
        @Override public void showDiagnostics(HubStreamPage page) { page.message("实时指标"); }
        @Override public void showResolutionSettings(HubStreamPage page) {
            page.action("立即应用", () -> page.confirm("应用新分辨率？", "会短暂重连", "应用并重连", false, () -> commits++));
        }
        @Override public View warningSettings() { return new HubStreamWarnings(activity).inline(activity, () -> {}); }
        @Override public View mouseModes(Runnable changed) { return HubStreamPage.choiceList(activity, new String[]{"模式项"}, 0, index -> changed.run()); }
        @Override public void close() { toolbar.dispose(); controller.close(); }
    }

    private static Object field(Object instance, String name) {
        try { var field = instance.getClass().getDeclaredField(name); field.setAccessible(true); return field.get(instance); }
        catch (ReflectiveOperationException e) { throw new AssertionError(e); }
    }

    private static void measure(View view, int width, int height) {
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
        view.layout(0, 0, width, height);
    }

    private static TextView label(View root, String expected) {
        if (root instanceof TextView && expected.contentEquals(((TextView) root).getText())) return (TextView) root;
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int index = 0; index < group.getChildCount(); index++) {
                TextView found = label(group.getChildAt(index), expected);
                if (found != null) return found;
            }
        }
        return null;
    }
}
