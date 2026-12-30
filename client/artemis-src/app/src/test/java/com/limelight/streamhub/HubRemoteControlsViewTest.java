package com.limelight.streamhub;

import static android.view.MotionEvent.*;
import static com.limelight.nvstream.input.MouseButtonPacket.BUTTON_LEFT;
import static com.limelight.nvstream.input.MouseButtonPacket.BUTTON_RIGHT;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Application;
import android.graphics.Insets;
import android.graphics.Point;
import android.graphics.Rect;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.TextView;
import com.limelight.utils.KeyMapper;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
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
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowAlertDialog;
import org.robolectric.shadows.ShadowSystemClock;
import org.robolectric.shadows.ShadowViewRootImpl;
import org.robolectric.util.ReflectionHelpers;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, manifest = Config.NONE, application = Application.class, qualifiers = "w400dp-h800dp-port-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
public class HubRemoteControlsViewTest implements RtInputToolbar.Callbacks {
    private ActivityController<Activity> controller;
    private FrameLayout root;
    private RtInputToolbar toolbar;
    private WindowInsets insets;
    private boolean viewOnly;
    private int obscured;
    private long downTime;
    private android.content.SharedPreferences preferences;
    private boolean hadLandscapeDock;
    private String landscapeDock;
    private boolean hadFloatingRight, floatingRight, hadFloatingEnabled, floatingEnabled;
    private boolean hadFloatingExpanded, floatingExpanded, hadFloatingLevel;
    private float floatingLevel;
    private final List<String> events = new ArrayList<>();

    @Before public void setUp() {
        controller = Robolectric.buildActivity(Activity.class).setup();
        Activity activity = controller.get();
        preferences = activity.getSharedPreferences("streamhub_controls", 0);
        hadLandscapeDock = preferences.contains("landscape_quick_bar_position");
        landscapeDock = preferences.getString("landscape_quick_bar_position", "left");
        hadFloatingRight = preferences.contains("floating_mouse_right");
        floatingRight = preferences.getBoolean("floating_mouse_right", false);
        hadFloatingLevel = preferences.contains("floating_mouse_level");
        floatingLevel = preferences.getFloat("floating_mouse_level", Float.NaN);
        hadFloatingEnabled = preferences.contains("floating_mouse_enabled");
        floatingEnabled = preferences.getBoolean("floating_mouse_enabled", false);
        hadFloatingExpanded = preferences.contains("floating_mouse_expanded");
        floatingExpanded = preferences.getBoolean("floating_mouse_expanded", false);
        root = new FrameLayout(activity) {
            @Override public WindowInsets getRootWindowInsets() { return insets; }
            @Override public void getWindowVisibleDisplayFrame(Rect frame) {
                int[] location = new int[2];
                getLocationOnScreen(location);
                frame.set(0, 0, getWidth(), getHeight() - obscured);
                frame.offset(location[0], location[1]);
            }
        };
        root.setMotionEventSplittingEnabled(true);
        View surface = new View(activity);
        surface.setOnTouchListener((view, event) -> toolbar.dragHeldMouse(event));
        root.addView(surface);
        activity.setContentView(root);
        controller.windowFocusChanged(true);
        preferences.edit().putBoolean("floating_mouse_right", false).remove("floating_mouse_level")
                .putBoolean("floating_mouse_enabled", true).putBoolean("floating_mouse_expanded", true).commit();
        toolbar = new RtInputToolbar(activity, root, this);
        ime(false, 0, 0);
    }

    @After public void tearDown() {
        if (toolbar != null) toolbar.dispose();
        controller.close();
        if (hadLandscapeDock) preferences.edit().putString("landscape_quick_bar_position", landscapeDock).commit();
        else preferences.edit().remove("landscape_quick_bar_position").commit();
        var state = preferences.edit();
        if (hadFloatingRight) state.putBoolean("floating_mouse_right", floatingRight);
        else state.remove("floating_mouse_right");
        if (hadFloatingLevel) state.putFloat("floating_mouse_level", floatingLevel);
        else state.remove("floating_mouse_level");
        if (hadFloatingEnabled) state.putBoolean("floating_mouse_enabled", floatingEnabled);
        else state.remove("floating_mouse_enabled");
        if (hadFloatingExpanded) state.putBoolean("floating_mouse_expanded", floatingExpanded);
        else state.remove("floating_mouse_expanded");
        state.commit();
    }

    @Test public void floatingImeMovesOnlyTheBarAwayFromTheLowerKeyboard() {
        View keyboard = button("键盘");
        View image = button("图片");
        Rect original = bounds(keyboard);
        Rect imageAtRest = bounds(image);
        assertSame(keyboard.getParent(), image.getParent());
        assertEquals(48, imageAtRest.width());
        assertTrue(image.getGlobalVisibleRect(new Rect()));
        Rect mouse = bounds(button("左键"));
        tap(keyboard);
        ime(true, 0, 0);
        assertSame(keyboard, button("收起"));
        assertTrue(bounds(keyboard).bottom <= root.getHeight() / 2);
        assertEquals(mouse, bounds(button("左键")));
        assertControlsSeparate();
        assertSame(image, button("图片"));
        assertEquals(original.left, bounds(keyboard).left);
        assertEquals(imageAtRest.left, bounds(image).left);
        assertTrue(image.getGlobalVisibleRect(new Rect()));
        Rect file = new Rect();
        assertTrue(button("文件").getGlobalVisibleRect(file));
        assertEquals(button("文件").getWidth(), file.width());
        tap(keyboard);
        toolbar.show();
        settle();
        assertFalse(keyboard.isShown());
        tap(button("收起键盘"));
        settle();
        ime(false, 0, 0);
        assertSame(keyboard, button("键盘"));
        assertEquals(original, bounds(keyboard));
        assertEquals(imageAtRest, bounds(image));
        assertTrue(button("复制").getGlobalVisibleRect(new Rect()));
        assertEquals(List.of("show", "hide", "hide"), events);
    }

