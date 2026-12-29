package com.limelight.streamhub;

import android.app.Activity;
import android.widget.RadioGroup;
import android.widget.Toast;

/** Changing the next-session preset never leaves the active video activity. */
public final class HubQualitySettings {
    private static final String[] IDS = {"smooth", "balanced", "quality", "advanced"};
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
