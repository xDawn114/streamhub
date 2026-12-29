package com.limelight.streamhub;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.SeekBar;
import android.widget.TextView;
import java.util.function.IntConsumer;
import java.util.function.Consumer;

final class HubOpticsPanel {
    private static final String[] MATERIALS = {"纯净", "柔和", "动态"};
    private final HubActivity activity;
    private final View material;
    private final LinearLayout details;
    private final Button advanced;
    private final HubSwitch enabled, reveal, shimmer;
    private final InlineChoice flow, frost;
    private final Button palette, location;
    private final Button[] swatches = new Button[3];
    private final SeekBar strength, speed, intensity;
    private final Preview preview;
    private HubOptics state;
    private InlineChoice expandedChoice;
    private boolean loading;

    static void add(HubActivity activity, LinearLayout parent) {
        new HubOpticsPanel(activity, parent);
    }

    private HubOpticsPanel(HubActivity activity, LinearLayout parent) {
        this.activity = activity;
        state = HubTheme.optics(activity);
        material = activity.settingLink(parent, "背景质感", "", v -> chooseMaterial());
        advanced = button(parent, "高级外观（可选）", this::toggleAdvanced);
        androidx.core.view.ViewCompat.setStateDescription(advanced, "已收起");
        details = new LinearLayout(activity);
        details.setOrientation(LinearLayout.VERTICAL);
        details.setVisibility(View.GONE);
        parent.addView(details, new LinearLayout.LayoutParams(-1, -2));
        enabled = toggle(details, "启用背景效果", value -> update(0, value ? 1 : 0));
        flow = new InlineChoice(details, "背景流动", new String[]{"持续柔动", "交互时流动", "静止光场"}, i -> update(1, i));
        frost = new InlineChoice(details, "玻璃磨砂", new String[]{"标准磨砂", "高清晰重磨砂"}, i -> update(3, i));
        reveal = toggle(details, "鼠标随动流光", value -> update(2, value ? 1 : 0));
        palette = choice(details, "配色方案", HubOptics.PALETTES, () -> state.palette, i -> update(4, i));
        for (int i = 0; i < swatches.length; i++) {
            final int channel = i;
            swatches[i] = button(details, new String[]{"主光晕", "辅光晕", "闪烁高光"}[i], () -> colorPicker(channel));
        }
        shimmer = toggle(details, "柔光闪烁", value -> update(8, value ? 1 : 0));
        location = choice(details, "闪烁位置", HubOptics.LOCATIONS, () -> state.locationIndex(), i -> update(11, HubOptics.locationAt(i)));
        preview = new Preview(activity, (x, y) -> {
            store(state.withAnchor(x, y));
            summary(location, "闪烁位置", HubOptics.LOCATIONS[state.locationIndex()]);
            previewChanged();
        });
        details.addView(preview, new LinearLayout.LayoutParams(-1, dp(104)));
        intensity = slider(details, "背景浓淡", 100, value -> update(14, value));
        strength = slider(details, "闪烁亮度", 100, value -> update(9, value));
        speed = slider(details, "流动与呼吸速度", 100, value -> update(10, value));
        button(details, "恢复默认", () -> { store(HubOptics.DEFAULT); sync(); });
        sync();
    }

    private void chooseMaterial() {
        HubStreamUi.hubDialog(activity).setTitle("背景质感")
                .setSingleChoiceItems(MATERIALS, state.material(), (dialog, index) -> {
                    dialog.dismiss();
                    store(state.withMaterial(index));
                    sync();
                })
                .setNegativeButton("取消", null).show();
    }

    private void toggleAdvanced() {
        boolean open = details.getVisibility() != View.VISIBLE;
        if (!open) showChoice(null);
        details.setVisibility(open ? View.VISIBLE : View.GONE);
        advanced.setText(open ? "收起高级外观" : "高级外观（可选）");
        androidx.core.view.ViewCompat.setStateDescription(advanced, open ? "已展开" : "已收起");
    }

    private void update(int index, int value) {
        if (loading) return;
        HubOptics s = state;
        if (index == 4) { store(s.selectPalette(value)); sync(); return; }
        store(new HubOptics(index == 0 ? value != 0 : s.enabled, index == 1 ? value : s.flow,
                index == 2 ? value != 0 : s.reveal, index == 3 ? value != 0 : s.heavy, s.palette,
                s.primary, s.secondary, s.highlight, index == 8 ? value != 0 : s.shimmer,
                index == 9 ? value / 100f : s.strength, index == 10 ? value / 100f : s.speed,
                index == 11 ? value : s.location, s.x, s.y, index == 14 ? value / 100f : s.intensity));
        if (index == 9 || index == 10 || index == 14) { previewChanged(); return; }
        sync();
    }

