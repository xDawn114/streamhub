package com.limelight.streamhub;

import android.content.Context;
import android.content.SharedPreferences;
import com.limelight.utils.KeyMapper;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** A detached draft. Only an explicit save or group selection writes preferences. */
public final class HubQuickBarModel {
    public static final String KEYS = "keys", IMAGE = "image", FILE = "file", CAMERA = "camera",
            CLIPBOARD = "clipboard", RECENT = "recent", QUICK_SAVE = "quick_save", KEYBOARD = "keyboard";
    static final String PREF = "quick_bar_v1";
    static final String MENU_PREF = "menu_shortcuts_v1";
    static final int COMBOS = 0, SINGLES = 1;
    static final String[] SECTIONS = {"常用组合", "常用按键"};
    private static final int MAX_GROUPS = 16, MAX_ITEMS = 64;
    private static final List<String> ACTIONS = Arrays.asList(
            IMAGE, FILE, CAMERA, CLIPBOARD, RECENT, QUICK_SAVE, KEYBOARD);

    public static final class Item {
        public final String name, action;
        /** Windows VK codes in press order, empty for non-key actions. */
        public final int[] keys;

        Item(String name, String action, int... keys) {
            this.name = name;
            this.action = action;
            this.keys = keys.clone();
        }

        String label() {
            if (!KEYS.equals(action)) return name;
            String chord = HubShortcutBindings.formatChord(keys);
            return name.equals(chord) ? name : name + " · " + chord;
        }
    }

    public static final class Group {
        public String name;
        public final List<Item> items = new ArrayList<>();

        Group(String name) {
            this.name = name;
        }

        void put(int index, Item item) throws JSONException {
            if (index == items.size() && items.size() >= MAX_ITEMS)
                throw new JSONException("每组最多 64 个按钮");
            for (int i = 0; i < items.size(); i++) {
                if (i != index && items.get(i).name.equals(item.name))
                    throw new JSONException("当前分组已有同名按钮");
            }
            if (index == items.size()) items.add(item);
            else items.set(index, item);
        }
    }

    public final List<Group> groups = new ArrayList<>();
    public int activeIndex;
    final boolean menu;
    int pinned;
    boolean recovered;

    private HubQuickBarModel(boolean menu) {
        this.menu = menu;
    }

    public Group activeGroup() {
        return groups.get(activeIndex);
    }

    static Group preset(boolean codex) {
        Group group = new Group(codex ? "Codex" : "常用");
        List<Item> files = Arrays.asList(new Item("图片", IMAGE), new Item("文件", FILE),
                new Item("保存到本机", QUICK_SAVE));
        if (codex) group.items.addAll(files);
        group.items.add(new Item("复制", KEYS, KeyMapper.VK_LCONTROL, 'C'));
        group.items.add(new Item("粘贴", KEYS, KeyMapper.VK_LCONTROL, 'V'));
        group.items.add(new Item("撤销", KEYS, KeyMapper.VK_LCONTROL, 'Z'));
        if (codex) group.items.add(new Item("换行", KEYS, KeyMapper.VK_LSHIFT, KeyMapper.VK_RETURN));
        group.items.add(new Item("全选", KEYS, KeyMapper.VK_LCONTROL, 'A'));
        group.items.add(new Item("切窗口", KEYS, KeyMapper.VK_LMENU, KeyMapper.VK_TAB));
        group.items.add(new Item("Esc", KEYS, KeyMapper.VK_ESCAPE));
        if (!codex) group.items.addAll(files);
        return group;
    }

    static List<Item> choices() {
        List<Item> items = preset(true).items;
        Collections.addAll(items, new Item("拍照", CAMERA), new Item("剪贴板", CLIPBOARD),
                new Item("最近传输", RECENT), new Item("键盘", KEYBOARD));
        return items;
    }

    static HubQuickBarModel defaults() {
        HubQuickBarModel model = new HubQuickBarModel(false);
        model.groups.add(preset(false));
        model.groups.add(preset(true));
        return model;
    }

