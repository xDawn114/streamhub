package com.limelight.streamhub;

import com.limelight.utils.KeyMapper;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Validated legacy shortcut-file format; importing it never executes a key. */
final class HubShortcutBindings {
    static final String PREFS = "specialPrefs", KEY = "special_key";

    static final class Binding {
        final String name;
        final int[] keys;

        Binding(String name, int[] keys) {
            this.name = name;
            this.keys = keys;
        }
    }

    static List<Binding> parse(String json) throws JSONException {
        if (json.length() > 262144) throw new JSONException("快捷键文件超过 256 KB");
        JSONArray data = new JSONObject(json).getJSONArray("data");
        if (data.length() > 64) throw new JSONException("最多导入 64 个快捷键");
        List<Binding> bindings = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (int i = 0; i < data.length(); i++) {
            JSONObject row = data.getJSONObject(i);
            String name = checkedName(row.get("name"));
            if (!names.add(name)) throw new JSONException("快捷键名称重复：" + name);
            bindings.add(new Binding(name, parseKeys(row.getJSONArray("keys"))));
        }
        return bindings;
    }

    static String checkedName(Object value) throws JSONException {
        String name = value instanceof String ? ((String) value).trim() : "";
        if (name.isEmpty() || name.length() > 64) throw new JSONException("名称需为 1–64 个字符");
        return name;
    }

    static int[] parseKeys(JSONArray codes) throws JSONException {
        if (codes.length() < 1 || codes.length() > 8) throw new JSONException("组合键需包含 1–8 个按键");
        int[] keys = new int[codes.length()];
        for (int i = 0; i < keys.length; i++) {
            String code = codes.getString(i);
            if (code.matches("0[xX][0-9a-fA-F]{1,2}")) {
                keys[i] = Integer.parseInt(code.substring(2), 16);
            } else if (code.matches("VK_[A-Z0-9_]+")) {
                try {
                    keys[i] = KeyMapper.class.getField(code).getInt(null);
                } catch (ReflectiveOperationException e) {
                    throw new JSONException("不支持的按键：" + code);
                }
            } else {
                throw new JSONException("不支持的按键：" + code);
            }
            if (keys[i] < 1 || keys[i] > 255) throw new JSONException("按键编码超出范围");
        }
        return keys;
    }

    // Only the editor accepts display names. Files keep the original VK_* / hexadecimal format.
    private static final Map<Integer, String> LABELS = new HashMap<>();
    static {
        LABELS.put(KeyMapper.VK_LCONTROL, "Ctrl");
        LABELS.put(KeyMapper.VK_LSHIFT, "Shift");
        LABELS.put(KeyMapper.VK_LMENU, "Alt");
        LABELS.put(KeyMapper.VK_LWIN, "Win");
        LABELS.put(KeyMapper.VK_RETURN, "Enter");
        LABELS.put(KeyMapper.VK_ESCAPE, "Esc");
        LABELS.put(KeyMapper.VK_TAB, "Tab");
        LABELS.put(KeyMapper.VK_SPACE, "Space");
        LABELS.put(KeyMapper.VK_DELETE, "Del");
        LABELS.put(KeyMapper.VK_BACK, "Backspace");
        LABELS.put(KeyMapper.VK_PRIOR, "PageUp");
        LABELS.put(KeyMapper.VK_NEXT, "PageDown");
        LABELS.put(KeyMapper.VK_LEFT, "Left");
        LABELS.put(KeyMapper.VK_RIGHT, "Right");
        LABELS.put(KeyMapper.VK_UP, "Up");
        LABELS.put(KeyMapper.VK_DOWN, "Down");
        LABELS.put(KeyMapper.VK_HOME, "Home");
        LABELS.put(KeyMapper.VK_END, "End");
        LABELS.put(KeyMapper.VK_INSERT, "Ins");
        LABELS.put(KeyMapper.VK_SNAPSHOT, "PrtSc");
        LABELS.put(KeyMapper.VK_CAPITAL, "CapsLock");
        LABELS.put(KeyMapper.VK_OEM_MINUS, "-");
        LABELS.put(KeyMapper.VK_OEM_PLUS, "=");
        LABELS.put(KeyMapper.VK_OEM_2, "/");
        LABELS.put(KeyMapper.VK_OEM_COMMA, ",");
        LABELS.put(KeyMapper.VK_OEM_PERIOD, ".");
        LABELS.put(KeyMapper.VK_OEM_1, ";");
        LABELS.put(KeyMapper.VK_OEM_4, "[");
        LABELS.put(KeyMapper.VK_OEM_6, "]");
        LABELS.put(KeyMapper.VK_OEM_3, "`");
        LABELS.put(KeyMapper.VK_OEM_5, "\\");
    }

    static int[] parseChord(String text) throws JSONException {
        JSONArray codes = new JSONArray();
        for (String token : text.split("\\+", 9)) codes.put(chordToken(token.trim()));
        return parseKeys(codes);
    }

    private static String chordToken(String token) throws JSONException {
        if (token.isEmpty()) throw new JSONException("请用 + 分隔按键，例如 Ctrl+Shift+S");
        for (Map.Entry<Integer, String> label : LABELS.entrySet()) {
            if (label.getValue().equalsIgnoreCase(token)) return hex(label.getKey());
        }
        String key = token.toUpperCase(Locale.ROOT);
        if (key.length() == 1 && (key.charAt(0) >= 'A' && key.charAt(0) <= 'Z'
                || key.charAt(0) >= '0' && key.charAt(0) <= '9')) return hex(key.charAt(0));
        if (key.matches("F([1-9]|1[0-9]|2[0-4])"))
            return hex(KeyMapper.VK_F1 + Integer.parseInt(key.substring(1)) - 1);
        return key.startsWith("VK_") || key.startsWith("0X") ? key : "VK_" + key;
    }

    static String formatChord(int[] keys) {
        StringJoiner result = new StringJoiner("+");
        for (int code : keys) {
            if (code >= 'A' && code <= 'Z' || code >= '0' && code <= '9') {
                result.add(Character.toString((char) code));
            } else if (code >= KeyMapper.VK_F1 && code <= KeyMapper.VK_F24) {
                result.add("F" + (code - KeyMapper.VK_F1 + 1));
            } else {
                result.add(LABELS.getOrDefault(code, hex(code)));
            }
        }
        return result.toString();
    }

    static String hex(int key) {
        return "0x" + Integer.toHexString(key).toUpperCase(Locale.ROOT);
    }
}