    private void store(HubOptics next) { state = next; state.save(activity); }
    private void previewChanged() { preview.state = state; preview.invalidate(); }

    private void sync() {
        loading = true;
        enabled.setChecked(state.enabled); reveal.setChecked(state.reveal); shimmer.setChecked(state.shimmer);
        activity.settingValue(material, MATERIALS[state.material()]);
        flow.select(state.flow);
        frost.select(state.heavy ? 1 : 0);
        summary(palette, "配色方案", HubOptics.PALETTES[state.palette]);
        summary(location, "闪烁位置", HubOptics.LOCATIONS[state.locationIndex()]);
        strength.setProgress(Math.round(state.strength * 100)); speed.setProgress(Math.round(state.speed * 100));
        intensity.setProgress(Math.round(state.intensity * 100));
        for (int i = 0; i < swatches.length; i++) {
            GradientDrawable color = new GradientDrawable();
            color.setColor(0xff000000 | state.swatch(i)); color.setCornerRadius(dp(3)); color.setBounds(0,0,dp(16),dp(16));
            swatches[i].setCompoundDrawablePadding(dp(8));
            swatches[i].setCompoundDrawablesRelative(color, null, null, null);
        }
        previewChanged();
        loading = false;
    }

    private void showChoice(InlineChoice next) {
        if (expandedChoice == next) return;
        InlineChoice previous = expandedChoice;
        expandedChoice = next;
        if (previous != null) previous.setExpanded(false);
        if (next != null) next.setExpanded(true);
    }

    private final class InlineChoice {
        private final String title;
        private final String[] labels;
        private final Button header;
        private final RadioGroup group;
        private int selected;

        InlineChoice(LinearLayout target, String title, String[] labels, IntConsumer onChange) {
            this.title = title;
            this.labels = labels;
            header = button(target, title, () -> showChoice(expandedChoice == this ? null : this));
            group = new RadioGroup(activity);
            group.setOrientation(RadioGroup.VERTICAL);
            group.setVisibility(View.GONE);
            LinearLayout.LayoutParams groupSize = new LinearLayout.LayoutParams(-1, -2);
            groupSize.setMarginStart(dp(16));
            target.addView(group, groupSize);
            for (int i = 0; i < labels.length; i++) {
                int index = i;
                RadioButton option = new RadioButton(activity);
                option.setId(View.generateViewId());
                option.setText(labels[i]);
                option.setTextColor(HubTheme.text(activity));
                option.setButtonTintList(android.content.res.ColorStateList.valueOf(HubTheme.accent(activity)));
                option.setMinHeight(dp(48));
                option.setPaddingRelative(dp(16), dp(8), dp(8), dp(8));
                option.setBackground(HubGlass.field(activity));
                RadioGroup.LayoutParams size = new RadioGroup.LayoutParams(-1, -2);
                size.bottomMargin = dp(8);
                group.addView(option, size);
                option.setOnClickListener(v -> {
                    if (index != selected) onChange.accept(index);
                    if (option.hasFocus()) header.requestFocus();
                    showChoice(null);
                });
            }
        }

        void select(int index) {
            selected = index;
            group.check(group.getChildAt(index).getId());
            updateHeader();
        }

        void setExpanded(boolean expanded) {
            group.setVisibility(expanded ? View.VISIBLE : View.GONE);
            updateHeader();
        }

        private void updateHeader() {
            boolean expanded = group.getVisibility() == View.VISIBLE;
            header.setText(title + " · " + labels[selected] + (expanded ? "  ▴" : "  ▾"));
            androidx.core.view.ViewCompat.setStateDescription(header, expanded ? "已展开" : "已收起");
        }
    }

    private Button choice(LinearLayout target, String title, String[] labels, java.util.function.IntSupplier current, IntConsumer onChange) {
        return button(target, title, () -> HubStreamUi.hubDialog(activity).setTitle(title)
                .setSingleChoiceItems(labels, current.getAsInt(), (dialog, i) -> { dialog.dismiss(); onChange.accept(i); }).show());
    }

