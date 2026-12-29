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
            return KEYS.equals(action) ? name + " · " + HubShortcutBindings.formatChord(keys) : name;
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
    boolean recovered;

    private HubQuickBarModel() {}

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
        HubQuickBarModel model = new HubQuickBarModel();
        model.groups.add(preset(false));
        model.groups.add(preset(true));
        return model;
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
        try {
            String saved = prefs(context).getString(PREF, null);
            return saved == null ? defaults() : decode(saved);
        } catch (JSONException | ClassCastException invalid) {
            HubQuickBarModel model = defaults();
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
        Object previous = prefs.getAll().get(PREF);
        if (previous != null && !(previous instanceof String))
            throw new JSONException("快捷栏存储类型异常，已保留原数据");
        if (prefs.edit().putString(PREF, json).commit()) return true;
        // A failed commit may still have changed the in-process map.
        prefs.edit().putString(PREF, (String) previous).commit();
        return false;
    }

    private static void checkSize(String json) throws JSONException {
        if (json.length() > 262144) throw new JSONException("快捷栏配置过大");
    }

    String encode() throws JSONException {
        JSONArray array = new JSONArray();
        for (Group group : groups) {
            if (group.items.isEmpty()) throw new JSONException("请给“" + group.name + "”添加按钮，或删除该分组");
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
        String json = new JSONObject().put("active", activeIndex).put("groups", array).toString();
        checkSize(json);
        return json;
    }

    static HubQuickBarModel decode(String json) throws JSONException {
        checkSize(json);
        JSONObject root = new JSONObject(json);
        JSONArray array = root.getJSONArray("groups");
        if (!(root.get("active") instanceof Integer)) throw new JSONException("快捷栏分组无效");
        int active = root.getInt("active");
        if (array.length() > MAX_GROUPS || active < 0 || active >= array.length())
            throw new JSONException("快捷栏分组无效");
        HubQuickBarModel model = new HubQuickBarModel();
        for (int i = 0; i < array.length(); i++) {
            JSONObject data = array.getJSONObject(i);
            String name = HubShortcutBindings.checkedName(data.get("name"));
            Group group = new Group(name);
            model.putGroup(group, name);
            JSONArray rows = data.getJSONArray("items");
            if (rows.length() < 1 || rows.length() > MAX_ITEMS) throw new JSONException("按钮数量无效");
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
        return model;
    }
}
