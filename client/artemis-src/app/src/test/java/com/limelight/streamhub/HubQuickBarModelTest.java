package com.limelight.streamhub;

import static com.limelight.streamhub.HubQuickBarModel.*;
import static org.junit.Assert.*;

import android.app.Application;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, application = Application.class)
public class HubQuickBarModelTest {
    @Test public void menuRespectsPreviousPinsAndKeepsTheBarIndependent() throws Exception {
        var app = RuntimeEnvironment.getApplication();
        var prefs = prefs(app);
        assertTrue(select(app, 1));
        String bar = prefs.getString(PREF, "");
        prefs.edit().putBoolean("pinned_保存 · Ctrl+S", true)
                .putBoolean("pinned_任务管理器", true).commit();
        HubQuickBarModel menu = loadMenu(app);
        assertEquals(2, menu.pinned);
        assertEquals("任务管理器", menu.activeGroup().items.get(0).name);
        assertEquals("保存", menu.activeGroup().items.get(1).name);
        assertFalse(prefs.contains(MENU_PREF));
        menu.moveItem(1, 3);
        assertEquals(1, menu.pinned);
        menu.deleteItem(0);
        assertEquals(0, menu.pinned);
        assertTrue(menu.save(app));
        assertEquals(menu.encode(), loadMenu(app).encode());
        menu.resetSection();
        assertTrue(menu.save(app));
        assertEquals(0, loadMenu(app).pinned);
        assertEquals("切换窗口 · Alt+Tab", loadMenu(app).activeGroup().items.get(0).label());
        assertEquals(bar, prefs.getString(PREF, ""));
    }

    @Test public void menuSectionsCanBeEmptyButCannotContainActionsOrInvalidKeys() throws Exception {
        var app = RuntimeEnvironment.getApplication();
        HubQuickBarModel menu = loadMenu(app);
        menu.groups.get(SINGLES).items.clear();
        assertTrue(menu.save(app));
        assertTrue(loadMenu(app).groups.get(SINGLES).items.isEmpty());
        menu.groups.get(SINGLES).put(0, new Item("传图", IMAGE));
        assertThrows(JSONException.class, menu::encode);
        menu.groups.get(SINGLES).put(0, new Item("粘贴", KEYS, 0xA2, 'V'));
        assertThrows(JSONException.class, menu::encode);
        menu.groups.get(SINGLES).items.clear();
        menu.activeGroup().put(0, new Item("重复", KEYS, 'A', 'A'));
        assertThrows(JSONException.class, menu::encode);
        menu.activeGroup().put(0, new Item("单键", KEYS, 'A'));
        assertThrows(JSONException.class, menu::encode);
        String wrong = defaults().encode();
        prefs(app).edit().putString(MENU_PREF, wrong).commit();
        assertTrue(loadMenu(app).recovered);
        assertEquals(wrong, prefs(app).getString(MENU_PREF, null));
    }

    @Test public void presetsIncludeExplorerDownloadAndUseTheToolbarModifierCodes() {
        HubQuickBarModel model = defaults();
        assertEquals("常用", model.activeGroup().name);
        assertEquals("Codex", model.groups.get(1).name);
        for (Group group : model.groups) {
            Item download = group.items.stream().filter(i -> QUICK_SAVE.equals(i.action)).findFirst().get();
            assertEquals("保存到本机", download.name);
            assertEquals(0, download.keys.length);
        }
        List<Item> codex = model.groups.get(1).items;
        assertEquals(Arrays.asList("图片", "文件", "保存到本机", "复制", "粘贴", "撤销", "换行", "全选", "切窗口", "Esc"),
                codex.stream().map(i -> i.name).collect(Collectors.toList()));
        assertEquals(IMAGE, codex.get(0).action);
        assertEquals(FILE, codex.get(1).action);
        int[][] chords = {{0xA2, 'C'}, {0xA2, 'V'}, {0xA2, 'Z'}, {0xA0, 0x0D},
                {0xA2, 'A'}, {0xA4, 0x09}, {0x1B}};
        for (int i = 0; i < chords.length; i++) {
            assertEquals(KEYS, codex.get(i + 3).action);
            assertArrayEquals(chords[i], codex.get(i + 3).keys);
        }
        codex.get(3).keys[0] = 0;
        assertEquals(0xA2, model.activeGroup().items.get(0).keys[0]);
        assertEquals(0xA2, preset(true).items.get(3).keys[0]);
    }

