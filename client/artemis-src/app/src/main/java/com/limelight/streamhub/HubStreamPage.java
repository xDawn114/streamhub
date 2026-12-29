package com.limelight.streamhub;

import android.content.Context;
import android.content.res.ColorStateList;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;

import java.util.function.IntConsumer;

/** Content hosted by the toolbar's single scroll view. */
public final class HubStreamPage extends LinearLayout {
    private LinearLayout content;
    private final Runnable resetScroll;
    private boolean closed;
    private Runnable leavePrompt;

    HubStreamPage(Context context, Runnable resetScroll) {
        super(HubStreamUi.context(context));
        this.resetScroll = resetScroll;
        setOrientation(VERTICAL);
        content = column();
        addView(content);
    }

    private LinearLayout column() {
        LinearLayout view = HubUiKit.column(getContext());
        view.setPadding(dp(4), dp(6), dp(4), dp(8));
        view.setLayoutParams(new LayoutParams(-1, -2));
        return view;
    }

    public boolean active() { return !closed; }
    void close() { closed = true; back(); removeAllViews(); }
    public void add(View view) { content.addView(view, new LayoutParams(-1, -2)); }
    public void clear() { back(); content.removeAllViews(); }
    public void message(String value) { content.addView(note(getContext(), value), new LayoutParams(-1, -2)); }
    public void choices(String[] labels, int selected, IntConsumer changed) {
        add(choiceList(getContext(), labels, selected, changed));
    }
    public Button action(String title, Runnable run) {
        return action(title, v -> run.run());
    }
    Button action(String title, View.OnClickListener listener) {
        Button button = button(title, HubStreamUi.TEXT, listener);
        content.addView(button, new LayoutParams(-1, -2));
        return button;
    }

    public void confirm(String title, String message, String action, boolean danger, Runnable run) {
        LinearLayout prompt = column();
        TextView heading = note(getContext(), title);
        heading.setTextColor(HubStreamUi.TEXT);
        heading.setTypeface(null, android.graphics.Typeface.BOLD);
        prompt.addView(heading);
        prompt.addView(note(getContext(), message));
        prompt.addView(button(action, danger ? HubStreamUi.DANGER : HubStreamUi.ACCENT, v -> {
            back();
            run.run();
        }));
        prompt.addView(button("取消", HubStreamUi.TEXT, v -> back()));
        showPrompt(prompt, null);
        prompt.getChildAt(0).sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED);
    }

    void showPrompt(View prompt, Runnable exit) {
        back();
        content.setVisibility(GONE);
        leavePrompt = exit;
        addView(prompt, new LayoutParams(-1, -2));
        resetScroll.run();
    }

    boolean back() {
        if (getChildCount() < 2) return false;
        Runnable exit = leavePrompt;
        leavePrompt = null;
        removeViewAt(1);
        if (exit != null) exit.run();
        content.setVisibility(VISIBLE);
        resetScroll.run();
        return true;
    }

    private Button button(String title, int color, View.OnClickListener listener) {
        Button button = new Button(getContext());
        button.setText(title);
        button.setTextColor(color);
        button.setAllCaps(false);
        button.setMinimumHeight(dp(48));
        button.setOnClickListener(listener);
        return button;
    }

    public static RadioGroup choiceList(Context context, String[] labels, int selected, IntConsumer changed) {
        RadioGroup group = new RadioGroup(context);
        for (int i = 0; i < labels.length; i++) {
            RadioButton row = new RadioButton(context);
            row.setId(View.generateViewId());
            row.setText(labels[i]);
            row.setTextColor(HubStreamUi.TEXT);
            row.setButtonTintList(ColorStateList.valueOf(HubStreamUi.ACCENT));
            row.setMinimumHeight(HubUiKit.dp(context, 48));
            group.addView(row, new RadioGroup.LayoutParams(-1, -2));
            if (i == selected) group.check(row.getId());
        }
        group.setOnCheckedChangeListener((view, id) -> {
            int index = view.indexOfChild(view.findViewById(id));
            if (index >= 0) changed.accept(index);
        });
        return group;
    }

    static TextView note(Context context, String value) {
        TextView note = new TextView(context);
        note.setText(value);
        note.setTextColor(HubStreamUi.MUTED);
        note.setTextSize(14);
        note.setPadding(0, HubUiKit.dp(context, 6), 0, HubUiKit.dp(context, 6));
        return note;
    }

    private int dp(int value) { return HubUiKit.dp(getContext(), value); }
}
