package com.limelight.streamhub;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.text.InputType;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import com.limelight.streamhub.HubQuickBarModel.Group;
import com.limelight.streamhub.HubQuickBarModel.Item;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.json.JSONException;

/** All changes, including group selection, stay local until the outer dialog is saved. */
public final class HubQuickBarEditor {
    private final Activity activity;
    private final boolean streaming;
    private final Context ui;
    private final HubQuickBarModel draft;
    private final LinearLayout content;
    private final ScrollView scroll;
    private int firstRow;
    private AlertDialog child;

    /** In-session entry point. Never starts an Activity or dispatches an action. */
    public static AlertDialog show(Activity activity, Runnable onSaved) {
        return new HubQuickBarEditor(activity, true, HubQuickBarModel.load(activity)).open(onSaved);
    }

    static AlertDialog showSettings(Activity activity, Runnable onSaved) {
        return new HubQuickBarEditor(activity, false, HubQuickBarModel.load(activity)).open(onSaved);
    }

    static AlertDialog showMenu(Activity activity, boolean streaming, int section, Runnable onSaved) {
        HubQuickBarModel menu = HubQuickBarModel.loadMenu(activity);
        menu.activeIndex = section;
        return new HubQuickBarEditor(activity, streaming, menu).open(onSaved);
    }

    private HubQuickBarEditor(Activity activity, boolean streaming, HubQuickBarModel draft) {
        this.activity = activity;
        this.streaming = streaming;
        ui = streaming ? HubStreamUi.context(activity) : HubStreamUi.hubContext(activity);
        this.draft = draft;
        content = HubUiKit.column(ui);
        content.setMotionEventSplittingEnabled(false);
        content.setPadding(dp(8), dp(4), dp(8), dp(8));
        scroll = scroll(content);
    }

    private AlertDialog.Builder dialog() {
        return streaming ? HubStreamUi.dialog(activity) : HubStreamUi.hubDialog(activity);
    }

