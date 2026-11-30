package com.limelight.streamhub;

import android.app.AlertDialog;
import android.os.Build;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Switch;

/** Builds next-connection preferences with the settings page's existing widgets. */
final class HubAdvancedSettingsView {
    private final HubActivity activity;
    private final HubStore store;
    private final int textColor, mutedColor, actionColor;

    HubAdvancedSettingsView(
            HubActivity activity, HubStore store, int textColor, int mutedColor, int actionColor) {
        this.activity = activity;
        this.store = store;
        this.textColor = textColor;
        this.mutedColor = mutedColor;
        this.actionColor = actionColor;
    }

    private int dp(int value) {
        return HubUiKit.dp(activity, value);
    }

    void build() {
        android.content.SharedPreferences prefs = HubAdvancedPreferences.active(activity);
        LinearLayout video = activity.card("视频 · 下次连接生效");
        final View[] fps = new View[1];
        fps[0] =
                activity.settingLink(
                        video,
                        "帧率",
                        "",
                        v -> {
                            String current =
                                    HubAdvancedPreferences.active(activity)
                                            .getString("list_fps", "60");
                            String[] values = {"30", "60", "90", "120"};
                            int selected = 4;
                            for (int i = 0; i < values.length; i++)
                                if (values[i].equals(current)) selected = i;
                            HubStreamUi.hubDialog(activity)
                                    .setTitle("帧率")
                                    .setSingleChoiceItems(
                                            new String[] {
                                                "30 FPS", "60 FPS", "90 FPS", "120 FPS", "自定义…"
                                            },
                                            selected,
                                            (d, which) -> {
                                                d.dismiss();
                                                if (which == 4) {
                                                    showCustomFrameRate(fps[0]);
                                                    return;
                                                }
                                                String value = values[which];
                                                if (!HubAdvancedPreferences.save(
                                                        activity,
                                                        java.util.Map.of(
                                                                "list_fps",
                                                                value,
                                                                "custom_refresh_rate",
                                                                value))) return;
                                                store.put("qualityPreset", "advanced");
                                                activity.settingValue(fps[0], value + " FPS");
                                            })
                                    .setNegativeButton("取消", null)
                                    .show();
                        });
        activity.settingValue(fps[0], prefs.getString("list_fps", "60") + " FPS");
        final View[] bitrate = new View[1];
        bitrate[0] =
                activity.settingLink(
                        video,
                        "码率",
                        "",
                        v -> {
                            LinearLayout input = activity.column();
                            input.setPadding(dp(24), dp(8), dp(24), dp(8));
                            EditText value = activity.field(input, "码率（Mbps）", "1–150", false);
                            value.setInputType(
                                    InputType.TYPE_CLASS_NUMBER
                                            | InputType.TYPE_NUMBER_FLAG_DECIMAL);
                            value.setText(
                                    scaledNumber(
                                            prefs.getInt(
                                                    "seekbar_bitrate_kbps",
                                                    prefs.getInt("seekbar_bitrate", 18) * 1000),
                                            1000));
                            AlertDialog dialog =
                                    HubStreamUi.hubDialog(activity)
                                            .setTitle("码率")
                                            .setView(input)
                                            .setNegativeButton("取消", null)
                                            .setPositiveButton("保存", null)
                                            .create();
                            dialog.setOnShowListener(
                                    d ->
                                            dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                                                    .setOnClickListener(
                                                            button -> {
                                                                int selected;
                                                                try {
                                                                    selected =
                                                                            scaledInput(
                                                                                    value.getText()
                                                                                            .toString(),
                                                                                    1,
                                                                                    150,
                                                                                    1000);
                                                                } catch (
                                                                        IllegalArgumentException
                                                                                error) {
                                                                    value.setError(
                                                                            "请输入1–150之间的数值，最多三位小数");
                                                                    return;
                                                                }
                                                                if (!HubAdvancedPreferences.save(
                                                                        activity,
                                                                        java.util.Map.of(
                                                                                "seekbar_bitrate_kbps",
                                                                                selected))) return;
                                                                store.put(
                                                                        "qualityPreset",
                                                                        "advanced");
                                                                activity.settingValue(
                                                                        bitrate[0],
                                                                        scaledNumber(selected, 1000)
                                                                                + " Mbps");
                                                                dialog.dismiss();
                                                            }));
                            dialog.show();
                        });
        activity.settingValue(
                bitrate[0],
                prefs.contains("seekbar_bitrate_kbps") || prefs.contains("seekbar_bitrate")
                        ? scaledNumber(
                                        prefs.getInt(
                                                "seekbar_bitrate_kbps",
                                                prefs.getInt("seekbar_bitrate", 18) * 1000),
                                        1000)
                                + " Mbps"
                        : "自动");
        preferenceChoice(
                video,
                "视频编码",
                "video_format",
                new String[] {"自动", "H.264", "HEVC", "AV1"},
                new String[] {"auto", "neverh265", "forceh265", "forceav1"},
                "auto");
        preferenceChoice(
                video,
                "画面缩放",
                "list_video_scale_mode",
                new String[] {"保持比例", "填满画面", "拉伸"},
                new String[] {"fit", "fill", "stretch"},
                "fit");
        preferenceChoice(
                video,
                "帧调度",
                "frame_pacing",
                new String[] {"低延迟", "均衡", "限制帧率", "流畅优先"},
                new String[] {"latency", "balanced", "cap-fps", "smoothness"},
                "latency");
        preferenceNumber(
                video,
                "移动网络码率",
                "seekbar_metered_bitrate_kbps",
                0,
                0,
                150,
                "Mbps",
                1000,
                "0为自动；仅在系统标记为按流量计费的网络上使用。");
        preferenceToggle(video, "完整色彩范围", "checkbox_full_range", false);
        Switch hdr = preferenceToggle(video, "HDR画面", "checkbox_enable_hdr", false);
        android.view.Display display = activity.getWindowManager().getDefaultDisplay();
        boolean hdrAvailable =
                Build.VERSION.SDK_INT >= 24
                        && display != null
                        && display.getHdrCapabilities() != null
                        && display.getHdrCapabilities().getSupportedHdrTypes().length > 0;
        hdr.setEnabled(hdrAvailable);
        if (!hdrAvailable) hdr.setTooltipText("当前屏幕不支持 HDR。");
        LinearLayout controls = activity.card("输入 · 下次连接生效");
        preferenceToggle(controls, "绝对鼠标坐标", "checkbox_absolute_mouse_mode", false);
        preferenceToggle(controls, "显示本地鼠标指针", "checkbox_mouse_local_cursor", false);
        preferenceToggle(controls, "多指手势", "checkbox_multi_touch_gestures", false);
        preferenceToggle(controls, "将鼠标侧键发送到电脑", "checkbox_mouse_nav_buttons", false);
        preferenceNumber(
                controls,
                "触控板水平灵敏度",
                "seekbar_trackpad_sensitivity_x",
                100,
                -200,
                200,
                "%",
                1,
                "100为原速，负值反转方向，0停用此方向移动。");
        preferenceNumber(
                controls,
                "触控板垂直灵敏度",
                "seekbar_trackpad_sensitivity_y",
                100,
                -200,
                200,
                "%",
                1,
                null);
        preferenceNumber(
                controls,
                "触控板拖动等待",
                "seekbar_trackpad_drag_drop_threshold",
                250,
                0,
                2000,
                "ms",
                1,
                null);
        preferenceToggle(controls, "触控板拖动振动反馈", "checkbox_trackpad_drag_drop_vibration", false);
        preferenceToggle(controls, "交换触控板横纵方向", "checkbox_trackpad_swap_axis", false);
        preferenceToggle(controls, "实体键盘使用标准QWERTY映射", "checkbox_force_qwerty", true);
        LinearLayout gamepadCard = activity.card("手柄 · 下次连接生效");
        LinearLayout gamepad = activity.column();
        gamepad.setVisibility(View.GONE);
        Button expandGamepad = activity.textButton(gamepadCard, "展开手柄设置 ▾", actionColor, v -> {});
        expandGamepad.setOnClickListener(
                v -> {
                    boolean expanded = gamepad.getVisibility() != View.VISIBLE;
                    HubMotion.panelVisible(activity, gamepad, expanded, null);
                    expandGamepad.setText(expanded ? "收起手柄设置 ▴" : "展开手柄设置 ▾");
                });
        gamepadCard.addView(gamepad);
        preferenceToggle(gamepad, "屏幕手柄", "checkbox_show_onscreen_controls", false);
        preferenceToggle(gamepad, "连接手柄时隐藏屏幕手柄", "checkbox_hide_osc_when_has_gamepad", true);
        preferenceToggle(gamepad, "多手柄分别控制", "checkbox_multi_controller", true);
        preferenceToggle(gamepad, "互换 A/B 与 X/Y 按键", "checkbox_flip_face_buttons", false);
        preferenceToggle(gamepad, "手柄触控板控制鼠标", "checkbox_gamepad_touchpad_as_mouse", false);
        preferenceNumber(
                gamepad, "摇杆死区", "seekbar_deadzone", 5, -20, 20, "%", 1, "正值过滤中心抖动，负值用于补偿手柄已有死区。");
        preferenceToggle(gamepad, "USB手柄驱动", "checkbox_usb_driver", true);
        preferenceToggle(gamepad, "手柄运动传感器", "checkbox_gamepad_motion_sensors", true);
        preferenceToggle(gamepad, "屏幕手柄振动", "checkbox_vibrate_osc", true);
        preferenceToggle(gamepad, "使用平板振动反馈", "checkbox_vibrate_fallback", false);
        preferenceNumber(
                gamepad, "平板振动强度", "seekbar_vibrate_fallback_strength", 100, 0, 100, "%", 1, null);
        LinearLayout audio = activity.card("声音 · 下次连接生效");
        preferenceChoice(
                audio,
                "声道",
                "list_audio_config",
                new String[] {"立体声", "5.1声道", "7.1声道"},
                new String[] {"2", "51", "71"},
                "2");
        preferenceToggle(audio, "系统音效处理", "checkbox_enable_audiofx", false);
        LinearLayout window = activity.card("窗口 · 下次连接生效");
        Switch pip = preferenceToggle(window, "离开串流时使用小窗", "checkbox_enable_pip", false);
        boolean pipAvailable =
                Build.VERSION.SDK_INT >= 26
                        && activity.getPackageManager()
                                .hasSystemFeature(
                                        android.content.pm.PackageManager
                                                .FEATURE_PICTURE_IN_PICTURE);
        pip.setEnabled(pipAvailable);
        if (!pipAvailable) pip.setTooltipText("当前系统不支持画中画。");
    }

