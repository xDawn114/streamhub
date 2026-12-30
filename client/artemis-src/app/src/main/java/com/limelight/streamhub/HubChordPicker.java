package com.limelight.streamhub;

import android.content.Context;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import com.limelight.utils.KeyMapper;
import java.util.Arrays;
import org.json.JSONException;

/** The text field is the draft, including for manually entered VK codes. Never sends input. */
final class HubChordPicker {
    private static final int[] MODIFIERS = {KeyMapper.VK_LCONTROL, KeyMapper.VK_LMENU,
            KeyMapper.VK_LSHIFT, KeyMapper.VK_LWIN};
    private static final int[] COMMON = {KeyMapper.VK_TAB, KeyMapper.VK_RETURN, KeyMapper.VK_BACK,
            KeyMapper.VK_ESCAPE, KeyMapper.VK_SPACE, KeyMapper.VK_DELETE, KeyMapper.VK_HOME,
            KeyMapper.VK_END, KeyMapper.VK_LEFT, KeyMapper.VK_UP, KeyMapper.VK_DOWN,
            KeyMapper.VK_RIGHT, KeyMapper.VK_PRIOR, KeyMapper.VK_NEXT, KeyMapper.VK_INSERT,
            KeyMapper.VK_SNAPSHOT};
    private static final String[] COMMON_LABELS = {"Tab", "回车", "退格", "Esc", "空格", "删除",
            "Home", "End", "←", "↑", "↓", "→", "上页", "下页", "Ins", "PrtSc"};
    private static final int[] SYMBOLS = {KeyMapper.VK_OEM_MINUS, KeyMapper.VK_OEM_PLUS,
            KeyMapper.VK_OEM_2, KeyMapper.VK_OEM_5, KeyMapper.VK_OEM_COMMA, KeyMapper.VK_OEM_PERIOD,
            KeyMapper.VK_OEM_1, KeyMapper.VK_OEM_3, KeyMapper.VK_OEM_4, KeyMapper.VK_OEM_6};
    private final Context ui;
    private final EditText field;
    private final boolean single;
    private final HubToolbarGrid mods, tabs, keys;
    private final int text, accent, normal, selected;
    private int[] chord = {};

    HubChordPicker(LinearLayout form, EditText field, boolean streaming, boolean single) {
        this.field = field;
        this.single = single;
        ui = form.getContext();
        text = streaming ? HubStreamUi.TEXT : HubTheme.text(ui);
        accent = streaming ? HubStreamUi.ACCENT : HubTheme.accent(ui);
        normal = streaming ? HubStreamUi.CARD : HubTheme.field(ui);
        selected = streaming ? HubStreamUi.SELECTED : HubTheme.selected(ui);
        mods = grid(form, 4);
        for (int code : MODIFIERS) addKey(mods, code, null);
        tabs = grid(form, 4);
        String[] pages = {"常用", "字母", "123 #", "F 键"};
        for (int i = 0; i < pages.length; i++) {
            int index = i;
            Button tab = button(pages[i]);
            tab.setOnClickListener(v -> page(index));
            tabs.addView(tab);
        }
        keys = grid(form, 6);
        field.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) { sync(); }
        });
        sync();
        int last = chord.length == 0 ? 0 : chord[chord.length - 1];
        if (last >= 'A' && last <= 'Z') page(1);
        else if (last >= '0' && last <= '9' || contains(SYMBOLS, last)) page(2);
        else if (last >= KeyMapper.VK_F1 && last <= KeyMapper.VK_F24) page(3);
        else page(0);
    }

    private HubToolbarGrid grid(LinearLayout form, int columns) {
        HubToolbarGrid grid = new HubToolbarGrid(ui, dp(48), columns, dp(6));
        grid.setPadding(0, dp(8), 0, 0);
        form.addView(grid, -1, -2);
        return grid;
    }

    private void page(int page) {
        for (int i = 0; i < tabs.getChildCount(); i++)
            style((Button) tabs.getChildAt(i), i == page, true);
        keys.removeAllViews();
        if (page == 0) {
            for (int i = 0; i < COMMON.length; i++) addKey(keys, COMMON[i], COMMON_LABELS[i]);
        } else if (page == 1) {
            for (int code = 'A'; code <= 'Z'; code++) addKey(keys, code, null);
        } else if (page == 2) {
            for (int code = '0'; code <= '9'; code++) addKey(keys, code, null);
            for (int code : SYMBOLS) addKey(keys, code, null);
        } else {
            for (int code = KeyMapper.VK_F1; code <= KeyMapper.VK_F24; code++) addKey(keys, code, null);
        }
        highlight(keys);
    }

    private Button button(String label) {
        Button button = new Button(ui);
        button.setAllCaps(false);
        button.setGravity(Gravity.CENTER);
        button.setText(label);
        button.setTextSize(13);
        button.setMinWidth(0);
        button.setMinHeight(dp(48));
        button.setPadding(dp(1), dp(4), dp(1), dp(4));
        button.setStateListAnimator(null);
        HubMotion.tapFeedback(button);
        return button;
    }

    private void addKey(HubToolbarGrid grid, int code, String label) {
        String token = HubShortcutBindings.formatChord(new int[]{code});
        Button button = button(label == null ? token : label);
        button.setTag(code);
        button.setContentDescription("选择按键 " + token);
        button.setOnClickListener(v -> choose(code));
        grid.addView(button);
    }

    private void choose(int code) {
        if (single) {
            field.setText(HubShortcutBindings.formatChord(new int[]{code}));
            return;
        }
        boolean modifier = contains(MODIFIERS, code);
        int[] updated = new int[chord.length + 1];
        int count = 0;
        for (int old : chord) if (contains(MODIFIERS, old) && old != code) updated[count++] = old;
        if (!modifier || !contains(chord, code)) updated[count++] = code;
        if (modifier) for (int old : chord) if (!contains(MODIFIERS, old)) updated[count++] = old;
        field.setText(HubShortcutBindings.formatChord(Arrays.copyOf(updated, count)));
    }

    private void sync() {
        try {
            chord = HubShortcutBindings.parseChord(field.getText().toString());
        } catch (JSONException incomplete) {
            chord = new int[0];
        }
        highlight(mods);
        highlight(keys);
    }

    private void highlight(HubToolbarGrid grid) {
        for (int i = 0; i < grid.getChildCount(); i++) {
            Button button = (Button) grid.getChildAt(i);
            style(button, contains(chord, (int) button.getTag()), false);
        }
    }

    private void style(Button button, boolean active, boolean tab) {
        button.setSelected(active);
        button.setTextColor(active ? accent : text);
        button.setBackground(HubUiKit.rounded(ui, active ? selected : tab ? 0 : normal, 10));
    }

    private static boolean contains(int[] codes, int code) {
        for (int key : codes) if (key == code) return true;
        return false;
    }

    private int dp(int value) { return HubUiKit.dp(ui, value); }
}