    private static Group menuPreset(int section) {
        Group group = new Group(SECTIONS[section]);
        if (section == COMBOS) {
            Collections.addAll(group.items,
                    new Item("切换窗口", KEYS, KeyMapper.VK_LMENU, KeyMapper.VK_TAB),
                    new Item("窗口列表", KEYS, KeyMapper.VK_LCONTROL, KeyMapper.VK_LMENU, KeyMapper.VK_TAB),
                    new Item("任务视图", KEYS, KeyMapper.VK_LWIN, KeyMapper.VK_TAB),
                    new Item("复制", KEYS, KeyMapper.VK_LCONTROL, 'C'),
                    new Item("粘贴", KEYS, KeyMapper.VK_LCONTROL, 'V'),
                    new Item("全选", KEYS, KeyMapper.VK_LCONTROL, 'A'),
                    new Item("撤销", KEYS, KeyMapper.VK_LCONTROL, 'Z'),
                    new Item("保存", KEYS, KeyMapper.VK_LCONTROL, 'S'),
                    new Item("显示桌面", KEYS, KeyMapper.VK_LWIN, 'D'),
                    new Item("任务管理器", KEYS, KeyMapper.VK_LCONTROL, KeyMapper.VK_LSHIFT, KeyMapper.VK_ESCAPE));
        } else {
            Collections.addAll(group.items,
                    new Item("Tab", KEYS, KeyMapper.VK_TAB), new Item("回车", KEYS, KeyMapper.VK_RETURN),
                    new Item("退格", KEYS, KeyMapper.VK_BACK), new Item("Esc", KEYS, KeyMapper.VK_ESCAPE),
                    new Item("空格", KEYS, KeyMapper.VK_SPACE), new Item("←", KEYS, KeyMapper.VK_LEFT),
                    new Item("↑", KEYS, KeyMapper.VK_UP), new Item("↓", KEYS, KeyMapper.VK_DOWN),
                    new Item("→", KEYS, KeyMapper.VK_RIGHT), new Item("Home", KEYS, KeyMapper.VK_HOME),
                    new Item("End", KEYS, KeyMapper.VK_END), new Item("删除", KEYS, KeyMapper.VK_DELETE));
        }
        return group;
    }

    private static HubQuickBarModel menuDefaults(SharedPreferences prefs) {
        HubQuickBarModel model = new HubQuickBarModel(true);
        Group combos = menuPreset(COMBOS);
        model.groups.add(combos);
        model.groups.add(menuPreset(SINGLES));
        // Before the menu was editable, long presses stored the displayed label.
        java.util.Map<String, ?> previous = prefs.getAll();
        for (int i = 0; i < combos.items.size(); i++) {
            Item item = combos.items.get(i);
            String old = "任务管理器".equals(item.name) ? item.name : item.label();
            if (Boolean.TRUE.equals(previous.get("pinned_" + old))) model.togglePin(i);
        }
        return model;
    }

    void togglePin(int index) {
        List<Item> items = groups.get(COMBOS).items;
        Item item = items.remove(index);
        if (index < pinned) {
            pinned--;
            items.add(item);
        } else {
            pinned++;
            items.add(0, item);
        }
    }

    void moveItem(int from, int to) {
        List<Item> items = activeGroup().items;
        items.add(to, items.remove(from));
        if (menu && activeIndex == COMBOS) {
            if (from < pinned && to >= pinned) pinned--;
            else if (from >= pinned && to < pinned) pinned++;
        }
    }

    void deleteItem(int index) {
        activeGroup().items.remove(index);
        if (menu && activeIndex == COMBOS && index < pinned) pinned--;
    }

    void resetSection() {
        groups.set(activeIndex, menuPreset(activeIndex));
        if (activeIndex == COMBOS) pinned = 0;
    }

    static void checkMenuKeys(int section, int[] keys) throws JSONException {
        if (section == SINGLES && keys.length != 1) throw new JSONException("常用按键只能选一个键");
        if (section == COMBOS && keys.length < 2) throw new JSONException("组合至少需要两个键");
        for (int i = 0; i < keys.length; i++)
            for (int j = 0; j < i; j++)
                if (keys[i] == keys[j]) throw new JSONException("同一个键只需选一次");
    }

    private void checkMenu() throws JSONException {
        if (groups.size() != SECTIONS.length || pinned < 0 || pinned > groups.get(COMBOS).items.size())
            throw new JSONException("快捷键分区无效");
        for (int i = 0; i < groups.size(); i++) {
            if (!SECTIONS[i].equals(groups.get(i).name)) throw new JSONException("快捷键分区无效");
            for (Item item : groups.get(i).items) {
                if (!KEYS.equals(item.action)) throw new JSONException("只能添加按键");
                checkMenuKeys(i, item.keys);
            }
        }
    }

    void putGroup(Group group, String name) throws JSONException {
        String checked = HubShortcutBindings.checkedName(name);
        for (Group other : groups) {
            if (other != group && other.name.equals(checked)) throw new JSONException("已有同名分组");
        }
        if (!groups.contains(group)) {
            if (groups.size() >= MAX_GROUPS) throw new JSONException("最多保存 16 个分组");
            groups.add(group);
        }
        group.name = checked;
        activeIndex = groups.indexOf(group);
    }

    void moveGroup(int target) {
        Collections.swap(groups, activeIndex, target);
        activeIndex = target;
    }