    private void preferenceNumber(
            LinearLayout parent,
            String title,
            String key,
            int fallback,
            int min,
            int max,
            String unit,
            int multiplier,
            String note) {
        final View[] row = {null};
        java.util.function.IntFunction<String> format =
                value ->
                        value == 0 && multiplier == 1000
                                ? "自动"
                                : scaledNumber(value, multiplier) + " " + unit;
        row[0] =
                activity.settingLink(
                        parent,
                        title,
                        "",
                        v -> {
                            LinearLayout input = activity.column();
                            input.setPadding(dp(24), dp(8), dp(24), dp(8));
                            EditText value =
                                    activity.field(
                                            input,
                                            title + "（" + unit + "）",
                                            min + "–" + max,
                                            false);
                            value.setInputType(
                                    InputType.TYPE_CLASS_NUMBER
                                            | (min < 0 ? InputType.TYPE_NUMBER_FLAG_SIGNED : 0)
                                            | (multiplier > 1
                                                    ? InputType.TYPE_NUMBER_FLAG_DECIMAL
                                                    : 0));
                            value.setText(
                                    scaledNumber(
                                            HubAdvancedPreferences.active(activity)
                                                    .getInt(key, fallback),
                                            multiplier));
                            if (note != null) input.addView(activity.label(note, 13, mutedColor));
                            AlertDialog dialog =
                                    HubStreamUi.hubDialog(activity)
                                            .setTitle(title)
                                            .setView(input)
                                            .setNegativeButton("取消", null)
                                            .setPositiveButton("保存", null)
                                            .create();
                            dialog.setOnShowListener(
                                    d ->
                                            dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                                                    .setOnClickListener(
                                                            button -> {
                                                                int selected;
                                                                try {
                                                                    selected =
                                                                            scaledInput(
                                                                                    value.getText()
                                                                                            .toString(),
                                                                                    min,
                                                                                    max,
                                                                                    multiplier);
                                                                } catch (
                                                                        IllegalArgumentException
                                                                                error) {
                                                                    value.setError(
                                                                            "请输入"
                                                                                    + min
                                                                                    + "–"
                                                                                    + max
                                                                                    + "之间的"
                                                                                    + (multiplier
                                                                                                    > 1
                                                                                            ? "数值，最多三位小数"
                                                                                            : "整数"));
                                                                    return;
                                                                }
                                                                if (!HubAdvancedPreferences.save(
                                                                        activity,
                                                                        java.util.Map.of(
                                                                                key, selected)))
                                                                    return;
                                                                activity.settingValue(
                                                                        row[0],
                                                                        format.apply(selected));
                                                                dialog.dismiss();
                                                            }));
                            dialog.show();
                        });
        activity.settingValue(
                row[0],
                format.apply(HubAdvancedPreferences.active(activity).getInt(key, fallback)));
    }

