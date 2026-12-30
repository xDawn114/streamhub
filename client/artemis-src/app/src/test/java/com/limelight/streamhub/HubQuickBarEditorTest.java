package com.limelight.streamhub;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Looper;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import org.json.JSONException;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, application = Application.class, qualifiers = "w360dp-h640dp-port-mdpi")
public class HubQuickBarEditorTest {
    private static final String IMPORTED =
            "{\"data\":[{\"name\":\"旧组合\",\"keys\":[\"VK_RCONTROL\",\"0x4B\"]}]}";

    @Test public void selectionIsPersistentAndCorruptDataIsNotSilentlyReplaced() {
        Context app = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = app.getSharedPreferences("streamhub_controls", 0);
        prefs.edit().putString("panel_layout", "float").commit();
        assertEquals(0, HubQuickBarModel.load(app).activeIndex);
        assertFalse(prefs.contains(HubQuickBarModel.PREF));
        assertTrue(HubQuickBarModel.select(app, 1));
        assertEquals("Codex", HubQuickBarModel.load(app).activeGroup().name);
        assertFalse(HubQuickBarModel.select(app, -1));
        assertFalse(HubQuickBarModel.select(app, 2));
        assertEquals(1, HubQuickBarModel.load(app).activeIndex);
        assertEquals("float", prefs.getString("panel_layout", ""));
        prefs.edit().putString(HubQuickBarModel.PREF, "bad").commit();
        assertEquals("常用", HubQuickBarModel.load(app).activeGroup().name);
        assertFalse(HubQuickBarModel.select(app, 1));
        assertEquals("bad", prefs.getString(HubQuickBarModel.PREF, ""));
        prefs.edit().putInt(HubQuickBarModel.PREF, 7).commit();
        assertThrows(JSONException.class, () -> HubQuickBarModel.load(app).save(app));
        assertEquals(7, prefs.getInt(HubQuickBarModel.PREF, 0));
    }