    @Test @Config(qualifiers = "w1238dp-h826dp-land-mdpi")
    public void floatingTabletImeHasItsOwnDraggablePositionAndLeavesTransfersReachable() {
        preferences.edit().putString("landscape_quick_bar_position", "bottom").commit();
        toolbar.refreshLayout();
        settle();
        dragHandle("≡", 240, 0);
        Rect normal = bounds(button("键盘"));
        Rect lowerKeyboard = new Rect(480, 524, 1210, 816);
        assertTrue(Rect.intersects(lowerKeyboard, bounds(button("图片"))));
        ime(true, 0, 0);
        for (String name : List.of("图片", "文件", "保存到本机")) {
            assertFalse(Rect.intersects(lowerKeyboard, bounds(button(name))));
            assertTrue(button(name).getGlobalVisibleRect(new Rect()));
        }
        Rect floating = bounds(button("收起"));
        dragHandle("≡", 0, 96);
        floating.offset(0, 96);
        assertEquals(floating, bounds(button("收起")));
        assertControlsSeparate();
        ime(true, 322, 0);
        assertTrue(bounds(button("收起")).bottom <= root.getHeight() - 322);
        ime(true, 0, 0);
        assertEquals(floating, bounds(button("收起")));
        ime(false, 0, 0);
        assertEquals(normal, bounds(button("键盘")));
        assertTrue(events.isEmpty());
    }

    @Test public void changingImeDuringGripDragCannotMoveOrFoldTheNewBar() {
        Point point = center(button("≡"));
        Rect normal = bounds(button("键盘"));
        touch(ACTION_DOWN, point);
        point.offset(0, -64);
        touch(ACTION_MOVE, point);
        ime(true, 0, 0);
        Rect floating = bounds(button("收起"));
        point.offset(0, -30);
        touch(ACTION_MOVE, point);
        touch(ACTION_UP, point);
        settle();
        assertEquals(floating, bounds(button("收起")));
        ime(false, 0, 0);
        normal.offset(0, -64);
        assertEquals(normal, bounds(button("键盘")));
        assertTrue(events.isEmpty());
    }

    @Test public void switchingImeDuringAPressCancelsThePreviousShortcut() {
        Point point = center(button("复制"));
        touch(ACTION_DOWN, point);
        ime(true, 0, 0);
        waitForLongPress();
        touch(ACTION_UP, point);
        settle();
        assertNull(ShadowAlertDialog.getLatestAlertDialog());
        assertTrue(events.toString(), events.isEmpty());
    }

    @Test public void dockedImeUsesTheTighterBoundaryOnceAndRestoresMouseAndBar() {
        View keyboard = button("键盘");
        Rect bar = bounds(keyboard), mouse = bounds(button("右键")), wheel = bounds(button("滚轮"));
        ime(true, 260, 0);
        assertEquals(bar.bottom - 260, bounds(button("收起")).bottom);
        assertEquals(mouse.bottom - 260, bounds(button("右键")).bottom);
        assertEquals(wheel.bottom - 260, bounds(button("滚轮")).bottom);
        ime(true, 260, 290);
        assertEquals(bar.bottom - 290, bounds(keyboard).bottom);
        assertTrue(bounds(button("右键")).bottom <= bounds(keyboard).top);
        assertTrue(bounds(button("滚轮")).bottom <= bounds(keyboard).top);
        ime(false, 0, 0);
        assertEquals(bar, bounds(button("键盘")));
        assertEquals(mouse, bounds(button("右键")));
        assertEquals(wheel, bounds(button("滚轮")));
    }

    @Test @Config(qualifiers = "w800dp-h360dp-land-mdpi")
    public void landscapeFrameShrinkAloneChangesBothKeyboardActions() {
        int covered = root.getHeight() - 140;
        ime(false, 0, covered);
        View keyboard = button("收起");
        assertTrue(bounds(keyboard).bottom <= 140);
        tap(keyboard);
        toolbar.show();
        settle();
        View footer = button("收起键盘");
        assertTrue(bounds(footer).bottom <= 140);
        tap(footer);
        settle();
        ime(false, 0, 0);
        tap(button("键盘"));
        assertEquals(List.of("hide", "hide", "show"), events);
    }

    @Test public void textEditorStaysAtTheTopAndFitsAboveADockedIme() {
        ime(true, 0, 0);
        toolbar.showTextDialog();
        settle();
        AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
        assertTrue(dialog.isShowing());
        assertEquals(Gravity.TOP, dialog.getWindow().getAttributes().gravity & Gravity.VERTICAL_GRAVITY_MASK);
        EditText text = (EditText) dialog.getCurrentFocus();
        int expanded = text.getHeight();
        ime(true, root.getHeight() - 260, 0);
        dialog.getWindow().getDecorView().getViewTreeObserver().dispatchOnGlobalLayout();
        settle();
        assertTrue(text.getHeight() < expanded);
        ime(true, 0, 0);
        dialog.getWindow().getDecorView().getViewTreeObserver().dispatchOnGlobalLayout();
        settle();
        assertEquals(expanded, text.getHeight());
        dialog.dismiss();
        settle();
        assertEquals(List.of("hide"), events);
    }

    @Test public void holdingShortcutEditsInPlaceAndUpDoesNotSendTheChord() {
        View copy = button("复制");
        holdToEdit(copy);
        tap(copy);
        assertEquals(List.of(Arrays.toString(new short[] {(short) KeyMapper.VK_LCONTROL, 'C'})), events);
    }

    @Test public void holdingTransferAfterImeScrollDoesNotSendAnImage() {
        ime(true, 0, 0);
        View image = button("图片");
        holdToEdit(image);
        tap(image);
        assertEquals(List.of(HubQuickBarModel.IMAGE), events);
    }