    private static String scaledNumber(int value, int multiplier) {
        return java.math.BigDecimal.valueOf(value)
                .divide(java.math.BigDecimal.valueOf(multiplier))
                .stripTrailingZeros()
                .toPlainString();
    }

    private static int scaledInput(String text, int min, int max, int multiplier) {
        try {
            java.math.BigDecimal value = new java.math.BigDecimal(text.trim());
            if (value.compareTo(java.math.BigDecimal.valueOf(min)) < 0
                    || value.compareTo(java.math.BigDecimal.valueOf(max)) > 0)
                throw new IllegalArgumentException();
            return value.multiply(java.math.BigDecimal.valueOf(multiplier)).intValueExact();
        } catch (ArithmeticException error) {
            throw new IllegalArgumentException(error);
        }
    }

    private void showCustomFrameRate(View row) {
        android.content.SharedPreferences prefs = HubAdvancedPreferences.active(activity);
        LinearLayout input = activity.column();
        input.setPadding(dp(24), dp(8), dp(24), dp(8));
        EditText value = activity.field(input, "帧率（FPS）", "30–120", false);
        value.setSingleLine(true);
        value.setInputType(InputType.TYPE_CLASS_NUMBER);
        value.setText(prefs.getString("list_fps", "60"));
        AlertDialog dialog =
                HubStreamUi.hubDialog(activity)
                        .setTitle("自定义帧率")
                        .setView(input)
                        .setNegativeButton("取消", null)
                        .setPositiveButton("保存", null)
                        .create();
        dialog.setOnShowListener(
                d ->
                        dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                                .setOnClickListener(
                                        v -> {
                                            String selected = value.getText().toString().trim();
                                            try {
                                                int fps = Integer.parseInt(selected);
                                                if (fps < 30 || fps > 120)
                                                    throw new IllegalArgumentException();
                                            } catch (IllegalArgumentException error) {
                                                value.setError("请输入30–120之间的整数");
                                                return;
                                            }
                                            if (!HubAdvancedPreferences.save(
                                                    activity,
                                                    java.util.Map.of(
                                                            "list_fps",
                                                            selected,
                                                            "custom_refresh_rate",
                                                            selected))) return;
                                            store.put("qualityPreset", "advanced");
                                            activity.settingValue(row, selected + " FPS");
                                            dialog.dismiss();
                                        }));
        dialog.show();
    }