    private AlertDialog open(Runnable onSaved) {
        render();
        AlertDialog editor = dialog().setTitle(draft.menu ? "编辑常用快捷键" : "编辑快捷栏").setView(scroll)
                .setNeutralButton(draft.menu ? "添加" : "添加按钮", null).setNegativeButton("取消", null)
                .setOnDismissListener(d -> {
                    // The stream can close the outer dialog while a form is still open.
                    if (child != null) child.dismiss();
                })
                .setPositiveButton("保存", null).show();
        editor.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> addItem());
        editor.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            try {
                if (!draft.save(activity)) {
                    message("未保存，请重试");
                    return;
                }
            } catch (JSONException error) {
                message(error.getMessage());
                return;
            }
            editor.dismiss();
            onSaved.run();
        });
        return editor;
    }

    private void render() {
        content.removeAllViews();
        if (draft.recovered) note(content, "原配置无法读取。保存将替换原配置，取消可保留原数据。");
        Group group = draft.activeGroup();
        LinearLayout header = new LinearLayout(ui);
        content.addView(header);
        Button selected = button(header, (draft.menu ? "" : "分组：") + group.name + " ▾", this::chooseGroup, true);
        selected.setTextColor(streaming ? HubStreamUi.ACCENT : HubTheme.accent(activity));
        if (draft.menu) {
            button(header, "恢复默认", this::resetSection, false).setTextSize(14);
        } else {
            button(header, "管理", this::manageGroup, false).setContentDescription("管理分组");
        }
        if (group.items.isEmpty()) note(content, draft.menu ? "点“添加”设置快捷键。" : "点“添加按钮”开始编辑。");
        else if (!draft.menu) note(content, "点按钮可编辑或删除，拖动 ≡ 或点箭头排序。");
        firstRow = content.getChildCount();
        for (int i = 0; i < group.items.size(); i++) {
            int index = i;
            Item item = group.items.get(index);
            LinearLayout row = new LinearLayout(ui);
            row.setMotionEventSplittingEnabled(false);
            row.setBaselineAligned(false);
            row.setGravity(Gravity.CENTER_VERTICAL);
            content.addView(row);
            row.addView(new DragHandle(row, item.name), dp(48), LinearLayout.LayoutParams.MATCH_PARENT);
            boolean pinned = draft.activeIndex == HubQuickBarModel.COMBOS && i < draft.pinned;
            button(row, (pinned ? "★ " : "") + item.label(), () -> editItem(index, item), true).setTextSize(14);
            moveButton(row, group.items, index, -1);
            moveButton(row, group.items, index, 1);
        }
    }

    private final class DragHandle extends TextView implements Runnable {
        private final LinearLayout row;
        private final int slop = ViewConfiguration.get(ui).getScaledTouchSlop();
        private int from = -1, target, scrollStep;
        private float downY, pointerY, grabOffset;
        private boolean dragging;

        DragHandle(LinearLayout row, String name) {
            super(ui);
            this.row = row;
            setText("≡");
            setTextSize(24);
            setGravity(Gravity.CENTER);
            setTextColor(streaming ? HubStreamUi.MUTED : HubTheme.muted(activity));
            setContentDescription("拖动排序" + name);
            // The adjacent, named arrow buttons provide the accessible actions.
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_CANCEL || event.getPointerCount() != 1) {
                finish(false);
                return true;
            }
            // Undo the preview translation and scrolling in the handle-local event coordinates.
            float y = event.getY() + getTop() + row.getY() + content.getTop() - scroll.getScrollY();
            if (action == MotionEvent.ACTION_DOWN) {
                row.requestDisallowInterceptTouchEvent(true);
                from = target = content.indexOfChild(row);
                downY = y;
                grabOffset = event.getY() + getTop();
                return true;
            }
            if (from < 0) return true;
            if (!dragging && action == MotionEvent.ACTION_MOVE && Math.abs(y - downY) > slop) {
                dragging = true;
                row.setTranslationZ(dp(4));
                int color = streaming ? HubStreamUi.SELECTED : HubTheme.selected(activity);
                row.setBackground(HubUiKit.rounded(ui, color, 8));
            }
            float x = event.getX() + getLeft() + row.getLeft() + content.getLeft();
            boolean inside = x >= 0 && x < scroll.getWidth() && y >= 0 && y < scroll.getHeight();
            if (dragging && inside) {
                pointerY = y;
                preview();
            }
            if (action == MotionEvent.ACTION_UP) {
                finish(inside && y + scroll.getScrollY() >= firstTop());
            } else if (dragging) {
                updateAutoScroll(inside);
            }
            return true;
        }

        private int firstTop() {
            return content.getTop() + content.getChildAt(firstRow).getTop();
        }

        // Keep the actual view order and draft untouched until a valid drop.
        private void preview() {
            float y = pointerY + scroll.getScrollY() - content.getTop();
            target = from;
            for (int i = firstRow; i < content.getChildCount(); i++) {
                View other = content.getChildAt(i);
                if (other == row) continue;
                float middle = (other.getTop() + other.getBottom()) / 2f;
                int shift = 0;
                if (i < from && y <= middle) shift = -1;
                if (i > from && y >= middle) shift = 1;
                target += shift;
                other.setTranslationY(-shift * row.getHeight());
            }
            row.setTranslationY(y - grabOffset - row.getTop());
        }

        private void updateAutoScroll(boolean inside) {
            int edge = Math.min(dp(48), scroll.getHeight() / 3);
            float depth = pointerY < edge ? pointerY - edge : Math.max(0, pointerY - (scroll.getHeight() - edge));
            int step = inside ? Math.round(depth / 6f) : 0;
            if (scrollStep == 0 && step != 0) postOnAnimation(this);
            if (scrollStep != 0 && step == 0) removeCallbacks(this);
            scrollStep = step;
        }

        @Override public void run() {
            if (scrollStep == 0) return;
            int before = scroll.getScrollY();
            // Keep the first drop target under the finger instead of scrolling into the header.
            int top = Math.min(before, firstTop());
            scroll.scrollTo(0, Math.max(top, before + scrollStep));
            if (before == scroll.getScrollY()) {
                scrollStep = 0;
                return;
            }
            preview();
            postOnAnimation(this);
        }

        private void finish(boolean drop) {
            if (from < 0) return;
            removeCallbacks(this);
            scrollStep = 0;
            row.requestDisallowInterceptTouchEvent(false);
            int source = from;
            from = -1;
            if (!dragging) return;
            dragging = false;
            row.setTranslationZ(0);
            row.setBackground(null);
            for (int i = firstRow; i < content.getChildCount(); i++) content.getChildAt(i).setTranslationY(0);
            if (drop && target != source) {
                draft.moveItem(source - firstRow, target - firstRow);
                render();
            }
        }

        @Override protected void onDetachedFromWindow() {
            finish(false);
            super.onDetachedFromWindow();
        }
    }

    private void moveButton(LinearLayout row, List<Item> items, int index, int step) {
        int target = index + step;
        Button arrow = button(row, step < 0 ? "↑" : "↓", () -> {
            draft.moveItem(index, target);
            render();
        }, false);
        arrow.setContentDescription((step < 0 ? "上移" : "下移") + items.get(index).name);
        if (target < 0 || target >= items.size()) {
            arrow.setEnabled(false);
            arrow.setAlpha(.35f);
        }
    }

    private void chooseGroup() {
        String[] names = new String[draft.groups.size()];
        for (int i = 0; i < names.length; i++) names[i] = draft.groups.get(i).name;
        AlertDialog.Builder picker = dialog().setTitle(draft.menu ? "常用快捷键" : "选择分组")
                .setSingleChoiceItems(names, draft.activeIndex, (d, index) -> {
            draft.activeIndex = index;
            d.dismiss();
            render();
            scroll.scrollTo(0, 0);
        });
        if (!draft.menu) picker.setPositiveButton("新建分组", (d, w) -> newGroup());
        child = picker.setNegativeButton("取消", null).show();
    }

    private void resetSection() {
        child = dialog().setTitle("恢复“" + draft.activeGroup().name + "”的默认设置？")
                .setNegativeButton("取消", null).setPositiveButton("恢复", (d, w) -> {
                    draft.resetSection();
                    render();
                    scroll.scrollTo(0, 0);
                }).show();
    }

    private void manageGroup() {
        Group group = draft.activeGroup();
        List<String> actions = new ArrayList<>();
        actions.add("新建分组");
        actions.add("重命名分组");
        if (draft.activeIndex > 0) actions.add("上移分组");
        if (draft.activeIndex + 1 < draft.groups.size()) actions.add("下移分组");
        if (draft.groups.size() > 1) actions.add("删除分组");
        child = dialog().setTitle(group.name).setItems(actions.toArray(new String[0]), (d, w) -> {
            switch (actions.get(w)) {
                case "新建分组": newGroup(); return;
                case "重命名分组": nameGroup(group, false); return;
                case "上移分组": draft.moveGroup(draft.activeIndex - 1); break;
                case "下移分组": draft.moveGroup(draft.activeIndex + 1); break;
                case "删除分组":
                    child = dialog().setTitle("删除分组？").setMessage("将移除“" + group.name + "”及组内所有按钮。")
                            .setNegativeButton("取消", null).setPositiveButton("删除", (confirm, which) -> {
                                draft.deleteGroup();
                                render();
                            }).show();
                    return;
            }
            render();
        }).setNegativeButton("取消", null).show();
    }

    private void newGroup() {
        child = dialog().setTitle("新建分组").setItems(new String[]{"空白分组", "常用预设", "Codex 预设"},
                (d, w) -> nameGroup(w == 0 ? new Group("") : HubQuickBarModel.preset(w == 2), true))
                .setNegativeButton("取消", null).show();
    }

    private void nameGroup(Group group, boolean create) {
        LinearLayout form = form();
        String initial = group.name;
        if (create && !initial.isEmpty()) initial += " 副本";
        EditText name = field(form, "分组名称", initial);
        AlertDialog edit = dialog().setTitle(create ? "新建分组" : "重命名分组").setView(scroll(form))
                .setNegativeButton("取消", null).setPositiveButton("确定", null).show();
        child = edit;
        edit.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            try {
                draft.putGroup(group, name.getText().toString());
            } catch (JSONException error) {
                name.setError(error.getMessage());
                return;
            }
            edit.dismiss();
            render();
            scroll.scrollTo(0, 0);
        });
    }

    private void addItem() {
        if (draft.menu) {
            editItem(draft.activeGroup().items.size(), new Item("", HubQuickBarModel.KEYS));
            return;
        }
        List<Item> options = HubQuickBarModel.choices();
        int builtIn = options.size();
        Set<String> labelsSeen = new HashSet<>();
        for (Item option : options) labelsSeen.add(option.label());
        for (Group section : HubQuickBarModel.loadMenu(activity).groups) {
            for (Item item : section.items) {
                if (labelsSeen.add(item.label())) options.add(item);
            }
        }
        int imported = options.size();
        try {
            String json = activity.getSharedPreferences(HubShortcutBindings.PREFS, Context.MODE_PRIVATE)
                    .getString(HubShortcutBindings.KEY, "");
            if (!json.isEmpty()) {
                for (HubShortcutBindings.Binding binding : HubShortcutBindings.parse(json))
                    options.add(new Item(binding.name, HubQuickBarModel.KEYS, binding.keys));
            }
        } catch (JSONException | ClassCastException invalid) {
            message("已导入的快捷键格式无效，请到设置重新导入");
        }
        String[] labels = new String[options.size() + 1];
        labels[0] = "自定义组合键";
        for (int i = 0; i < options.size(); i++)
            labels[i + 1] = (i < builtIn ? "" : i < imported ? "常用 · " : "已导入 · ") + options.get(i).label();
        child = dialog().setTitle("添加按钮").setItems(labels, (d, w) -> {
            Item item = w == 0 ? new Item("", HubQuickBarModel.KEYS) : options.get(w - 1);
            editItem(draft.activeGroup().items.size(), item);
        }).setNegativeButton("取消", null).show();
    }

    private void editItem(int index, Item item) {
        Group group = draft.activeGroup();
        boolean adding = index == group.items.size();
        LinearLayout form = form();
        boolean single = draft.menu && draft.activeIndex == HubQuickBarModel.SINGLES;
        String original = HubShortcutBindings.formatChord(item.keys);
        EditText name = field(form, "按钮名称", item.name.equals(original) ? "" : item.name);
        EditText keys = null;
        if (HubQuickBarModel.KEYS.equals(item.action)) {
            form.setFocusableInTouchMode(true);
            form.requestFocus();
            name.setHint("按钮名称（选填）");
            name.setContentDescription("按钮名称");
            keys = field(form, single ? "按键" : "组合键", original);
            new HubChordPicker(form, keys, streaming, single);
        } else if (HubQuickBarModel.QUICK_SAVE.equals(item.action)) {
            note(form, "在 Windows 资源管理器中选中文件，点此按钮即可后台下载到本机。");
        }
        String title = draft.menu ? (single ? "按键" : "组合键") : "按钮";
        AlertDialog.Builder builder = dialog().setTitle((adding ? "添加" : "编辑") + title)
                .setView(scroll(form)).setNegativeButton("取消", null).setPositiveButton("确定", null);
        if (!adding) builder.setNeutralButton("删除", (d, w) -> {
            draft.deleteItem(index);
            render();
        });
        AlertDialog edit = builder.show();
        child = edit;
        EditText chord = keys;
        edit.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            int[] codes = item.keys;
            if (chord != null) {
                try {
                    codes = HubShortcutBindings.parseChord(chord.getText().toString());
                    if (draft.menu) HubQuickBarModel.checkMenuKeys(draft.activeIndex, codes);
                } catch (JSONException error) {
                    chord.setError(error.getMessage());
                    return;
                }
            }
            try {
                String value = name.getText().toString().trim();
                String label = HubShortcutBindings.checkedName(value.isEmpty() && chord != null
                        ? HubShortcutBindings.formatChord(codes) : value);
                group.put(index, new Item(label, item.action, codes));
            } catch (JSONException error) {
                name.setError(error.getMessage());
                return;
            }
            edit.dismiss();
            render();
            if (adding) scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
        });
    }

    private LinearLayout form() {
        LinearLayout form = HubUiKit.column(ui);
        form.setPadding(dp(24), dp(8), dp(24), dp(8));
        return form;
    }

    private EditText field(LinearLayout form, String hint, String value) {
        EditText input = new EditText(ui);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setHint(hint);
        input.setText(value);
        input.setSelectAllOnFocus(true);
        input.setMinimumHeight(dp(48));
        form.addView(input);
        return input;
    }

    private Button button(LinearLayout row, String label, Runnable action, boolean wide) {
        Button button = new Button(ui, null, android.R.attr.borderlessButtonStyle);
        button.setAllCaps(false);
        button.setText(label);
        button.setTextSize(wide ? 15 : 17);
        button.setTextColor(streaming ? HubStreamUi.TEXT : HubTheme.text(activity));
        button.setGravity(Gravity.CENTER_VERTICAL | (wide ? Gravity.START : Gravity.CENTER_HORIZONTAL));
        button.setMinWidth(dp(48));
        button.setMinimumWidth(dp(48));
        button.setMinHeight(dp(48));
        button.setPadding(dp(6), dp(6), dp(6), dp(6));
        button.setOnClickListener(v -> action.run());
        row.addView(button, new LinearLayout.LayoutParams(wide ? 0 : -2, -2, wide ? 1 : 0));
        return button;
    }

    private void note(LinearLayout parent, String text) {
        parent.addView(HubUiKit.label(ui, text, 13, streaming ? HubStreamUi.MUTED : HubTheme.muted(activity), 2));
    }

    private ScrollView scroll(LinearLayout column) {
        ScrollView view = new ScrollView(ui);
        view.addView(column);
        return view;
    }

    private int dp(int value) {
        return HubUiKit.dp(ui, value);
    }

    private void message(String text) {
        Toast.makeText(activity, text, Toast.LENGTH_LONG).show();
    }
}