    @Test public void groupAndButtonEditsSurviveRoundTripAndKeepSelection() throws Exception {
        HubQuickBarModel model = defaults();
        Group group = new Group("");
        model.putGroup(group, " 临时 ");
        assertThrows(JSONException.class, model::encode);
        assertThrows(JSONException.class, () -> model.putGroup(group, "常用"));
        assertEquals("临时", group.name);
        model.putGroup(group, "开发");
        for (Item item : choices()) group.put(group.items.size(), item);
        assertTrue(group.items.stream().map(i -> i.action).collect(Collectors.toSet()).containsAll(
                Arrays.asList(KEYS, IMAGE, FILE, CAMERA, CLIPBOARD, RECENT, QUICK_SAVE, KEYBOARD)));
        assertThrows(JSONException.class, () -> group.put(0, group.items.get(1)));
        group.put(0, new Item("相册", IMAGE));
        group.items.remove(1);
        group.put(group.items.size(), new Item("命令", KEYS, HubShortcutBindings.parseChord("Ctrl+Shift+P")));
        Collections.swap(group.items, 0, group.items.size() - 1);
        model.moveGroup(1);
        String json = model.encode();
        HubQuickBarModel restored = decode(json);
        assertEquals(json, restored.encode());
        assertEquals(1, restored.activeIndex);
        assertEquals("开发", restored.activeGroup().name);
        List<Item> items = restored.activeGroup().items;
        assertEquals("命令", items.get(0).name);
        assertArrayEquals(new int[]{0xA2, 0xA0, 'P'}, items.get(0).keys);
        assertEquals("相册", items.get(items.size() - 1).name);
        assertFalse(items.stream().anyMatch(i -> FILE.equals(i.action)));
        restored.deleteGroup();
        assertEquals("Codex", restored.activeGroup().name);
        restored.deleteGroup();
        restored.deleteGroup();
        assertEquals("常用", restored.activeGroup().name);
    }

    @Test public void editorAcceptsOrderedVkAndHexChordsAndRoundTripsEveryLegacyCode() throws Exception {
        int[] eight = {0x5B, 0xA2, 0xA0, 0xA4, 0x87, 0xA3, 0xFE, 0x0D};
        assertArrayEquals(eight, HubShortcutBindings.parseChord("Win + ctrl + Shift+Alt+F24+vk_rcontrol+0xFE+Enter"));
        assertEquals("Shift+Enter", HubShortcutBindings.formatChord(new int[]{0xA0, 0x0D}));
        for (int code = 1; code <= 255; code++) {
            int[] original = {code};
            assertArrayEquals(original, HubShortcutBindings.parseChord(HubShortcutBindings.formatChord(original)));
        }
        for (String text : new String[]{"", "Ctrl+", "A++B", "VK_FAKE", "0x00", "0x100", "A+B+C+D+E+F+G+H+I"})
            assertThrows(text, JSONException.class, () -> HubShortcutBindings.parseChord(text));
    }

    @Test public void originalShortcutFileStillRequiresVkOrHexAndUniqueNames() throws Exception {
        String row = "{\"id\":1,\"name\":\"启动\",\"keys\":[\"VK_LCONTROL\",\"0x43\"]}";
        String json = "{\"data\":[" + row + "]}";
        assertArrayEquals(new int[]{0xA2, 'C'}, HubShortcutBindings.parse(json).get(0).keys);
        for (String bad : new String[]{"Ctrl", "KEY_RESERVED", "VK_BAD", "0x00", "0x100"})
            assertThrows(JSONException.class, () -> HubShortcutBindings.parse(json.replace("VK_LCONTROL", bad)));
        assertThrows(JSONException.class, () -> HubShortcutBindings.parse(json.replace(row, row + "," + row)));
        assertThrows(JSONException.class, () -> HubShortcutBindings.parse(json.replace("启动", " ")));
    }

    @Test public void invalidGroupsActionsAndChordsCannotReachTheRenderer() throws Exception {
        String json = defaults().encode();
        for (String invalid : new String[]{"{}", "{\"active\":0,\"groups\":[]}",
                json.replace("常用", "Codex"), json.replace("粘贴", "复制"),
                json.replace("quick_save", "unrecognized"), json.replace("0xA2", "0x00")})
            assertThrows(JSONException.class, () -> decode(invalid));
        JSONObject root = new JSONObject(json);
        JSONArray rows = root.getJSONArray("groups").getJSONObject(1).getJSONArray("items");
        rows.getJSONObject(2).put("keys", new JSONArray().put("0x53"));
        assertThrows(JSONException.class, () -> decode(root.toString()));
        root.put("active", -1);
        rows.getJSONObject(2).remove("keys");
        assertThrows(JSONException.class, () -> decode(root.toString()));
    }

    @Test public void limitsKeepNamesGroupsAndItemsBounded() throws Exception {
        HubQuickBarModel model = defaults();
        assertThrows(JSONException.class, () -> model.putGroup(new Group(""), " "));
        assertThrows(JSONException.class, () -> HubShortcutBindings.checkedName("x".repeat(65)));
        for (int i = 2; i < 16; i++) model.putGroup(new Group(""), "分组" + i);
        assertThrows(JSONException.class, () -> model.putGroup(new Group(""), "更多"));
        Group group = model.activeGroup();
        for (int i = 0; i < 64; i++) group.put(i, new Item("按钮" + i, CAMERA));
        assertThrows(JSONException.class, () -> group.put(64, new Item("更多", CAMERA)));
        assertEquals(64, group.items.size());
    }
}
