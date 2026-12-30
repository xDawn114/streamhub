package com.limelight.streamhub;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.content.res.Configuration;
import android.widget.LinearLayout;
import android.widget.FrameLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;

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

    @Test public void landscapeQuickBarDockMovesAsOneShadowedSurfaceToEachEdge() {
        try (var fixture = new Fixture()) {
            fixture.activity.getResources().getConfiguration().orientation = Configuration.ORIENTATION_LANDSCAPE;
            HubQuickBarView quick = (HubQuickBarView) field(fixture.toolbar, "quickBar");
            View shell = (View) field(quick, "shell");
            LinearLayout bar = (LinearLayout) field(quick, "bar");
            HubOverlayPlacement.Box safe = new HubOverlayPlacement.Box(20, 30, 960, 600);
            var prefs = fixture.activity.getSharedPreferences("streamhub_controls", Activity.MODE_PRIVATE);
            for (String[] option : new String[][] { {"left", "20"}, {"right", "880"} }) {
                prefs.edit().putString("landscape_quick_bar_position", option[0]).commit();
                quick.layout(safe, true, false, false);
                assertEquals(LinearLayout.VERTICAL, bar.getOrientation());
                FrameLayout.LayoutParams bounds = (FrameLayout.LayoutParams) shell.getLayoutParams();
                assertEquals(Integer.parseInt(option[1]), bounds.leftMargin);
                FrameLayout.LayoutParams face = (FrameLayout.LayoutParams) bar.getLayoutParams();
                assertTrue(bounds.width > face.width);
                assertTrue(bounds.height > face.height);
                assertEquals(face.leftMargin, face.rightMargin);
                assertEquals(face.topMargin, face.bottomMargin);
                assertTrue(bar.getElevation() > 0);
            }
            prefs.edit().putString("landscape_quick_bar_position", "bottom").commit();
            quick.layout(safe, true, false, false);
            assertEquals(LinearLayout.HORIZONTAL, bar.getOrientation());
            assertEquals(30 + 600 - shell.getLayoutParams().height, ((FrameLayout.LayoutParams) shell.getLayoutParams()).topMargin);
            prefs.edit().remove("landscape_quick_bar_position").commit();
        }
    }

    @Test public void subpageAndItsConfirmationReturnWithoutClosingOrLosingScroll() {
        try (var fixture = new Fixture()) {
            fixture.click("协同与画面");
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
            assertTrue(label(fixture.root, "协同与画面").isShown());
            assertEquals(before, body.getScrollY());
            fixture.click("诊断");
            assertTrue(label(fixture.root, "实时指标").isShown());
            assertTrue(fixture.toolbar.collapseOrConsumeBack());
            assertTrue(label(fixture.root, "协同与画面").isShown());
            assertTrue(fixture.toolbar.collapseOrConsumeBack());
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1));
            assertFalse(label(fixture.root, "协同与画面").isShown());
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
            fixture.click("协同与画面");
            fixture.click("串流提示  ▾");
            assertTrue(label(fixture.root, "网络拥塞提示").isShown());
            fixture.click("面板展开方式 · 黑边展开  ▾");
            assertNull(label(fixture.root, "网络拥塞提示"));
            fixture.click("自由浮动");
            assertTrue(label(fixture.root, "面板展开方式 · 自由浮动  ▴").isShown());
            assertTrue(label(fixture.root, "协同与画面").isShown());
            fixture.click("操控");
            fixture.click("更多模式  ▾");
            assertTrue(label(fixture.root, "模式项").isShown());
            fixture.click("手势说明  ▾");
            assertNull(label(fixture.root, "模式项"));
            assertTrue(label(fixture.root, "操控").isShown());
            View help = (View) field(fixture.toolbar, "expandedInline");
            assertTrue(help.isShown());
            String note = ((TextView) help).getText().toString();
            assertTrue(note.contains("双指捏合缩放") && note.contains("双指滚动"));
            assertTrue(note.contains("单指上下滑动滚动") && note.contains("按住再移动拖拽"));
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

    @Test public void floatingMouseAndWheelShareTrackpadModeAndStopTogether() {
        try (var fixture = new Fixture()) {
            fixture.click("操控");
            assertNull(fixture.control("左键"));
            assertFalse(label(fixture.root, "悬浮鼠标").isShown());
            fixture.click("手势触控");
            assertTrue(fixture.gestureMode());
            assertFalse(label(fixture.root, "悬浮鼠标").isShown());
            fixture.click("触控板");
            fixture.click("悬浮鼠标");
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1));
            fixture.layout();
            fixture.control("展开悬浮鼠标").performClick();
            fixture.layout();
            fixture.control("左键").performClick();
            fixture.control("中键").performClick();
            fixture.control("右键").performClick();
            assertEquals(3, fixture.mouseButtons);
            View wheel = fixture.control("滚轮");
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
            fixture.click("操控");
            fixture.click("悬浮鼠标");
            fixture.toolbar.collapse();
            fixture.layout();
            assertFalse(wheel.isShown());
        }
    }

    @Test public void heldButtonDragsWithoutTapsAndReleasesOnceOnCancelOrPip() {
        try (var fixture = new Fixture()) {
            fixture.click("操控");
            fixture.click("触控板");
            fixture.click("悬浮鼠标");
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1));
            fixture.layout();
            fixture.control("展开悬浮鼠标").performClick();
            fixture.layout();
            View left = fixture.control("左键");
            assertSame(left.getParent(), fixture.control("滚轮").getParent());
            touch(left, MotionEvent.ACTION_DOWN);
            assertTrue(left.isPressed());
            assertEquals(1, fixture.downs);
            assertTrue(fixture.toolbar.dragHeldMouse(MotionEvent.obtain(10, 10, MotionEvent.ACTION_DOWN, 5, 20, 0)));
            assertTrue(fixture.toolbar.dragHeldMouse(MotionEvent.obtain(10, 12, MotionEvent.ACTION_MOVE, 15, 18, 0)));
            assertEquals(10, fixture.moveX, 0);
            assertEquals(-2, fixture.moveY, 0);
            touch(left, MotionEvent.ACTION_CANCEL);
            fixture.toolbar.releaseMouse();
            assertEquals(1, fixture.ups);
            assertFalse(left.isPressed());
            assertTrue(fixture.toolbar.dragHeldMouse(MotionEvent.obtain(10, 20, MotionEvent.ACTION_UP, 15, 18, 0)));
            assertFalse(fixture.toolbar.dragHeldMouse(MotionEvent.obtain(30, 30, MotionEvent.ACTION_DOWN, 5, 20, 0)));
            touch(left, MotionEvent.ACTION_DOWN);
            fixture.toolbar.setPictureInPicture(true);
            assertEquals(2, fixture.ups);
            assertEquals(0, fixture.mouseButtons);
        }
    }

    private static void touch(View view, int action) {
        MotionEvent event = MotionEvent.obtain(10, 20, action, 12, 12, 0);
        view.dispatchTouchEvent(event);
        event.recycle();
    }

    @Test public void quickBarRoutesKeysAndDownloadsButNotInPip() {
        try (var fixture = new Fixture()) {
            fixture.toolbar.collapse();
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1));
            fixture.layout();
            HubQuickBarView bar = (HubQuickBarView) field(fixture.toolbar, "quickBar");
            View keys = (View) field(bar, "keys");
            assertTrue(keys.isShown());
            fixture.controller.windowFocusChanged(false);
            label(keys, "复制").performClick();
            assertNull(fixture.chord);
            fixture.controller.windowFocusChanged(true);
            label(keys, "复制").performClick();
            assertArrayEquals(new short[] {(short)com.limelight.utils.KeyMapper.VK_LCONTROL, 'C'}, fixture.chord);
            View save = label(keys, "保存到本机");
            save.performClick();
            assertEquals(HubQuickBarModel.QUICK_SAVE, fixture.action);
            fixture.action = null;
            fixture.toolbar.setPictureInPicture(true);
            assertFalse(keys.isShown());
            save.performClick();
            assertNull(fixture.action);
        }
    }

    @Test public void transferAndClipboardRequireVisibleFocusedWritableControls() {
        for (String[] option : new String[][]{
                {"协同与画面", "上传文件", HubQuickBarModel.FILE},
                {"协同与画面", "发图片", HubQuickBarModel.IMAGE},
                {"协同与画面", "保存到本机", HubQuickBarModel.QUICK_SAVE},
                {"协同与画面", "最近传输", HubQuickBarModel.RECENT},
                {"操控", "发送剪贴板", "send"}, {"操控", "获取剪贴板", "get"}}) {
            try (var f = new Fixture()) {
                f.click(option[0]);
                f.layout();
                TextView item = label(f.root, option[1]);
                assertNotNull(item.getCompoundDrawablesRelative()[0]);
                f.controller.windowFocusChanged(false);
                item.performClick();
                assertNull(f.action);
                f.controller.windowFocusChanged(true);
                f.click("仅观看");
                assertFalse(item.isEnabled());
                item.performClick();
                assertNull(f.action);
                f.click("观看中");
                f.click(option[1]);
                assertEquals(option[2], f.action);
                assertNull(f.chord);
                f.action = null;
                f.toolbar.setPictureInPicture(true);
                item.performClick();
                assertNull(f.action);
            }
        }
    }

    @Test public void editorReplacesVisibleKeysWithoutSendingOrKeepingStaleButtons() {
        try (var f = new Fixture()) {
            f.click("快捷");
            f.layout();
            TextView old = label(f.root, "复制 · Ctrl+C");
            f.control("编辑常用组合").performClick();
            AlertDialog editor = ShadowAlertDialog.getLatestAlertDialog();
            old.performClick();
            assertNull(f.chord);
            label(editor.getWindow().getDecorView(), "复制 · Ctrl+C").performClick();
            AlertDialog form = ShadowAlertDialog.getLatestAlertDialog();
            View decor = form.getWindow().getDecorView();
            label(decor, "Shift").performClick();
            label(decor, "K").performClick();
            label(decor, "复制").setText("搜索命令");
            form.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            editor.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            f.layout();
            assertNull(f.chord);
            assertNull(label(f.root, "复制 · Ctrl+C"));
            old.performClick();
            assertNull(f.chord);
            f.controller.windowFocusChanged(true);
            f.click("搜索命令 · Ctrl+Shift+K");
            assertArrayEquals(new short[]{0xA2, 0xA0, 'K'}, f.chord);
            f.chord = null;
            f.control("编辑常用按键").performClick();
            editor = ShadowAlertDialog.getLatestAlertDialog();
            assertNotNull(label(editor.getWindow().getDecorView(), "常用按键 ▾"));
            editor.getButton(AlertDialog.BUTTON_NEUTRAL).performClick();
            form = ShadowAlertDialog.getLatestAlertDialog();
            label(form.getWindow().getDecorView(), "F 键").performClick();
            label(form.getWindow().getDecorView(), "F8").performClick();
            form.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            editor.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            f.layout();
            assertNull(f.chord);
            f.controller.windowFocusChanged(true);
            f.click("F8");
            assertArrayEquals(new short[]{0x77}, f.chord);
        }
    }

    @Test public void pinnedCombinationSurvivesReopeningAndNeverSendsOnHold() {
        try (var f = new Fixture()) {
            f.click("快捷");
            assertTrue(label(f.root, "保存 · Ctrl+S").performLongClick());
            assertNull(f.chord);
            TextView pinned = label(f.root, "★ 保存 · Ctrl+S");
            assertSame(pinned, ((ViewGroup) pinned.getParent()).getChildAt(0));
            assertEquals(1, HubQuickBarModel.loadMenu(f.activity).pinned);
        }
        try (var f = new Fixture()) {
            f.click("快捷");
            assertTrue(label(f.root, "★ 保存 · Ctrl+S").performLongClick());
            assertNull(f.chord);
            assertEquals(0, HubQuickBarModel.loadMenu(f.activity).pinned);
            f.click("保存 · Ctrl+S");
            assertArrayEquals(new short[]{0xA2, 'S'}, f.chord);
        }
    }

    @Test public void shortcutsRespectFocusViewOnlyAndPipAndCloseUnfinishedDrafts() {
        try (var f = new Fixture()) {
            f.click("快捷");
            f.layout();
            TextView combo = label(f.root, "粘贴 · Ctrl+V");
            TextView single = label(f.root, "回车");
            f.controller.windowFocusChanged(false);
            combo.performClick();
            single.performClick();
            assertNull(f.chord);
            f.controller.windowFocusChanged(true);
            f.click("仅观看");
            assertFalse(combo.isEnabled());
            assertFalse(single.isEnabled());
            combo.performClick();
            single.performClick();
            assertNull(f.chord);
            f.click("观看中");
            f.control("编辑常用按键").performClick();
            AlertDialog editor = ShadowAlertDialog.getLatestAlertDialog();
            editor.getButton(AlertDialog.BUTTON_NEUTRAL).performClick();
            AlertDialog form = ShadowAlertDialog.getLatestAlertDialog();
            f.toolbar.setPictureInPicture(true);
            shadowOf(Looper.getMainLooper()).idle();
            assertFalse(form.isShowing());
            assertFalse(editor.isShowing());
            assertFalse(HubQuickBarModel.prefs(f.activity).contains(HubQuickBarModel.MENU_PREF));
            combo.performClick();
            single.performClick();
            assertNull(f.chord);
        }
    }

    @Test public void customChordIsCollapsedAndResetsOnTabChange() {
        try (var f = new Fixture()) {
            f.click("快捷");
            assertNull(label(f.root, "清除修饰键"));
            f.click("自定义组合  ▾");
            f.click("Ctrl");
            android.widget.ToggleButton ctrl = (android.widget.ToggleButton) label(f.root, "Ctrl");
            assertTrue(ctrl.isChecked());
            f.click("操控");
            assertFalse(ctrl.isChecked());
            assertNull(label(f.root, "清除修饰键"));
            f.click("快捷");
            f.click("自定义组合  ▾");
            assertTrue(label(f.root, "清除修饰键").isShown());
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
        int commits, mouseButtons, wheelUnits, downs, ups;
        boolean gesture, trackpad, readOnly;
        float moveX, moveY;
        String action;
        short[] chord;
        Fixture() {
            activity.setContentView(root);
            toolbar = new RtInputToolbar(activity, root, this);
            layout(); controller.windowFocusChanged(true); toolbar.show(); layout();
        }
        void layout() {
            for (int i = 0; i < 3; i++) {
                measure(root, 1000, 500);
                toolbar.refreshLayout();
                shadowOf(Looper.getMainLooper()).idle();
            }
        }
        View control(String description) {
            var controls = new java.util.ArrayList<View>();
            root.findViewsWithText(controls, description, View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION);
            return controls.stream().filter(View::isShown)
                    .filter(v -> description.contentEquals(v.getContentDescription())).findFirst().orElse(null);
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
        @Override public void sendKeys(short[] keys) { chord = keys; }
        @Override public void quickTransfer(String value) { action = value; }
        @Override public void mouseButtonState(byte button, boolean down) { if (down) downs++; else ups++; }
        @Override public void moveHeldMouse(float x, float y) { moveX += x; moveY += y; }
        @Override public boolean remoteDesktop() { return true; }
        @Override public boolean viewOnly() { return readOnly; }
        @Override public void toggleViewOnly() { readOnly = !readOnly; }
        @Override public boolean trackpadMode() { return trackpad; }
        @Override public boolean gestureMode() { return gesture; }
        @Override public void setTrackpadMode(boolean enabled) { trackpad = enabled; gesture = false; }
        @Override public void setGestureMode() { gesture = true; trackpad = false; }
        @Override public void sendClipboard() { action = "send"; }
        @Override public void fetchClipboard() { action = "get"; }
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