    void deleteGroup() {
        if (groups.size() == 1) return;
        groups.remove(activeIndex);
        activeIndex = Math.min(activeIndex, groups.size() - 1);
    }

    static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("streamhub_controls", Context.MODE_PRIVATE);
    }

    public static HubQuickBarModel load(Context context) {
        return load(context, false);
    }

    static HubQuickBarModel loadMenu(Context context) {
        return load(context, true);
    }

    private static HubQuickBarModel load(Context context, boolean menu) {
        SharedPreferences prefs = prefs(context);
        try {
            String saved = prefs.getString(menu ? MENU_PREF : PREF, null);
            if (saved != null) return decode(saved, menu);
            return menu ? menuDefaults(prefs) : defaults();
        } catch (JSONException | ClassCastException invalid) {
            HubQuickBarModel model = menu ? menuDefaults(prefs) : defaults();
            model.recovered = true;
            return model;
        }
    }

    public static boolean select(Context context, int index) {
        HubQuickBarModel model = load(context);
        if (model.recovered || index < 0 || index >= model.groups.size()) return false;
        if (model.activeIndex == index) return true;
        model.activeIndex = index;
        try {
            return model.save(context);
        } catch (JSONException invalid) {
            return false;
        }
    }

    boolean save(Context context) throws JSONException {
        String json = encode();
        SharedPreferences prefs = prefs(context);
        String key = menu ? MENU_PREF : PREF;
        Object previous = prefs.getAll().get(key);
        if (previous != null && !(previous instanceof String))
            throw new JSONException("配置存储类型异常，已保留原数据");
        if (prefs.edit().putString(key, json).commit()) return true;
        // A failed commit may still have changed the in-process map.
        prefs.edit().putString(key, (String) previous).commit();
        return false;
    }

    private static void checkSize(String json) throws JSONException {
        if (json.length() > 262144) throw new JSONException("快捷栏配置过大");
    }

    String encode() throws JSONException {
        if (menu) checkMenu();
        JSONArray array = new JSONArray();
        for (Group group : groups) {
            if (!menu && group.items.isEmpty()) throw new JSONException("请给“" + group.name + "”添加按钮，或删除该分组");
            JSONArray items = new JSONArray();
            for (Item item : group.items) {
                JSONObject row = new JSONObject().put("name", item.name).put("action", item.action);
                if (KEYS.equals(item.action)) {
                    JSONArray codes = new JSONArray();
                    for (int key : item.keys) codes.put(HubShortcutBindings.hex(key));
                    row.put("keys", codes);
                }
                items.put(row);
            }
            array.put(new JSONObject().put("name", group.name).put("items", items));
        }
        JSONObject root = new JSONObject().put("active", activeIndex).put("groups", array);
        if (menu) root.put("pinned", pinned);
        String json = root.toString();
        checkSize(json);
        return json;
    }

    static HubQuickBarModel decode(String json) throws JSONException {
        return decode(json, false);
    }

    private static HubQuickBarModel decode(String json, boolean menu) throws JSONException {
        checkSize(json);
        JSONObject root = new JSONObject(json);
        JSONArray array = root.getJSONArray("groups");
        if (!(root.get("active") instanceof Integer)) throw new JSONException("快捷栏分组无效");
        int active = root.getInt("active");
        if (array.length() > MAX_GROUPS || active < 0 || active >= array.length())
            throw new JSONException("快捷栏分组无效");
        HubQuickBarModel model = new HubQuickBarModel(menu);
        for (int i = 0; i < array.length(); i++) {
            JSONObject data = array.getJSONObject(i);
            String name = HubShortcutBindings.checkedName(data.get("name"));
            Group group = new Group(name);
            model.putGroup(group, name);
            JSONArray rows = data.getJSONArray("items");
            if ((!menu && rows.length() < 1) || rows.length() > MAX_ITEMS) throw new JSONException("按钮数量无效");
            for (int j = 0; j < rows.length(); j++) {
                JSONObject row = rows.getJSONObject(j);
                String label = HubShortcutBindings.checkedName(row.get("name"));
                String action = row.getString("action");
                if (KEYS.equals(action)) {
                    group.put(j, new Item(label, KEYS, HubShortcutBindings.parseKeys(row.getJSONArray("keys"))));
                } else {
                    if (row.has("keys") || !ACTIONS.contains(action))
                        throw new JSONException("不支持的快捷栏操作");
                    group.put(j, new Item(label, action));
                }
            }
        }
        model.activeIndex = active;
        if (menu) {
            model.pinned = root.getInt("pinned");
            model.checkMenu();
        }
        return model;
    }
}
