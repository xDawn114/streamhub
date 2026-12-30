package com.limelight.streamhub;

import android.Manifest;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.provider.Settings;
import android.view.View;
import android.widget.LinearLayout;

import androidx.preference.PreferenceManager;

import com.limelight.R;

import java.util.function.Consumer;
import java.util.function.IntConsumer;

/** Top-level settings sections on the mobile settings page. */
final class HubSettingsGroups {
    private HubSettingsGroups() {}

    static void appearance(HubActivity activity, IntConsumer switchTheme) {
        LinearLayout appearance = activity.card("外观");
        activity.choiceSetting(
                appearance,
                "主题",
                new String[] {
                    activity.getString(R.string.hub_theme_system),
                    activity.getString(R.string.hub_theme_light),
                    activity.getString(R.string.hub_theme_dark)
                },
                HubTheme.mode(activity),
                position -> {
                    if (position != HubTheme.mode(activity)) switchTheme.accept(position);
                });
        android.content.SharedPreferences controls = activity.getSharedPreferences(
                "streamhub_controls", android.content.Context.MODE_PRIVATE);
        activity.choiceSetting(
                appearance,
                "横屏 Dock 位置",
                new String[] {"底部", "左侧", "右侧"},
                "left".equals(controls.getString("landscape_quick_bar_position", "left")) ? 1
                        : "right".equals(controls.getString("landscape_quick_bar_position", "left")) ? 2 : 0,
                choice -> {
                    controls.edit().putString("landscape_quick_bar_position",
                            choice == 1 ? "left" : choice == 2 ? "right" : "bottom").apply();
                    activity.getWindow().getDecorView().post(activity::rebuildLayout);
                });
        HubOpticsPanel.add(activity, appearance);
    }

    static Runnable tablet(HubActivity activity, HubStore store, int textColor,
            IntConsumer orientationChanged, Consumer<String> feedback) {
        LinearLayout receiver = activity.card("副屏");
        HubSwitch receiverSwitch = new HubSwitch(activity);
        receiverSwitch.setText("接收电脑副屏请求");
        receiverSwitch.setTextColor(textColor);
        receiverSwitch.setTextSize(16);
        receiverSwitch.setPadding(0, HubUiKit.dp(activity, 8), 0, HubUiKit.dp(activity, 8));
        receiverSwitch.setChecked(HubReceiverService.isEnabled(activity));
        receiver.addView(receiverSwitch, new LinearLayout.LayoutParams(-1, HubUiKit.dp(activity, 56)));
        receiverSwitch.setOnCheckedChangeListener(
                (view, enabled) -> {
                    if (enabled && !store.bound()) {
                        receiverSwitch.setChecked(false);
                        feedback.accept("请先绑定电脑。");
                        return;
                    }
                    if (enabled
                            && Build.VERSION.SDK_INT >= 33
                            && activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                                    != PackageManager.PERMISSION_GRANTED) {
                        activity.requestPermissions(
                                new String[] {Manifest.permission.POST_NOTIFICATIONS}, 82);
                    }
                    try {
                        HubReceiverService.enable(activity, enabled);
                        feedback.accept(enabled ? "已开启接收；电脑可在副屏页面发起请求。" : "已关闭接收电脑副屏请求。");
                    } catch (RuntimeException e) {
                        receiverSwitch.setChecked(false);
                        feedback.accept("暂时无法启用接收，请重新打开应用后重试。");
                    }
                });
        int orientation;
        try {
            orientation =
                    Math.max(0, Math.min(4, Integer.parseInt(store.get("tabletOrientation", "0"))));
        } catch (NumberFormatException ignored) {
            orientation = 0;
        }
        orientationChanged.accept(orientation);
        activity.choiceSetting(
                receiver,
                "平板发起时的方向",
                new String[] {"自动", "横屏", "竖屏", "反向横屏", "反向竖屏"},
                orientation,
                position -> {
                    orientationChanged.accept(position);
                    store.put("tabletOrientation", Integer.toString(position));
                },
                "仅用于平板点击“用作副屏”。电脑发起时采用电脑端的方向设置。");

        View rateRow = activity.choiceSetting(
                receiver,
                "无线副屏帧率上限",
                HubQualitySettings.WIRELESS_FPS,
                () -> HubTransportPolicy.wirelessTabletFps(store) == 90 ? 1 : 0,
                choice -> HubQualitySettings.saveWirelessFps(store, choice),
                "局域网和异地共用，下次连接生效。首次连接这台电脑最高 60 FPS。实际帧率取决于两端设备和网络，可在诊断中查看「实际渲染」。");
        final View[] tabletQualityRow = new View[1];
        tabletQualityRow[0] =
                activity.settingLink(
                        receiver,
                        "副屏画质",
                        tabletQualityLabel(store),
                        v -> HubPresetMotion.show(
                                HubStreamUi.hubDialog(activity)
                                        .setTitle("副屏画质 · 下次连接生效")
                                        .setSingleChoiceItems(
                                                HubQualitySettings.TABLET_QUALITY,
                                                "clear".equals(store.get("tabletQuality", "stable"))
                                                        ? 1
                                                        : 0,
                                                (dialog, which) -> {
                                                    store.put(
                                                            "tabletQuality",
                                                            which == 1 ? "clear" : "stable");
                                                    activity.settingValue(tabletQualityRow[0], tabletQualityLabel(store));
                                                    dialog.dismiss();
                                                })
                                        .setNegativeButton("取消", null), false));
        activity.settingValue(tabletQualityRow[0], tabletQualityLabel(store));
        activity.settingLink(
                receiver,
                "USB 网络共享设置",
                "",
                v -> {
                    try {
                        activity.startActivity(new Intent("android.settings.TETHER_SETTINGS"));
                    } catch (Exception e) {
                        activity.startActivity(new Intent(Settings.ACTION_WIRELESS_SETTINGS));
                    }
                });
        // The session menu can change these values while the settings view is retained.
        return () -> {
            activity.settingValue(rateRow, HubQualitySettings.WIRELESS_FPS[
                    HubTransportPolicy.wirelessTabletFps(store) == 90 ? 1 : 0]);
            activity.settingValue(tabletQualityRow[0], tabletQualityLabel(store));
        };
    }