    private void colorPicker(int index) {
        String title = new String[]{"主光晕", "辅光晕", "闪烁高光"}[index];
        EditText color = new EditText(activity);
        color.setSingleLine(true); color.setTextColor(HubTheme.text(activity));
        color.setText(String.format(java.util.Locale.ROOT, "#%06X", state.swatch(index)));
        color.setSelectAllOnFocus(true); color.setContentDescription(title);
        color.setBackground(HubGlass.field(activity)); color.setPadding(dp(12),dp(10),dp(12),dp(10));
        LinearLayout content = new LinearLayout(activity); content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(20),dp(12),dp(20),0);
        Preview draft = new Preview(activity, null);
        content.addView(draft, new LinearLayout.LayoutParams(-1, dp(76)));
        HubOptics initial = state;
        float[] hsv = new float[3];
        SeekBar[] bars = new SeekBar[3];
        boolean[] updating = {false};
        Runnable show = () -> {
            int rgb = android.graphics.Color.HSVToColor(hsv) & 0xffffff;
            draft.state = withSwatch(initial, index, rgb);
            draft.invalidate();
        };
        IntConsumer setColor = rgb -> {
            android.graphics.Color.colorToHSV(0xff000000 | rgb, hsv);
            bars[0].setProgress(Math.round(hsv[0])); bars[1].setProgress(Math.round(100 * hsv[1]));
            bars[2].setProgress(Math.round(100 * hsv[2])); show.run();
        };
        LinearLayout row = new LinearLayout(activity);
        content.addView(row, new LinearLayout.LayoutParams(-1, -2));
        for (int rgb : new int[]{0x529bff, 0x48d9bd, 0x9e83ff, 0xe983c2, 0xebb66c, 0x599dd1}) {
            Button chip = new Button(activity);
            chip.setContentDescription(String.format(java.util.Locale.ROOT, "#%06X", rgb));
            GradientDrawable fill = new GradientDrawable(); fill.setColor(0xff000000 | rgb); fill.setCornerRadius(dp(8));
            chip.setBackground(fill);
            LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, dp(44), 1);
            size.setMargins(dp(2),dp(6),dp(2),dp(4)); row.addView(chip, size);
            chip.setOnClickListener(v -> color.setText(String.format(java.util.Locale.ROOT, "#%06X", rgb)));
        }
        String[] names = {"色相", "饱和度", "亮度"};
        for (int i = 0; i < 3; i++) {
            final int channel = i;
            bars[i] = slider(content, names[i], i == 0 ? 359 : 100, progress -> {
                hsv[channel] = channel == 0 ? progress : progress / 100f;
                updating[0] = true;
                color.setText(String.format(java.util.Locale.ROOT, "#%06X", android.graphics.Color.HSVToColor(hsv) & 0xffffff));
                updating[0] = false;
                show.run();
            });
        }
        content.addView(color, new LinearLayout.LayoutParams(-1,-2));
        color.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                String text = s.toString().trim();
                if (!updating[0] && text.matches("#?[0-9a-fA-F]{6}"))
                    setColor.accept(Integer.parseInt(text.replace("#", ""), 16));
            }
            @Override public void afterTextChanged(android.text.Editable s) { }
        });
        setColor.accept(initial.swatch(index));
        android.widget.ScrollView scroll = new android.widget.ScrollView(activity); scroll.addView(content);
        android.app.AlertDialog dialog = HubStreamUi.hubDialog(activity).setTitle(title).setView(scroll)
                .setNegativeButton("取消", null).setPositiveButton("确定", null).show();
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            String text = color.getText().toString().trim();
            if (!text.matches("#?[0-9a-fA-F]{6}")) { color.setError("请输入六位十六进制颜色"); return; }
            int rgb = Integer.parseInt(text.startsWith("#") ? text.substring(1) : text, 16);
            store(withSwatch(state, index, rgb));
            dialog.dismiss(); sync();
        });
    }

    static HubOptics withSwatch(HubOptics s, int index, int rgb) {
        return new HubOptics(s.enabled, s.flow, s.reveal, s.heavy, 4, index == 0 ? rgb : s.swatch(0),
                index == 1 ? rgb : s.swatch(1), index == 2 ? rgb : s.swatch(2), s.shimmer, s.strength, s.speed, s.location, s.x, s.y, s.intensity);
    }

    private HubSwitch toggle(LinearLayout target, String name, Consumer<Boolean> change) {
        HubSwitch control = new HubSwitch(activity);
        control.setText(name); control.setTextColor(HubTheme.text(activity)); control.setMinHeight(dp(48));
        control.setOnCheckedChangeListener((button, checked) -> change.accept(checked));
        target.addView(control, new LinearLayout.LayoutParams(-1,-2));
        return control;
    }

    private SeekBar slider(LinearLayout target, String name, int max, IntConsumer change) {
        TextView label = new TextView(activity); label.setText(name); label.setTextColor(HubTheme.text(activity));
        label.setPadding(0,dp(8),0,0); target.addView(label);
        SeekBar bar = new SeekBar(activity); bar.setMax(max); bar.setContentDescription(name);
        var tint = android.content.res.ColorStateList.valueOf(HubTheme.accent(activity));
        bar.setProgressTintList(tint); bar.setThumbTintList(tint);
        target.addView(bar, new LinearLayout.LayoutParams(-1,dp(48)));
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar seek, int progress, boolean fromUser) { if (fromUser) change.accept(progress); }
            @Override public void onStartTrackingTouch(SeekBar seek) { }
            @Override public void onStopTrackingTouch(SeekBar seek) { }
        });
        return bar;
    }

    private Button button(LinearLayout target, String name, Runnable action) {
        Button button = new Button(activity); button.setText(name);
        HubButtons.apply(button, false);
        button.setGravity(android.view.Gravity.CENTER_VERTICAL | android.view.Gravity.START);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1,-2); params.bottomMargin = dp(8);
        target.addView(button, params); button.setOnClickListener(view -> action.run()); return button;
    }

    private void summary(Button button, String title, String caption) { button.setText(title + " · " + caption + "  ▾"); }
    private int dp(int value) { return HubUiKit.dp(activity, value); }

    private interface AnchorChanged { void move(float x, float y); }

    private static final class Preview extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final HubAurora.StaticField fallback = new HubAurora.StaticField();
        private final AnchorChanged changed;
        private final int inset;
        private HubOptics state = HubOptics.DEFAULT;
        private HubAurora.Api33 shader;
        private HubOptics rendered;
        private float downX, downY;
        private boolean dragged;
        Preview(Context context, AnchorChanged changed) {
            super(context); this.changed = changed; inset = HubUiKit.dp(context, 10);
            setFocusable(changed != null); setContentDescription(changed == null ? "极光色彩预览" : "闪烁位置预览");
        }
        @Override protected void onDraw(Canvas canvas) {
            if (getWidth() < 2 || getHeight() < 2) return;
            int base = HubTheme.background(getContext());
            boolean dark = HubTheme.isDark(getContext());
            android.graphics.Path clip = new android.graphics.Path();
            clip.addRoundRect(0, 0, getWidth(), getHeight(), inset, inset, android.graphics.Path.Direction.CW);
            int saved = canvas.save(); canvas.clipPath(clip);
            if (android.os.Build.VERSION.SDK_INT >= 33 && canvas.isHardwareAccelerated() && !HubMotion.reduced(getContext())) {
                if (shader == null) shader = new HubAurora.Api33();
                if (state != rendered) { shader.configure(base, dark, state); rendered = state; }
                shader.draw(canvas, getWidth(), getHeight(), 0f, .9f);
            } else fallback.draw(canvas, getWidth(), getHeight(), base, dark, state);
            canvas.restoreToCount(saved);
            float line = Math.max(1, getResources().getDisplayMetrics().density);
            paint.setStrokeWidth(line);
            paint.setColor(hasFocus() ? HubTheme.accent(getContext()) : HubTheme.controlBorder(getContext()));
            paint.setStyle(Paint.Style.STROKE);
            canvas.drawRoundRect(line / 2, line / 2, getWidth() - line / 2, getHeight() - line / 2, inset, inset, paint);
            paint.setStyle(Paint.Style.FILL);
            if (changed != null) {
                dot(canvas, state.anchorX(),state.anchorY());
                if (state.location == 5) dot(canvas,.76f,.75f);
            }
        }
        private void dot(Canvas canvas,float x,float y) {
            float left=inset+x*(getWidth()-2*inset), top=inset+y*(getHeight()-2*inset);
            paint.setColor(-1); canvas.drawCircle(left,top,inset*.68f,paint);
            paint.setColor(0xff000000 | state.swatch(2)); canvas.drawCircle(left,top,inset*.47f,paint);
        }
        @Override public boolean onTouchEvent(MotionEvent event) {
            if (changed == null) return false;
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) { downX = event.getX(); downY = event.getY(); dragged = false; }
            int slop = android.view.ViewConfiguration.get(getContext()).getScaledTouchSlop();
            dragged |= Math.abs(event.getX() - downX) > slop || Math.abs(event.getY() - downY) > slop || event.getPointerCount() > 1;
            if (action == MotionEvent.ACTION_UP && !dragged) {
                requestFocus();
                changed.move(HubOptics.unit((event.getX()-inset)/Math.max(1,getWidth()-2*inset)),
                        HubOptics.unit((event.getY()-inset)/Math.max(1,getHeight()-2*inset)));
                performClick();
            }
            return true;
        }
        @Override public boolean performClick() { super.performClick(); return true; }
        @Override public boolean onKeyDown(int keyCode, KeyEvent event) {
            if (changed == null || keyCode < KeyEvent.KEYCODE_DPAD_UP || keyCode > KeyEvent.KEYCODE_DPAD_RIGHT) return super.onKeyDown(keyCode,event);
            changed.move(state.anchorX()+(keyCode == KeyEvent.KEYCODE_DPAD_LEFT ? -.05f : keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ? .05f : 0f),
                    state.anchorY()+(keyCode == KeyEvent.KEYCODE_DPAD_UP ? -.05f : keyCode == KeyEvent.KEYCODE_DPAD_DOWN ? .05f : 0f));
            return true;
        }
    }
}