    private void openTransferPanel() {
        tap(menuEntry());
        settle();
        tap(button("协同与画面"));
        settle();
    }

    @Test public void sendImageRoutesOnceFromPanelBarAndMenu() {
        assertTransferRoutes("发图片", "图片", HubQuickBarModel.IMAGE);
    }

    @Test public void uploadFileRoutesOnceFromPanelBarAndMenu() {
        assertTransferRoutes("上传文件", "文件", HubQuickBarModel.FILE);
    }

    @Test public void saveToDeviceRoutesOnceFromPanelBarAndMenu() {
        assertTransferRoutes("保存到本机", "保存到本机", HubQuickBarModel.QUICK_SAVE);
    }

    private void assertTransferRoutes(String panelLabel, String shortcut, String action) {
        openTransferPanel();
        View panelButton = button(panelLabel);
        tap(panelButton);
        panelButton.performClick();
        settle();
        assertEquals(panelLabel, List.of(action), events);
        assertFalse(panelButton.isShown());
        panelButton.performClick(); // A late callback from the collapsed panel must be inert.
        ime(true, 0, 0);
        assertEquals(panelLabel, List.of(action), events);
        events.clear();

        View key = button(shortcut);
        tap(key);
        settle();
        assertEquals(shortcut, List.of(action), events);
        events.clear();

        AlertDialog menu = focusedMenu();
        key.performClick();
        selectMore(menu, shortcut);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(180));
        assertTrue(events.toString(), events.isEmpty());
        controller.windowFocusChanged(true);
        assertEquals(shortcut, List.of(action), events);
        controller.windowFocusChanged(false);
        controller.windowFocusChanged(true);
        settle();
        assertEquals(shortcut, List.of(action), events);
    }

    @Test public void queuedTransfersCannotRunUnderMoreBeforeWindowFocusLoss() {
        ime(true, 0, 0);
        for (String label : List.of("图片", "文件", "保存到本机")) {
            Point point = center(button(label));
            int before = events.size();
            touch(ACTION_DOWN, point);
            touch(ACTION_UP, point);
            assertEquals(before, events.size());
            button("⋯").performClick();
            AlertDialog menu = ShadowAlertDialog.getLatestAlertDialog();
            assertTrue(menu.isShowing());
            assertTrue(controller.get().hasWindowFocus());
            settle();
            assertTrue(menu.isShowing());
            menu.dismiss();
            settle();
        }
        assertTrue(events.toString(), events.isEmpty());
    }

    @Test public void viewOnlyCancelsQueuedShortcutTapsEvenIfControlReturnsBeforeDispatch() {
        ime(true, 0, 0);
        for (String label : List.of("图片", "文件", "保存到本机")) {
            View key = button(label);
            Point point = center(key);
            touch(ACTION_DOWN, point);
            touch(ACTION_UP, point);
            viewOnly = true;
            toolbar.refreshLayout();
            assertFalse(key.isShown());
            viewOnly = false;
            toolbar.refreshLayout();
            settle();
            assertTrue(label, key.isShown());
            assertTrue(label, events.isEmpty());
        }
    }

    @Test public void panelTransfersIgnoreLostFocusAndViewOnlyUntilANewTap() {
        openTransferPanel();
        List<View> transfers = List.of(button("发图片"), button("上传文件"), button("保存到本机"));
        controller.windowFocusChanged(false);
        for (View item : transfers) item.performClick();
        controller.windowFocusChanged(true);
        settle();
        assertTrue(events.toString(), events.isEmpty());

        tap(button("仅观看"));
        assertTrue(viewOnly);
        for (View item : transfers) {
            assertFalse(item.isEnabled());
            item.performClick();
        }
        tap(button("观看中"));
        settle();
        assertTrue(events.toString(), events.isEmpty());
        for (View item : transfers) assertTrue(item.isEnabled());
        tap(button("上传文件"));
        assertEquals(List.of(HubQuickBarModel.FILE), events);
    }

    private void chooseMore(String name) {
        tap(button("⋯"));
        selectMore(ShadowAlertDialog.getLatestAlertDialog(), name);
    }

    private void selectMore(AlertDialog menu, String name) {
        assertTrue(menu.isShowing());
        for (int i = 0; i < menu.getListView().getCount(); i++) {
            if (name.equals(menu.getListView().getItemAtPosition(i))) {
                menu.getListView().performItemClick(null, i, i);
                assertFalse(menu.isShowing());
                return;
            }
        }
        fail("missing menu entry " + name);
    }

    private AlertDialog focusedMenu() {
        tap(button("⋯"));
        AlertDialog menu = ShadowAlertDialog.getLatestAlertDialog();
        controller.windowFocusChanged(false);
        View decor = menu.getWindow().getDecorView();
        ShadowViewRootImpl window = Shadow.extract(decor.getParent());
        window.callWindowFocusChanged(true);
        shadowOf(Looper.getMainLooper()).idle();
        assertTrue(decor.hasWindowFocus());
        assertFalse(controller.get().hasWindowFocus());
        return menu;
    }

    private void dismissFocusedMenu(String name) {
        selectMore(focusedMenu(), name);
        // Drain dismissal and all immediate posts before returning focus to the player.
        shadowOf(Looper.getMainLooper()).idle();
        assertTrue(events.toString(), events.isEmpty());
    }

    @Test public void menuRecentWaitsForPlayerFocusAndRunsOnce() {
        dismissFocusedMenu("最近传输");
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(180));
        assertTrue(events.isEmpty());
        controller.windowFocusChanged(true);
        assertEquals(List.of(HubQuickBarModel.RECENT), events);
        controller.windowFocusChanged(false);
        controller.windowFocusChanged(true);
        settle();
        assertEquals(List.of(HubQuickBarModel.RECENT), events);
    }

    @Test public void menuCameraWaitsForPlayerFocus() {
        dismissFocusedMenu("拍照");
        controller.windowFocusChanged(true);
        assertEquals(List.of(HubQuickBarModel.CAMERA), events);
    }

    @Test public void menuLateReturnCannotLaunchCamera() {
        dismissFocusedMenu("拍照");
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        controller.windowFocusChanged(true);
        assertTrue(events.isEmpty());
    }

    @Test public void menuStalledDispatchCannotBeatQueuedTimeout() {
        chooseMore("拍照");
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1));
        shadowOf(Looper.getMainLooper()).idle();
        assertTrue(events.isEmpty());
    }

    @Test public void menuUnfocusedSourceCannotUseEvenAnImmediateFocusReturn() {
        controller.windowFocusChanged(false);
        chooseMore("剪贴板");
        controller.windowFocusChanged(true);
        assertTrue(events.isEmpty());
    }

    @Test public void menuNewFocusLossRetiresQueuedActionBeforeDispatch() {
        chooseMore("剪贴板");
        // ActivityController drains posted work first, so notify listeners in this same turn.
        for (boolean focused : new boolean[] {false, true}) {
            ReflectionHelpers.callInstanceMethod(root.getViewTreeObserver(), "dispatchOnWindowFocusChange",
                    ReflectionHelpers.ClassParameter.from(boolean.class, focused));
        }
        settle();
        assertTrue(events.isEmpty());
    }

    @Test public void menuOwnerDismissListenerRunsBeforeAction() {
        tap(button("⋯"));
        AlertDialog menu = ShadowAlertDialog.getLatestAlertDialog();
        menu.setOnDismissListener(d -> events.add("dismissed"));
        selectMore(menu, "拍照");
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals(List.of("dismissed", HubQuickBarModel.CAMERA), events);
    }

    @Test public void menuPauseCancelsEvenWhenResumedImmediately() {
        dismissFocusedMenu("最近传输");
        controller.pause().resume();
        controller.windowFocusChanged(true);
        assertTrue(events.isEmpty());
    }

    @Test public void menuClickDeliveredAfterPauseCannotRunOnResume() {
        AlertDialog menu = focusedMenu();
        controller.pause();
        selectMore(menu, "拍照");
        controller.resume().windowFocusChanged(true);
        assertTrue(events.isEmpty());
    }

    @Test public void menuReadOnlyTransitionCancelsEvenWhenInputIsRestored() {
        for (String name : List.of("拍照", "图片", "文件", "保存到本机")) {
            dismissFocusedMenu(name);
            viewOnly = true;
            toolbar.refreshLayout();
            viewOnly = false;
            toolbar.refreshLayout();
            assertTrue(button("⋯").isShown());
            controller.windowFocusChanged(true);
            settle();
            assertTrue(name, events.isEmpty());
        }
    }

    @Test public void menuReplacementWhileWaitingRetiresOldAction() {
        dismissFocusedMenu("拍照");
        button("⋯").performClick();
        ShadowAlertDialog.getLatestAlertDialog().dismiss();
        controller.windowFocusChanged(true);
        assertTrue(events.isEmpty());
    }

    @Test public void menuFinishWhileWaitingRetiresOldAction() {
        dismissFocusedMenu("最近传输");
        controller.get().finish();
        controller.windowFocusChanged(true);
        assertTrue(events.isEmpty());
    }

    @Test public void menuDispatchesOnlyOnceAfterDismissalToFocusedPlayer() {
        controller.windowFocusChanged(true);
        chooseMore("保存到本机");
        assertTrue(events.isEmpty());
        settle();
        chooseMore("剪贴板");
        settle();
        assertEquals(List.of(HubQuickBarModel.QUICK_SAVE, HubQuickBarModel.CLIPBOARD), events);
    }

    @Test public void menuNeverDownloadsWhenAnotherWindowTakesFocusOrReplaysOnReturn() {
        controller.windowFocusChanged(false);
        chooseMore("保存到本机");
        settle();
        controller.windowFocusChanged(true);
        settle();
        assertTrue(events.toString(), events.isEmpty());
    }

    @Test public void menuNeverReadsClipboardAfterLosingFocus() {
        controller.windowFocusChanged(false);
        chooseMore("剪贴板");
        settle();
        assertTrue(events.toString(), events.isEmpty());
    }

    @Test public void anotherMenuSupersedesPendingPicker() {
        controller.windowFocusChanged(true);
        chooseMore("文件");
        button("⋯").performClick();
        settle();
        assertTrue(ShadowAlertDialog.getLatestAlertDialog().isShowing());
        assertTrue(events.toString(), events.isEmpty());
    }

    @Test public void directTransferDoesNotRunIfFocusIsLostBeforeClickDispatch() {
        ime(true, 0, 0);
        controller.windowFocusChanged(false);
        button("图片").performClick();
        settle();
        assertTrue(events.toString(), events.isEmpty());
    }

    @Test public void disposedMenuNeverLaunchesPicker() {
        controller.windowFocusChanged(true);
        chooseMore("图片");
        toolbar.dispose();
        toolbar = null;
        settle();
        assertTrue(events.toString(), events.isEmpty());
    }

    @Test public void cancelledShortcutNeverOpensAnEditorOrSendsKeys() {
        Point point = center(button("复制"));
        touch(ACTION_DOWN, point);
        touch(ACTION_CANCEL, point);
        waitForLongPress();
        assertNull(ShadowAlertDialog.getLatestAlertDialog());
        assertTrue(events.isEmpty());
    }

    @Test public void hidingBarCancelsLongPressAndRestoringItDoesNotReplayTheTap() {
        Point point = center(button("复制"));
        touch(ACTION_DOWN, point);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ViewConfiguration.getTapTimeout() + 20));
        toolbar.setPictureInPicture(true);
        waitForLongPress();
        assertNull(ShadowAlertDialog.getLatestAlertDialog());
        toolbar.setPictureInPicture(false);
        touch(ACTION_UP, point);
        settle();
        assertTrue(events.toString(), events.isEmpty());
    }

    @Test public void hidingBarBeforeKeyboardReleaseDoesNotShowIme() {
        Point point = center(button("键盘"));
        touch(ACTION_DOWN, point);
        toolbar.setPictureInPicture(true);
        touch(ACTION_UP, point);
        settle();
        assertTrue(events.toString(), events.isEmpty());
    }

    @Test public void bothButtonsReleaseExactlyOnceOnCancelAndWhenHidden() {
        for (byte code : new byte[] {BUTTON_LEFT, BUTTON_RIGHT}) {
            View key = button(code == BUTTON_LEFT ? "左键" : "右键");
            Point point = center(key);
            touch(ACTION_DOWN, point);
            assertTrue(key.isPressed());
            touch(ACTION_CANCEL, point);
            assertFalse(key.isPressed());
            assertEquals(List.of("down " + code, "up " + code), events);
            events.clear();

            touch(ACTION_DOWN, point);
            toolbar.setPictureInPicture(true);
            assertFalse(key.isShown());
            assertFalse(key.isPressed());
            assertEquals(List.of("down " + code, "up " + code), events);
            touch(ACTION_UP, point);
            toolbar.releaseMouse();
            assertEquals(2, events.size());
            toolbar.setPictureInPicture(false);
            settle();
            events.clear();
        }
    }

    @Test public void imeShrinkingTheMouseReleasesHeldInputsAndKeepsEveryTarget() {
        View right = button("右键"), wheel = button("滚轮");
        Point key = center(right), scroll = center(wheel);
        touch(ACTION_DOWN, key);
        touch(ACTION_POINTER_DOWN | (1 << ACTION_POINTER_INDEX_SHIFT), key, scroll);
        assertTrue(right.isPressed() && wheel.isPressed());
        ime(true, root.getHeight() - 210, 0);
        assertTrue(right.isShown() && wheel.isShown());
        assertControlsSeparate();
        assertEquals(bounds((View) wheel.getParent()).height()
                        - bounds(button("收起悬浮鼠标")).height(),
                bounds(wheel).height());
        assertEquals(bounds(right).bottom, bounds(wheel).bottom);
        assertFalse(right.isPressed());
        assertFalse(wheel.isPressed());
        assertEquals(List.of("down " + BUTTON_RIGHT, "up " + BUTTON_RIGHT), events);
        touch(ACTION_CANCEL, key, scroll);
        ime(false, 0, 0);
        assertTrue(right.isShown() && wheel.isShown());
        assertEquals(2, events.size());
    }

    @Test public void wholeMouseReleasesOnlyWhenTouchTargetsMove() {
        View left = button("左键"), wheel = button("滚轮");
        Point key = center(left), scroll = center(wheel);
        touch(ACTION_DOWN, key);
        touch(ACTION_POINTER_DOWN | (1 << ACTION_POINTER_INDEX_SHIFT), key, scroll);
        ime(true, 0, 0);
        assertControlsSeparate();
        assertTrue(left.isPressed() && wheel.isPressed());
        assertEquals(List.of("down " + BUTTON_LEFT), events);
        ime(true, 180, 0);
        assertTrue(left.isShown() && wheel.isShown());
        assertNotEquals(key, center(left));
        assertNotEquals(scroll, center(wheel));
        assertFalse(left.isPressed());
        assertFalse(wheel.isPressed());
        scroll.offset(0, -20);
        touch(ACTION_MOVE, key, scroll);
        touch(ACTION_CANCEL, key, scroll);
        assertEquals(List.of("down " + BUTTON_LEFT, "up " + BUTTON_LEFT), events);
    }

    @Test @Config(qualifiers = "w800dp-h360dp-land-mdpi")
    public void singleFreeRowKeepsWheelReachableAndCancelsOnReflow() {
        ime(true, root.getHeight() - 120, 0);
        View wheel = button("滚轮");
        assertControlsSeparate();
        Rect hit = bounds(wheel);
        assertTrue(hit.width() >= 48 && hit.height() >= 48);
        assertTrue(hit.bottom <= bounds(button("收起")).top);
        assertEquals(bounds(button("右键")).right, hit.left);
        assertEquals(bounds(button("收起悬浮鼠标")).top, hit.top);
        Point scroll = center(wheel);
        touch(ACTION_DOWN, scroll);
        scroll.offset(0, -10);
        touch(ACTION_MOVE, scroll);
        touch(ACTION_CANCEL, scroll);
        assertFalse(wheel.isPressed());
        touch(ACTION_DOWN, scroll);
        assertTrue(wheel.isPressed());
        ime(false, 0, root.getHeight() - 160);
        assertFalse(wheel.isPressed());
        assertEquals(48, bounds(wheel).height());
        assertFalse(Rect.intersects(bounds(wheel), bounds(button("收起悬浮鼠标"))));
        assertControlsSeparate();
        scroll.offset(0, -10);
        touch(ACTION_MOVE, scroll);
        touch(ACTION_UP, scroll);
        ime(false, 0, 0);
        assertEquals(96, bounds(wheel).height());
        assertControlsSeparate();
        assertEquals(List.of("scroll 60"), events);
    }

    @Test public void scrollingWithAnotherFingerDoesNotReleaseOrMoveTheHeldMouse() {
        View right = button("右键"), wheel = button("滚轮");
        Point key = center(right), scroll = center(wheel);
        touch(ACTION_DOWN, key);
        touch(ACTION_POINTER_DOWN | (1 << ACTION_POINTER_INDEX_SHIFT), key, scroll);
        scroll.offset(0, -15);
        touch(ACTION_MOVE, key, scroll);
        scroll.offset(0, 6);
        touch(ACTION_MOVE, key, scroll);
        touch(ACTION_POINTER_UP | (1 << ACTION_POINTER_INDEX_SHIFT), key, scroll);
        assertFalse(wheel.isPressed());
        assertTrue(right.isPressed());
        touch(ACTION_UP, key);
        assertEquals(List.of("down " + BUTTON_RIGHT, "scroll 90", "scroll -36", "up " + BUTTON_RIGHT), events);
    }

    @Test public void splitSurfacePointerSendsIncrementalDragAndCancelEndsTheHold() {
        View left = button("左键");
        Point key = center(left), finger = new Point(160, 160);
        touch(ACTION_DOWN, key);
        touch(ACTION_POINTER_DOWN | (1 << ACTION_POINTER_INDEX_SHIFT), key, finger);
        finger.offset(17, -4);
        touch(ACTION_MOVE, key, finger);
        finger.offset(-5, 8);
        touch(ACTION_MOVE, key, finger);
        touch(ACTION_CANCEL, key, finger);
        assertFalse(left.isPressed());
        assertEquals(List.of("down " + BUTTON_LEFT, "move 17.0 -4.0", "move -5.0 8.0", "up " + BUTTON_LEFT), events);
    }

    @Test public void draggingMouseMovesWheelAndAllButtonsButNotTheShortcutBar() {
        View key = button("左键"), wheel = button("滚轮"), bar = button("键盘");
        Rect mouseStart = bounds(key), wheelStart = bounds(wheel), barStart = bounds(bar);
        Rect panel = bounds((View) key.getParent());
        dragHandle("收起悬浮鼠标", 142, -96);
        int dx = root.getWidth() - 8 - panel.right;
        mouseStart.offset(dx, -96);
        wheelStart.offset(dx, -96);
        assertEquals(mouseStart, bounds(key));
        assertEquals(wheelStart, bounds(wheel));
        assertEquals(barStart, bounds(bar));
        assertControlsSeparate();
        dragHandle("≡", 0, -360);
        barStart.offset(0, -360);
        assertEquals(barStart, bounds(bar));
        assertEquals(mouseStart, bounds(key));
        assertEquals(wheelStart, bounds(wheel));
        assertTrue(events.isEmpty());
    }

    @Test public void overlappingTheMouseMovesTheWholePanelOnlyUntilTheBarLeaves() {
        dragHandle("收起悬浮鼠标", 70, -96);
        Rect mouse = bounds(button("左键")), wheel = bounds(button("滚轮")), bar = bounds(button("键盘"));
        int dy = mouse.centerY() - bar.centerY();
        dragHandle("≡", 0, dy);
        assertControlsSeparate();
        Rect shifted = bounds(button("左键"));
        assertNotEquals(mouse, shifted);
        Rect expected = new Rect(wheel);
        expected.offset(shifted.left - mouse.left, shifted.top - mouse.top);
        assertEquals(expected, bounds(button("滚轮")));
        bar.offset(0, dy);
        assertEquals(bar, bounds(button("键盘")));
        dragHandle("≡", 0, -dy);
        assertControlsSeparate();
        assertEquals(mouse, bounds(button("左键")));
        assertEquals(wheel, bounds(button("滚轮")));
        assertTrue(events.isEmpty());
    }

    @Test public void movingTheShortcutBarAboveAFloatingImeKeepsItsButtonsTappable() {
        ime(true, 0, 0);
        dragHandle("≡", 0, -80);
        tap(button("收起"));
        assertEquals(List.of("hide"), events);
        assertControlsSeparate();
        tap(button("左键"));
        assertEquals(List.of("hide", "down " + BUTTON_LEFT, "up " + BUTTON_LEFT), events);
    }

    @Test public void draggedAndReopenedMouseKeepsWheelBesideTheKeys() {
        View wheel = button("滚轮");
        tap(button("收起悬浮鼠标"));
        settle();
        assertFalse(wheel.isShown());
        dragHandle("展开悬浮鼠标", 260, -80);
        Rect dock = bounds(button("展开悬浮鼠标"));
        assertEquals(root.getWidth() - 8, dock.right);
        tap(button("展开悬浮鼠标"));
        settle();
        assertSame(wheel, button("滚轮"));
        assertEquals(dock.bottom, bounds((View) wheel.getParent()).bottom);
        assertEquals(bounds(button("右键")).right, bounds(wheel).left);
        tap(button("右键"));
        Point scroll = center(button("滚轮"));
        touch(ACTION_DOWN, scroll);
        scroll.offset(0, -10);
        touch(ACTION_MOVE, scroll);
        touch(ACTION_UP, scroll);
        assertEquals(List.of("down " + BUTTON_RIGHT, "up " + BUTTON_RIGHT, "scroll 60"), events);
        assertControlsSeparate();
    }

    @Test public void dockedKeyboardCannotPutTheWheelOnTopOfTheMenu() {
        Rect wheel = bounds(button("滚轮"));
        ime(true, root.getHeight() - 266, 0);
        assertControlsSeparate();
        ime(false, 0, 0);
        assertEquals(wheel, bounds(button("滚轮")));
        ime(true, root.getHeight() - 266, 0);
        tap(menuEntry());
        settle();
        assertNotNull(button("收起键盘"));
        assertTrue(events.isEmpty());
    }

    @Test @Config(qualifiers = "w800dp-h360dp-land-mdpi")
    public void shallowViewportKeepsWheelAndBothNeighborsAccessible() {
        ime(false, 0, root.getHeight() - 180);
        View wheel = button("滚轮");
        assertControlsSeparate();
        assertEquals(bounds((View) wheel.getParent()).height() - bounds(button("收起悬浮鼠标")).height(),
                bounds(wheel).height());
        assertEquals(bounds(button("右键")).right, bounds(wheel).left);
        assertEquals(bounds(button("收起悬浮鼠标")).top, bounds(wheel).bottom);
        Point scroll = center(wheel);
        touch(ACTION_DOWN, scroll);
        scroll.offset(0, -10);
        touch(ACTION_MOVE, scroll);
        touch(ACTION_UP, scroll);
        assertEquals(List.of("scroll 60"), events);
    }

    @Test @Config(qualifiers = "w800dp-h360dp-land-mdpi")
    public void shallowLandscapeAnchorsTheBarToLeaveRoomForTheMenuAndMouse() {
        ime(true, root.getHeight() - 120, 0);
        dragHandle("≡", 0, -28);
        assertControlsSeparate();
        tap(button("收起"));
        assertEquals(List.of("hide"), events);
    }

    @Test @Config(qualifiers = "w900dp-h480dp-land-mdpi")
    public void sideGripMovesBothAxesWithoutClickAndRemembersEachDockSeparately() {
        preferences.edit().putString("landscape_quick_bar_position", "left").commit();
        toolbar.refreshLayout();
        settle();
        Rect initial = bounds(button("≡"));
        dragHandle("≡", 226, 14);
        Rect moved = bounds(button("≡"));
        assertEquals(initial.left + 226, moved.left);
        assertEquals(initial.top + 14, moved.top);
        assertTrue(button("键盘").isShown());
        assertTrue(events.isEmpty());
        preferences.edit().putString("landscape_quick_bar_position", "right").commit();
        toolbar.refreshLayout();
        settle();
        Rect right = bounds(button("≡"));
        assertTrue(right.left > root.getWidth() / 2);
        dragHandle("≡", -140, -12);
        assertEquals(right.left - 140, bounds(button("≡")).left);
        preferences.edit().putString("landscape_quick_bar_position", "left").commit();
        toolbar.dispose();
        toolbar = new RtInputToolbar(controller.get(), root, this);
        toolbar.refreshLayout();
        settle();
        assertEquals(moved, bounds(button("≡")));
        tap(button("≡"));
        settle();
        assertNull(find(root, "键盘"));
        assertTrue(bounds(button("≡")).width() >= 48);
        tap(button("≡"));
        settle();
        assertEquals(moved, bounds(button("≡")));
        assertTrue(events.isEmpty());
    }

    @Test @Config(qualifiers = "w780dp-h360dp-land-mdpi")
    public void shortPhoneSideBarLeavesRoomToMoveAndClampsWithoutLosingItsAnchor() {
        preferences.edit().putString("landscape_quick_bar_position", "left").commit();
        toolbar.refreshLayout();
        settle();
        Rect origin = bounds(button("≡"));
        assertEquals(6 * 48, bounds((View) button("≡").getParent()).height());
        dragHandle("≡", 90, -100);
        Rect moved = bounds(button("≡"));
        assertTrue(moved.top < origin.top && moved.top >= 8);
        assertEquals(origin.left + 90, moved.left);
        ime(true, 160, 160);
        ime(false, 0, 0);
        assertEquals(moved, bounds(button("≡")));
        assertTrue(events.isEmpty());
    }

    @Test @Config(qualifiers = "w900dp-h480dp-land-mdpi")
    public void sideQuickBarScrollRangeEndsOnWholeShortcutRows() {
        preferences.edit().putString("landscape_quick_bar_position", "left").commit();
        root.measure(View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(480, View.MeasureSpec.EXACTLY));
        root.layout(0, 0, 900, 480);
        toolbar.refreshLayout();
        settle();

        HubQuickBarView quickBar = ReflectionHelpers.getField(toolbar, "quickBar");
        android.widget.ScrollView shortcuts = ReflectionHelpers.getField(quickBar, "verticalScroll");
        assertTrue(shortcuts.getHeight() > 0);
        int rowHeight = 48;
        assertEquals(shortcuts.getHeight() % rowHeight, shortcuts.getPaddingBottom());
        int viewport = shortcuts.getHeight() - shortcuts.getPaddingTop() - shortcuts.getPaddingBottom();
        int scrollRange = Math.max(0, shortcuts.getChildAt(0).getHeight() - viewport);
        assertEquals(0, scrollRange % rowHeight);
    }

    @Test
    public void sideQuickBarSettlesToNearestWholeShortcutRow() {
        assertEquals(0, HubQuickBarView.nearestShortcutRow(22, 192, 48));
        assertEquals(48, HubQuickBarView.nearestShortcutRow(26, 192, 48));
        assertEquals(96, HubQuickBarView.nearestShortcutRow(119, 192, 48));
        assertEquals(192, HubQuickBarView.nearestShortcutRow(188, 192, 48));
        assertEquals(192, HubQuickBarView.nearestShortcutRow(400, 192, 48));
    }

    @Test @Config(qualifiers = "w900dp-h480dp-land-mdpi")
    public void sideQuickBarScrollSettlesToWholeRowsAfterMovement() {
        preferences.edit().putString("landscape_quick_bar_position", "left").commit();
        root.measure(View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(480, View.MeasureSpec.EXACTLY));
        root.layout(0, 0, 900, 480);
        toolbar.refreshLayout();
        settle();

        HubQuickBarView quickBar = ReflectionHelpers.getField(toolbar, "quickBar");
        android.widget.ScrollView shortcuts = ReflectionHelpers.getField(quickBar, "verticalScroll");
        int viewport = shortcuts.getHeight() - shortcuts.getPaddingTop() - shortcuts.getPaddingBottom();
        int range = Math.max(0, shortcuts.getChildAt(0).getHeight() - viewport);
        assertTrue(range > 0);
        shortcuts.scrollTo(0, range >= 96 ? 70 : 20);
        settle();

        assertEquals(0, shortcuts.getScrollY() % 48);
    }

    private View menuEntry() {
        for (int i = 0; i < root.getChildCount(); i++) {
            View child = root.getChildAt(i);
            if (String.valueOf(child.getContentDescription()).startsWith("展开电脑控制")) return child;
        }
        throw new AssertionError("menu missing");
    }

    private void assertControlsSeparate() {
        List<Rect> panels = new ArrayList<>();
        panels.add(bounds(menuEntry()));
        panels.add(bounds((View) button("≡").getParent()));
        View mouse = (View) button("收起悬浮鼠标").getParent();
        Rect panel = bounds(mouse);
        panels.add(panel);
        List<Rect> targets = new ArrayList<>();
        for (String name : List.of("左键", "中键", "右键", "滚轮", "收起悬浮鼠标")) {
            View key = button(name);
            assertSame(mouse, key.getParent());
            Rect hit = bounds(key);
            assertTrue(name + hit, hit.width() >= 48 && hit.height() >= 48 && panel.contains(hit));
            for (Rect other : targets) assertFalse(name + hit, Rect.intersects(other, hit));
            targets.add(hit);
        }
        int cut = Math.max(obscured, insets.getInsets(WindowInsets.Type.ime()).bottom);
        assertTrue(panel.toString(), new Rect(8, 8, root.getWidth() - 8, root.getHeight() - cut - 8).contains(panel));
        for (int i = 0; i < panels.size(); i++)
            for (int j = i + 1; j < panels.size(); j++)
                assertFalse(panels.toString(), Rect.intersects(panels.get(i), panels.get(j)));
    }

    private void dragHandle(String label, int dx, int dy) {
        Point point = center(button(label));
        touch(ACTION_DOWN, point);
        point.offset(dx, dy);
        touch(ACTION_MOVE, point);
        touch(ACTION_UP, point);
        settle();
    }

    private static void waitForLongPress() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(
                ViewConfiguration.getLongPressTimeout() + ViewConfiguration.getTapTimeout() + 50));
    }

    private void holdToEdit(View button) {
        Point point = center(button);
        touch(ACTION_DOWN, point);
        waitForLongPress();
        AlertDialog editor = ShadowAlertDialog.getLatestAlertDialog();
        assertNotNull(editor);
        assertTrue(editor.isShowing());
        assertEquals("添加按钮", editor.getButton(AlertDialog.BUTTON_NEUTRAL).getText().toString());
        touch(ACTION_UP, point);
        settle();
        assertTrue(events.toString(), events.isEmpty());
        assertNull(shadowOf(controller.get()).getNextStartedActivity());
        editor.dismiss();
        settle();
    }

    private void ime(boolean visible, int bottom, int frameCut) {
        insets = new WindowInsets.Builder().setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, bottom))
                .setVisible(WindowInsets.Type.ime(), visible).build();
        obscured = frameCut;
        toolbar.refreshLayout();
        settle();
    }

    private static void settle() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500));
    }

    private View button(String label) {
        View result = find(root, label);
        assertNotNull(label, result);
        return result;
    }

    private static View find(View view, String label) {
        if (!view.isShown()) return null;
        if (label.equals(view.getContentDescription())) return view;
        if (view instanceof TextView && label.contentEquals(((TextView) view).getText())) return view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View result = find(group.getChildAt(i), label);
                if (result != null) return result;
            }
        }
        return null;
    }

    private Rect bounds(View view) {
        Rect rect = new Rect();
        view.getDrawingRect(rect);
        root.offsetDescendantRectToMyCoords(view, rect);
        return rect;
    }

    private Point center(View view) {
        Rect rect = bounds(view);
        assertFalse(rect.isEmpty());
        return new Point(rect.centerX(), rect.centerY());
    }

    private void tap(View view) {
        Point point = center(view);
        touch(ACTION_DOWN, point);
        touch(ACTION_UP, point);
        shadowOf(Looper.getMainLooper()).idle();
    }

    private void touch(int action, Point... points) {
        long now = SystemClock.uptimeMillis();
        if (action == ACTION_DOWN) downTime = now;
        PointerProperties[] pointers = new PointerProperties[points.length];
        PointerCoords[] coords = new PointerCoords[points.length];
        for (int i = 0; i < points.length; i++) {
            pointers[i] = new PointerProperties();
            pointers[i].id = 3 + i;
            pointers[i].toolType = TOOL_TYPE_FINGER;
            coords[i] = new PointerCoords();
            coords[i].x = points[i].x;
            coords[i].y = points[i].y;
        }
        MotionEvent event = MotionEvent.obtain(downTime, now, action, points.length, pointers, coords,
                0, 0, 1, 1, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
        try {
            assertTrue(MotionEvent.actionToString(action), root.dispatchTouchEvent(event));
        } finally {
            event.recycle();
        }
    }

    @Override public boolean trackpadMode() { return true; }
    @Override public boolean remoteDesktop() { return true; }
    @Override public boolean viewOnly() { return viewOnly; }
    @Override public void toggleViewOnly() { viewOnly = !viewOnly; }
    @Override public void showKeyboard() { events.add("show"); }
    @Override public void hideKeyboard() { events.add("hide"); }
    @Override public void sendKeys(short[] keys) { events.add(Arrays.toString(keys)); }
    @Override public void quickTransfer(String action) { events.add(action); }
    @Override public void sendClipboard() { events.add(HubQuickBarModel.CLIPBOARD); }
    @Override public void showFullKeyboard() { fail("unexpected full keyboard"); }
    @Override public void sendText(String text) { fail("unexpected text"); }
    @Override public void sendMouseButton(byte button) { fail("unexpected click"); }
    @Override public void mouseButtonState(byte button, boolean down) { events.add((down ? "down " : "up ") + button); }
    @Override public void moveHeldMouse(float dx, float dy) { events.add("move " + dx + " " + dy); }
    @Override public void sendMouseHighResScroll(short amount) { events.add("scroll " + amount); }
}