    static void audio(HubActivity activity) {
        LinearLayout sound = activity.card("声音输出");

        SharedPreferences audioPrefs =
                PreferenceManager.getDefaultSharedPreferences(activity);
        String savedAudio = audioPrefs.getString("streamhub_audio_output", "computer");
        String[] audioModes = {"仅平板扬声器", "仅电脑扬声器", "电脑和平板同时输出"};
        int audioSelection = "tablet".equals(savedAudio) ? 0 : "both".equals(savedAudio) ? 2 : 1;
        activity.choiceSetting(
                sound,
                "输出设备",
                audioModes,
                audioSelection,
                position -> {
                    String mode = position == 0 ? "tablet" : position == 1 ? "computer" : "both";
                    audioPrefs
                            .edit()
                            .putString("streamhub_audio_output", mode)
                            .putBoolean("checkbox_host_audio", position != 0)
                            .apply();
                },
                "仅平板输出会临时接管电脑音频；其余选项保留电脑当前设备。下次连接生效。");
        quickBar(activity);
    }

    private static void quickBar(HubActivity activity) {
        LinearLayout bar = activity.card("快捷栏");
        activity.settingLink(bar, "编辑常用快捷键", "", v ->
                HubQuickBarEditor.showMenu(activity, false, HubQuickBarModel.COMBOS, () -> {}));
        View edit = activity.settingLink(bar, "编辑快捷栏", "", v ->
                HubQuickBarEditor.showSettings(activity, () -> describeQuickBar(activity, v)));
        describeQuickBar(activity, edit);
        // The settings page can outlive a stream that changes the active group.
        edit.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            private final SharedPreferences.OnSharedPreferenceChangeListener changed = (prefs, key) -> {
                if (HubQuickBarModel.PREF.equals(key)) describeQuickBar(activity, edit);
            };

            @Override public void onViewAttachedToWindow(View row) {
                HubQuickBarModel.prefs(activity).registerOnSharedPreferenceChangeListener(changed);
                describeQuickBar(activity, row);
            }

            @Override public void onViewDetachedFromWindow(View row) {
                HubQuickBarModel.prefs(activity).unregisterOnSharedPreferenceChangeListener(changed);
            }
        });
        activity.settingLink(bar, "导入与导出快捷键", "", v -> activity.startActivity(
                new Intent(activity, HubKeyboardLayoutsActivity.class)
                        .putExtra(HubKeyboardLayoutsActivity.SHORTCUT_FILES, true)));
    }

    private static void describeQuickBar(HubActivity activity, View row) {
        HubQuickBarModel model = HubQuickBarModel.load(activity);
        HubQuickBarModel.Group active = model.activeGroup();
        activity.settingValue(row, active.name + " · " + active.items.size() + " 个按钮 · 共 "
                + model.groups.size() + " 组");
    }

    private static String tabletQualityLabel(HubStore store) {
        return "clear".equals(store.get("tabletQuality", "stable"))
                ? "清晰优先 · 下次连接生效"
                : "稳定优先 · 下次连接生效";
    }
}
