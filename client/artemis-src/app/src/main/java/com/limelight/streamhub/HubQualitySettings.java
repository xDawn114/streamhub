package com.limelight.streamhub;

import android.app.Activity;
import android.widget.RadioGroup;
import android.widget.Toast;

/** Changing the next-session preset never leaves the active video activity. */
public final class HubQualitySettings {
    private static final String[] IDS = {"smooth", "balanced", "quality", "advanced"};
    static final String[] WIRELESS_FPS = {"60 FPS · 默认", "90 FPS"};
    static final String[] TABLET_QUALITY = {"稳定优先", "清晰优先（需要更好网络）"};
    private HubQualitySettings() { }
    private static String[] labels(Activity activity) {
        return new String[]{"流畅 · 长边 1280 / 请求 30 FPS / 8 Mbps", "均衡 · 长边 1920 / 请求 60 FPS / 18 Mbps",
                "清晰 · 长边 2560 / 请求 90 FPS / 32 Mbps", "自定义 · " + HubAdvancedPreferences.summary(activity)};
    }
    private static int index(HubStore store) {
        int selected = java.util.Arrays.asList(IDS).indexOf(store.get("qualityPreset", "advanced"));
        return selected < 0 ? 3 : selected;
    }
    private static void save(Activity activity, HubStore store, int selected) {
        store.put("qualityPreset", IDS[selected]);
        Toast.makeText(activity, "已保存，下次连接生效", Toast.LENGTH_SHORT).show();
    }
    static void saveWirelessFps(HubStore store, int choice) {
        store.put("tabletWirelessFps", choice == 1 ? "90" : "60");
    }
    public static void showWirelessTablet(Activity activity, HubStreamPage page) {
        HubStore store = new HubStore(activity);
        page.message("无线副屏帧率上限");
        RadioGroup rates = HubStreamPage.choiceList(page.getContext(), WIRELESS_FPS,
                HubTransportPolicy.wirelessTabletFps(store) == 90 ? 1 : 0, index -> saveWirelessFps(store, index));
        HubPresetMotion.attach(rates);
        page.add(rates);
        page.message("副屏画质");
        RadioGroup quality = HubStreamPage.choiceList(page.getContext(), TABLET_QUALITY,
                "clear".equals(store.get("tabletQuality", "stable")) ? 1 : 0,
                index -> store.put("tabletQuality", index == 1 ? "clear" : "stable"));
        HubPresetMotion.attach(quality);
        page.add(quality);
        page.message("下次连接生效，实际帧率见诊断。");
    }
    public static void show(Activity activity, HubStreamPage page) {
        HubStore store = new HubStore(activity);
        page.message("画质预设将在下次连接时生效。结束串流后可在设置中调整自定义编码参数。");
        RadioGroup presets = HubStreamPage.choiceList(
                page.getContext(), labels(activity), index(store), which -> save(activity, store, which));
        HubPresetMotion.attach(presets);
        page.add(presets);
    }
    public static void show(Activity activity, boolean streaming, Runnable advanced) {
        HubStore store = new HubStore(activity);
        // AlertDialog gives a message priority over its single-choice list.
        // Keep the choices visible; the host negotiates supported modes.
        var builder = streaming ? HubStreamUi.dialog(activity) : HubStreamUi.hubDialog(activity);
        builder.setTitle("远程桌面画质 · 下次连接生效")
                .setSingleChoiceItems(labels(activity), index(store),
                        (dialog, which) -> { save(activity, store, which); dialog.dismiss(); })
                .setNeutralButton("高级", (dialog, which) -> {
                    if (streaming) Toast.makeText(activity, "请结束串流后，在设置页打开高级设置", Toast.LENGTH_LONG).show();
                    else if (advanced != null) { store.put("qualityPreset", "advanced"); advanced.run(); }
                }).setNegativeButton("取消", null);
        HubPresetMotion.show(builder, streaming);
    }
}