    @Test public void streamingDialogCancelsWithoutSavingOrStartingAnotherActivity() {
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            AlertDialog editor = HubQuickBarEditor.show(activity, () -> fail("unexpected save"));
            click(editor, "分组：常用 ▾");
            choose("Codex");
            click(editor, "图片");
            press(latest(), AlertDialog.BUTTON_NEUTRAL);
            assertNull(find(root(editor), "图片"));
            press(editor, AlertDialog.BUTTON_NEGATIVE);
            assertFalse(activity.getSharedPreferences("streamhub_controls", 0).contains(HubQuickBarModel.PREF));
            assertEquals("常用", HubQuickBarModel.load(activity).activeGroup().name);
            assertNull(shadowOf(activity).getNextStartedActivity());
        }
    }

    @Test public void dismissingDuringAStreamClosesTheActiveFormAndDiscardsTheDraft() {
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            AlertDialog editor = HubQuickBarEditor.show(activity, () -> fail("unexpected save"));
            click(editor, "分组：常用 ▾");
            choose("Codex");
            click(editor, "保存到本机");
            AlertDialog form = latest();
            assertNotSame(editor, form);
            assertTrue(form.isShowing());
            editor.dismiss();
            shadowOf(Looper.getMainLooper()).idle();
            assertFalse(form.isShowing());
            assertEquals(0, HubQuickBarModel.load(activity).activeIndex);
        }
    }

    @Test public void dragAcrossEditAndArrowInsertsOnlyInDraftUntilSavedAndReopened() {
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            int[] saves = {0};
            AlertDialog editor = HubQuickBarEditor.show(activity, () -> saves[0]++);
            Drag drag = new Drag(editor, "复制");
            Rect edit = drag.bounds("粘贴 · Ctrl+V");
            Rect arrow = drag.bounds("下移撤销");
            drag.send(MotionEvent.ACTION_MOVE, edit.centerX(), edit.centerY());
            drag.send(MotionEvent.ACTION_MOVE, arrow.centerX(), arrow.bottom - 2);
            drag.send(MotionEvent.ACTION_UP, arrow.centerX(), arrow.bottom - 2);
            assertSame(editor, latest());
            assertFalse(find(root(editor), "上移粘贴").isEnabled());
            assertTrue(find(root(editor), "上移复制").isEnabled());
            assertEquals(0, saves[0]);
            assertEquals("复制", HubQuickBarModel.load(activity).activeGroup().items.get(0).name);
            press(editor, AlertDialog.BUTTON_POSITIVE);
            assertEquals(1, saves[0]);
            List<HubQuickBarModel.Item> items = HubQuickBarModel.load(activity).activeGroup().items;
            assertEquals("粘贴", items.get(0).name);
            assertEquals("撤销", items.get(1).name);
            assertEquals("复制", items.get(2).name);
            assertArrayEquals(new int[]{0xA2, 'C'}, items.get(2).keys);

            editor = HubQuickBarEditor.showSettings(activity, () -> fail("unexpected save"));
            assertFalse(find(root(editor), "上移粘贴").isEnabled());
            click(editor, "上移复制");
            assertTrue(find(root(editor), "上移复制").isEnabled());
            click(editor, "上移复制");
            assertFalse(find(root(editor), "上移复制").isEnabled());
            click(editor, "复制 · Ctrl+C");
            assertEquals("复制", field(latest(), "按钮名称").getText().toString());
            press(latest(), AlertDialog.BUTTON_NEGATIVE);
            press(editor, AlertDialog.BUTTON_NEGATIVE);
            assertEquals("复制", HubQuickBarModel.load(activity).activeGroup().items.get(2).name);
        }
    }

    @Test public void handleTapCancelledDragAndOutsideDropDoNotEditOrReorder() {
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            AlertDialog editor = HubQuickBarEditor.showSettings(activity, () -> {});
            Drag tap = new Drag(editor, "撤销");
            tap.send(MotionEvent.ACTION_MOVE, tap.x, tap.y + 1);
            tap.send(MotionEvent.ACTION_UP, tap.x, tap.y + 1);
            Drag cancel = new Drag(editor, "撤销");
            int top = cancel.bounds("拖动排序复制").top + 2;
            cancel.send(MotionEvent.ACTION_MOVE, cancel.x, top);
            assertTrue(cancel.row.getTranslationY() < 0);
            cancel.send(MotionEvent.ACTION_CANCEL, cancel.x, top);
            assertEquals(0f, cancel.row.getTranslationY(), 0f);
            Drag outside = new Drag(editor, "撤销");
            outside.send(MotionEvent.ACTION_MOVE, outside.x, top);
            outside.send(MotionEvent.ACTION_UP, -1, top);
            assertSame(editor, latest());
            assertFalse(find(root(editor), "上移复制").isEnabled());
            press(editor, AlertDialog.BUTTON_POSITIVE);
            assertEquals("撤销", HubQuickBarModel.load(activity).activeGroup().items.get(2).name);
        }
    }

    @Test public void upwardDragIsDiscardedWhenOuterDialogIsCancelled() {
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            AlertDialog editor = HubQuickBarEditor.showSettings(activity, () -> fail("unexpected save"));
            Drag drag = new Drag(editor, "撤销");
            Rect edit = drag.bounds("复制 · Ctrl+C");
            drag.send(MotionEvent.ACTION_MOVE, edit.centerX(), edit.top + 2);
            drag.send(MotionEvent.ACTION_UP, edit.centerX(), edit.top + 2);
            assertSame(editor, latest());
            assertFalse(find(root(editor), "上移撤销").isEnabled());
            press(editor, AlertDialog.BUTTON_NEGATIVE);
            assertFalse(HubQuickBarModel.prefs(activity).contains(HubQuickBarModel.PREF));
        }
    }

    @Test public void secondFingerOnAnotherButtonCancelsDragWithoutClickingIt() {
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            AlertDialog editor = HubQuickBarEditor.show(activity, () -> {});
            Drag drag = new Drag(editor, "复制");
            int y = drag.bounds("拖动排序粘贴").bottom - 2;
            Rect other = drag.bounds("撤销 · Ctrl+Z");
            drag.send(MotionEvent.ACTION_MOVE, drag.x, y);
            assertTrue(drag.row.getTranslationY() > 0);
            drag.secondFinger(MotionEvent.ACTION_POINTER_DOWN, y, other);
            drag.secondFinger(MotionEvent.ACTION_POINTER_UP, y, other);
            drag.send(MotionEvent.ACTION_UP, drag.x, y);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
            assertSame(editor, latest());
            assertEquals(0f, drag.row.getTranslationY(), 0f);
            assertFalse(find(root(editor), "上移复制").isEnabled());
            press(editor, AlertDialog.BUTTON_POSITIVE);
            assertEquals("复制", HubQuickBarModel.load(activity).activeGroup().items.get(0).name);
        }
    }

    @Test public void heldDragScrollsLongListInBothDirectionsAndCancelStopsScrolling() throws Exception {
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            AlertDialog editor = longListEditor(activity);
            Drag down = new Drag(editor, "复制");
            int bottom = down.scroll.getHeight() - 1;
            down.send(MotionEvent.ACTION_MOVE, down.x, bottom);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10));
            assertTrue(down.scroll.getScrollY() > bottom);
            assertFalse(down.scroll.canScrollVertically(1));
            down.send(MotionEvent.ACTION_UP, down.x, bottom);
            assertFalse(find(root(editor), "下移复制").isEnabled());

            Drag up = new Drag(editor, "复制");
            int start = up.scroll.getScrollY();
            up.send(MotionEvent.ACTION_MOVE, up.x, 1);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100));
            int stopped = up.scroll.getScrollY();
            assertTrue(stopped < start);
            up.send(MotionEvent.ACTION_CANCEL, up.x, 1);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
            assertEquals(stopped, up.scroll.getScrollY());
            press(editor, AlertDialog.BUTTON_POSITIVE);
            List<HubQuickBarModel.Item> items = HubQuickBarModel.load(activity).activeGroup().items;
            assertEquals(64, items.size());
            assertEquals("图63", items.get(62).name);
            assertEquals("复制", items.get(63).name);
        }
    }

    @Test public void dismissDuringAutoScrollStopsPreviewAndKeepsSavedOrder() throws Exception {
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            AlertDialog editor = longListEditor(activity);
            Drag drag = new Drag(editor, "复制");
            drag.send(MotionEvent.ACTION_MOVE, drag.x, drag.scroll.getHeight() - 1);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100));
            int stopped = drag.scroll.getScrollY();
            assertTrue(stopped > 0);
            editor.dismiss();
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
            assertEquals(stopped, drag.scroll.getScrollY());
            assertEquals(0f, drag.row.getTranslationY(), 0f);
            assertEquals("复制", HubQuickBarModel.load(activity).activeGroup().items.get(0).name);
        }
    }

    @Test public void streamingEditorSavesOnlyOnceAndCopiesLegacyKeysWithoutTouchingTheSource() {
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            SharedPreferences legacy = activity.getSharedPreferences(HubShortcutBindings.PREFS, 0);
            legacy.edit().putString(HubShortcutBindings.KEY, IMPORTED).commit();
            int[] saved = {0};
            AlertDialog editor = HubQuickBarEditor.show(activity, () -> saved[0]++);
            click(editor, "分组：常用 ▾");
            choose("Codex");
            click(editor, "上移文件");
            click(editor, "保存到本机");
            field(latest(), "按钮名称").setText("下载选中文件");
            press(latest(), AlertDialog.BUTTON_POSITIVE);
            press(editor, AlertDialog.BUTTON_NEUTRAL);
            choose("自定义组合键");
            AlertDialog custom = latest();
            field(custom, "按钮名称").setText("命令面板");
            EditText keys = field(custom, "组合键");
            keys.setText("Ctrl++P");
            press(custom, AlertDialog.BUTTON_POSITIVE);
            assertTrue(custom.isShowing());
            assertNotNull(keys.getError());
            keys.setText("Ctrl+Shift+P");
            press(custom, AlertDialog.BUTTON_POSITIVE);
            press(editor, AlertDialog.BUTTON_NEUTRAL);
            choose("已导入 · 旧组合 · 0xA3+K");
            press(latest(), AlertDialog.BUTTON_POSITIVE);
            assertEquals(0, saved[0]);
            assertEquals(0, HubQuickBarModel.load(activity).activeIndex);
            press(editor, AlertDialog.BUTTON_POSITIVE);
            assertEquals(1, saved[0]);
            assertNull(shadowOf(activity).getNextStartedActivity());
            assertEquals(IMPORTED, legacy.getString(HubShortcutBindings.KEY, ""));
            legacy.edit().putString(HubShortcutBindings.KEY, "invalid").commit();
            HubQuickBarModel model = HubQuickBarModel.load(activity);
            assertEquals(1, model.activeIndex);
            List<HubQuickBarModel.Item> items = model.activeGroup().items;
            assertEquals(HubQuickBarModel.FILE, items.get(0).action);
            assertEquals("下载选中文件", items.get(2).name);
            assertEquals(HubQuickBarModel.QUICK_SAVE, items.get(2).action);
            assertEquals(0, items.get(2).keys.length);
            assertArrayEquals(new int[]{0xA2, 0xA0, 'P'}, items.get(items.size() - 2).keys);
            assertArrayEquals(new int[]{0xA3, 'K'}, items.get(items.size() - 1).keys);
        }
    }

    @Test public void newGroupFromTemplateCanBeReorderedRenamedAndDeleted() {
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            AlertDialog editor = HubQuickBarEditor.showSettings(activity, () -> {});
            click(editor, "管理分组");
            choose("新建分组");
            choose("Codex 预设");
            field(latest(), "分组名称").setText("办公");
            press(latest(), AlertDialog.BUTTON_POSITIVE);
            click(editor, "管理分组");
            choose("上移分组");
            click(editor, "管理分组");
            choose("重命名分组");
            field(latest(), "分组名称").setText("写作");
            press(latest(), AlertDialog.BUTTON_POSITIVE);
            press(editor, AlertDialog.BUTTON_POSITIVE);
            HubQuickBarModel model = HubQuickBarModel.load(activity);
            assertEquals(1, model.activeIndex);
            assertEquals("写作", model.activeGroup().name);
            assertEquals("Codex", model.groups.get(2).name);
            editor = HubQuickBarEditor.showSettings(activity, () -> {});
            click(editor, "管理分组");
            choose("删除分组");
            press(latest(), AlertDialog.BUTTON_POSITIVE);
            press(editor, AlertDialog.BUTTON_POSITIVE);
            assertEquals(2, HubQuickBarModel.load(activity).groups.size());
            assertEquals("Codex", HubQuickBarModel.load(activity).activeGroup().name);
        }
    }

    @Test public void settingsCardIsSeparateAndRoutesOnlyFileManagementToTheLayoutsActivity() throws Exception {
        try (var controller = Robolectric.buildActivity(HubActivity.class).create()) {
            HubActivity activity = controller.get();
            var show = HubActivity.class.getDeclaredMethod("showPage", int.class);
            show.setAccessible(true);
            show.invoke(activity, 2);
            View page = activity.findViewById(android.R.id.content);
            View section = (View) find(page, "快捷栏").getParent();
            assertNotNull(find(section, "常用 · 9 个按钮 · 共 2 组"));
            assertNull(find(section, "系统快捷键"));
            assertNull(find(section, "输出设备"));
            assertNull(find(section, "屏幕键盘布局"));
            row(section, "编辑常用快捷键").performClick();
            assertNotNull(find(root(latest()), "常用组合 ▾"));
            press(latest(), AlertDialog.BUTTON_NEGATIVE);
            assertFalse(HubQuickBarModel.prefs(activity).contains(HubQuickBarModel.MENU_PREF));
            row(section, "编辑快捷栏").performClick();
            AlertDialog editor = latest();
            assertTrue(editor.isShowing());
            click(editor, "分组：常用 ▾");
            choose("Codex");
            press(editor, AlertDialog.BUTTON_POSITIVE);
            assertNotNull(find(section, "Codex · 10 个按钮 · 共 2 组"));
            row(section, "导入与导出快捷键").performClick();
            Intent intent = shadowOf(activity).getNextStartedActivity();
            assertEquals(HubKeyboardLayoutsActivity.class.getName(), intent.getComponent().getClassName());
            try (var files = Robolectric.buildActivity(HubKeyboardLayoutsActivity.class, intent).create()) {
                View root = files.get().findViewById(android.R.id.content);
                assertNotNull(find(root, "导入快捷键文件"));
                assertNotNull(find(root, "导出快捷键文件"));
                assertNull(find(root, "还原当前布局"));
            }
        }
    }

    @Test public void onlyConfirmedNonemptyImportsReplaceLegacyBindingsAndNeverChangeGroups() {
        Intent intent = new Intent(RuntimeEnvironment.getApplication(), HubKeyboardLayoutsActivity.class)
                .putExtra(HubKeyboardLayoutsActivity.SHORTCUT_FILES, true);
        try (var controller = Robolectric.buildActivity(HubKeyboardLayoutsActivity.class, intent).create()) {
            HubKeyboardLayoutsActivity activity = controller.get();
            SharedPreferences legacy = activity.getSharedPreferences(HubShortcutBindings.PREFS, 0);
            legacy.edit().putString(HubShortcutBindings.KEY, IMPORTED).commit();
            assertTrue(HubQuickBarModel.select(activity, 1));
            SharedPreferences controls = activity.getSharedPreferences("streamhub_controls", 0);
            String before = controls.getString(HubQuickBarModel.PREF, null);
            importJson(activity, "{\"data\":[]}");
            assertEquals(IMPORTED, legacy.getString(HubShortcutBindings.KEY, ""));
            importJson(activity, IMPORTED.replace("0x4B", "0x00"));
            assertEquals(IMPORTED, legacy.getString(HubShortcutBindings.KEY, ""));
            String changed = IMPORTED.replace("旧组合", "新组合");
            importJson(activity, changed);
            press(latest(), AlertDialog.BUTTON_NEGATIVE);
            assertEquals(IMPORTED, legacy.getString(HubShortcutBindings.KEY, ""));
            importJson(activity, changed);
            press(latest(), AlertDialog.BUTTON_POSITIVE);
            assertEquals(changed, legacy.getString(HubShortcutBindings.KEY, ""));
            assertEquals(before, controls.getString(HubQuickBarModel.PREF, null));
        }
    }

    private static AlertDialog longListEditor(Activity activity) throws JSONException {
        HubQuickBarModel model = HubQuickBarModel.defaults();
        List<HubQuickBarModel.Item> items = model.activeGroup().items;
        while (items.size() < 64) {
            items.add(new HubQuickBarModel.Item("图" + items.size(), HubQuickBarModel.IMAGE));
        }
        assertTrue(model.save(activity));
        return HubQuickBarEditor.show(activity, () -> {});
    }

    private static final class Drag {
        final View row;
        final ScrollView scroll;
        final int x, y;
        final long downTime;

        Drag(AlertDialog editor, String name) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500));
            String label = "拖动排序" + name;
            row = (View) find(root(editor), label).getParent();
            scroll = (ScrollView) row.getParent().getParent();
            Rect handle = bounds(label);
            x = handle.centerX();
            y = handle.centerY();
            assertTrue(y >= 0 && y < scroll.getHeight());
            downTime = SystemClock.uptimeMillis();
            send(MotionEvent.ACTION_DOWN, x, y);
        }

        Rect bounds(String label) {
            View view = find(scroll, label);
            assertNotNull(label, view);
            Rect rect = new Rect(0, 0, view.getWidth(), view.getHeight());
            scroll.offsetDescendantRectToMyCoords(view, rect);
            rect.offset(0, -scroll.getScrollY());
            return rect;
        }

        void send(int action, int x, int y) {
            dispatch(MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0));
        }

        void secondFinger(int action, int firstY, Rect other) {
            MotionEvent.PointerProperties[] fingers = new MotionEvent.PointerProperties[2];
            MotionEvent.PointerCoords[] points = new MotionEvent.PointerCoords[2];
            for (int i = 0; i < 2; i++) {
                fingers[i] = new MotionEvent.PointerProperties();
                fingers[i].id = i;
                fingers[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
                points[i] = new MotionEvent.PointerCoords();
                points[i].x = i == 0 ? x : other.centerX();
                points[i].y = i == 0 ? firstY : other.centerY();
            }
            dispatch(MotionEvent.obtain(downTime, SystemClock.uptimeMillis(),
                    action | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, fingers, points,
                    0, 0, 1, 1, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0));
        }

        private void dispatch(MotionEvent event) {
            try {
                assertTrue(scroll.dispatchTouchEvent(event));
            } finally {
                event.recycle();
            }
        }
    }

    private static void importJson(HubKeyboardLayoutsActivity activity, String json) {
        find(activity.findViewById(android.R.id.content), "导入快捷键文件").performClick();
        var request = shadowOf(activity).getNextStartedActivityForResult();
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, request.intent.getAction());
        Uri uri = Uri.parse("content://test/shortcuts.json");
        shadowOf(activity.getContentResolver()).registerInputStream(uri,
                new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)));
        activity.onActivityResult(request.requestCode, Activity.RESULT_OK, new Intent().setData(uri));
    }

    private static View row(View section, String name) {
        return (View) find(section, name).getParent().getParent();
    }

    @Test public void tapPickerEditsBothSectionsAndCopiesTheSavedChordToTheBar() {
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            int[] saved = {0};
            AlertDialog editor = HubQuickBarEditor.showMenu(activity, true, 0, () -> saved[0]++);
            press(editor, AlertDialog.BUTTON_NEUTRAL);
            AlertDialog combo = latest();
            field(combo, "按钮名称").setText("命令面板");
            click(combo, "字母");
            click(combo, "P");
            press(combo, AlertDialog.BUTTON_POSITIVE);
            assertNotNull(field(combo, "组合键").getError());
            click(combo, "Ctrl");
            click(combo, "Alt");
            click(combo, "Alt");
            click(combo, "Shift");
            assertEquals("Ctrl+Shift+P", field(combo, "组合键").getText().toString());
            press(combo, AlertDialog.BUTTON_POSITIVE);
            click(editor, "上移命令面板");
            click(editor, "常用组合 ▾");
            choose("常用按键");
            click(editor, "回车 · Enter");
            AlertDialog key = latest();
            field(key, "按钮名称").setText("");
            click(key, "F 键");
            click(key, "F9");
            click(key, "F12");
            assertEquals("F12", field(key, "按键").getText().toString());
            press(key, AlertDialog.BUTTON_POSITIVE);
            click(editor, "上移F12");
            assertFalse(HubQuickBarModel.prefs(activity).contains(HubQuickBarModel.MENU_PREF));
            press(editor, AlertDialog.BUTTON_POSITIVE);
            assertEquals(1, saved[0]);
            HubQuickBarModel menu = HubQuickBarModel.loadMenu(activity);
            assertEquals("命令面板", menu.groups.get(0).items.get(9).name);
            assertArrayEquals(new int[]{0x7B}, menu.groups.get(1).items.get(0).keys);
            assertEquals("F12", menu.groups.get(1).items.get(0).label());
            assertFalse(HubQuickBarModel.prefs(activity).contains(HubQuickBarModel.PREF));
            AlertDialog bar = HubQuickBarEditor.show(activity, () -> {});
            press(bar, AlertDialog.BUTTON_NEUTRAL);
            choose("常用 · 命令面板 · Ctrl+Shift+P");
            press(latest(), AlertDialog.BUTTON_POSITIVE);
            press(bar, AlertDialog.BUTTON_POSITIVE);
            assertArrayEquals(new int[]{0xA2, 0xA0, 'P'}, HubQuickBarModel.load(activity).activeGroup().items.get(9).keys);
            assertNull(shadowOf(activity).getNextStartedActivity());
        }
    }

    @Test public void restoreRequiresSavingAndOnlyResetsTheSelectedSection() throws Exception {
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            HubQuickBarModel menu = HubQuickBarModel.loadMenu(activity);
            menu.groups.get(0).items.clear();
            menu.groups.get(1).items.remove(0);
            assertTrue(menu.save(activity));
            for (boolean save : new boolean[]{false, true}) {
                AlertDialog editor = HubQuickBarEditor.showMenu(activity, false, 0, () -> assertTrue(save));
                click(editor, "恢复默认");
                press(latest(), AlertDialog.BUTTON_POSITIVE);
                assertNotNull(find(root(editor), "切换窗口 · Alt+Tab"));
                press(editor, save ? AlertDialog.BUTTON_POSITIVE : AlertDialog.BUTTON_NEGATIVE);
                menu = HubQuickBarModel.loadMenu(activity);
                assertEquals(save ? 10 : 0, menu.groups.get(0).items.size());
                assertEquals(11, menu.groups.get(1).items.size());
            }
        }
    }

    @Test public void changingAChordReflectsManualInputAndDoesNotCommitACancelledDelete() {
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            AlertDialog editor = HubQuickBarEditor.showMenu(activity, true, 0, () -> fail("cancelled"));
            click(editor, "复制 · Ctrl+C");
            AlertDialog form = latest();
            assertTrue(find(root(form), "Ctrl").isSelected());
            assertTrue(find(root(form), "C").isSelected());
            field(form, "组合键").setText("Win+2");
            assertFalse(find(root(form), "Ctrl").isSelected());
            assertTrue(find(root(form), "Win").isSelected());
            click(form, "123 #");
            assertTrue(find(root(form), "选择按键 2").isSelected());
            click(form, "选择按键 =");
            assertEquals("Win+=", field(form, "组合键").getText().toString());
            press(form, AlertDialog.BUTTON_NEUTRAL);
            assertNull(find(root(editor), "复制 · Ctrl+C"));
            press(editor, AlertDialog.BUTTON_NEGATIVE);
            assertFalse(HubQuickBarModel.prefs(activity).contains(HubQuickBarModel.MENU_PREF));
        }
    }

    private static AlertDialog latest() {
        return ShadowAlertDialog.getLatestAlertDialog();
    }

    private static View root(AlertDialog dialog) {
        return dialog.getWindow().getDecorView();
    }

    private static void press(AlertDialog dialog, int which) {
        dialog.getButton(which).performClick();
        shadowOf(Looper.getMainLooper()).idle();
    }

    private static void choose(String name) {
        ListView list = latest().getListView();
        for (int i = 0; i < list.getCount(); i++) {
            if (name.equals(list.getItemAtPosition(i))) {
                list.performItemClick(null, i, i);
                return;
            }
        }
        fail("Missing choice " + name);
    }

    private static void click(AlertDialog dialog, String label) {
        View target = find(root(dialog), label);
        assertNotNull(label, target);
        assertTrue(label, target.performClick());
    }

    private static EditText field(AlertDialog dialog, String hint) {
        return (EditText) find(root(dialog), hint);
    }

    private static View find(View view, String text) {
        if (text.equals(view.getContentDescription())) return view;
        if (view instanceof EditText && text.equals(((EditText) view).getHint())) return view;
        if (view instanceof TextView && text.contentEquals(((TextView) view).getText())) return view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View child = find(group.getChildAt(i), text);
                if (child != null) return child;
            }
        }
        return null;
    }
}