    private void preferenceChoice(
            LinearLayout parent,
            String title,
            String key,
            String[] labels,
            String[] values,
            String fallback) {
        android.content.SharedPreferences prefs = HubAdvancedPreferences.active(activity);
        String saved = prefs.getString(key, fallback);
        int selected = 0;
        for (int i = 0; i < values.length; i++) if (values[i].equals(saved)) selected = i;
        activity.choiceSetting(
                parent,
                title,
                labels,
                selected,
                position -> {
                    java.util.Map<String, Object> changed = new java.util.LinkedHashMap<>();
                    changed.put(key, values[position]);
                    if ("list_fps".equals(key))
                        changed.put("custom_refresh_rate", values[position]);
                    if (!HubAdvancedPreferences.save(activity, changed)) {
                        build();
                        return;
                    }
                    store.put("qualityPreset", "advanced");
                });
    }

    private Switch preferenceToggle(
            LinearLayout parent, String title, String key, boolean fallback) {
        android.content.SharedPreferences prefs = HubAdvancedPreferences.active(activity);
        Switch control = new HubSwitch(activity);
        control.setText(title);
        control.setTextColor(textColor);
        control.setTextSize(15);
        control.setMinimumHeight(dp(56));
        control.setChecked(prefs.getBoolean(key, fallback));
        parent.addView(control, new LinearLayout.LayoutParams(-1, -2));
        final boolean[] restoring = {false};
        control.setOnCheckedChangeListener(
                (button, enabled) -> {
                    if (restoring[0]) return;
                    if (!HubAdvancedPreferences.save(activity, java.util.Map.of(key, enabled))) {
                        restoring[0] = true;
                        button.setChecked(!enabled);
                        restoring[0] = false;
                    }
                });
        return control;
    }
}
