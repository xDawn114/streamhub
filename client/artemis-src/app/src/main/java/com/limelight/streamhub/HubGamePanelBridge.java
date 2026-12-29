package com.limelight.streamhub;

import android.app.Activity;
import android.content.Context;
import android.view.View;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.Toast;
import com.limelight.preferences.PreferenceConfiguration;
import com.limelight.profiles.ProfilesManager;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;

/** Adapts session state to the controls without owning the connection or engine lifecycle. */
public final class HubGamePanelBridge {
    public static final int GESTURE_MODE = 3;

    private HubGamePanelBridge() {}

    public static boolean compatibleTouch(Context context) {
        return context.getSharedPreferences("streamhub_controls", Context.MODE_PRIVATE)
                .getBoolean("touch_compatibility", false);
    }

    public static int directTouchMode(Context context) {
        return compatibleTouch(context) ? 0 : 1;
    }

    public static int inputMode(Context context) {
        return context.getSharedPreferences("streamhub_controls", Context.MODE_PRIVATE)
                .getInt("input_mode", directTouchMode(context));
    }

    // Engine index 3 is the gaming trackpad, not the Hub gesture preference.
    public static int mouseMode(int inputMode) {
        return inputMode == 1 ? 0 : inputMode == 2 ? 2 : 1;
    }

    public static void diagnostics(Activity activity, HubStreamPage page, String summary) {
        page.add(HubStreamUi.diagnosticsContent(activity, summary, true));
    }

    public static void resolution(
            Activity activity,
            HubStreamPage page,
            HubLiveControls hubLiveControls,
            boolean available,
            boolean tablet,
            int width,
            int height,
            int fps,
            IntSupplier orientation,
            HubLiveControls.ResolutionChange reconnect) {
        if (!available || hubLiveControls == null) {
            page.message("当前会话不支持调整分辨率。");
            return;
        }
        boolean canResize = activity.getIntent().getBooleanExtra("HubSupportsResolution", false);
        if (!canResize && !(tablet && HubTransportPolicy.wireless(activity.getIntent().getStringExtra("HubRouteType")))) {
            page.message("请更新电脑端后使用当前分辨率调整。");
            return;
        }
        int nativeWidth = activity.getIntent().getIntExtra("HubNativeWidth", width);
        int nativeHeight = activity.getIntent().getIntExtra("HubNativeHeight", height);
        if (tablet)
            try {
                org.json.JSONObject nativeMode =
                        HubDisplayCapabilities.describeNative(activity, orientation.getAsInt());
                nativeWidth = nativeMode.getInt("width");
                nativeHeight = nativeMode.getInt("height");
            } catch (Exception ignored) {
            }
        hubLiveControls.showResolution(
                page,
                width,
                height,
                fps,
                nativeWidth,
                nativeHeight,
                tablet
                        ? !canResize || activity.getIntent().getStringExtra("HubSupportedDisplayModes") == null
                                ? "[]"
                                : activity.getIntent().getStringExtra("HubSupportedDisplayModes")
                        : null,
                reconnect);
    }

    public static View touchModes(
            Activity activity,
            boolean trackpad,
            Runnable releaseTouches,
            IntConsumer applyMouseMode,
            Runnable changed) {
        releaseTouches.run();
        String[] choices = {"桌面兼容触控（锁屏自动适配）", "原生多点触控（标题栏自动适配）", "触控板鼠标"};
        int selected = trackpad ? 2 : directTouchMode(activity);
        var controls = activity.getSharedPreferences("streamhub_controls", Context.MODE_PRIVATE);
        class ModeSelection implements IntConsumer {
            final RadioGroup group = HubStreamPage.choiceList(HubStreamUi.context(activity), choices, selected, this);

            @Override public void accept(int index) {
                // clearCheck() also reports the old row as it is unchecked. A quick button
                // already saved its new mode and must not overwrite the direct-touch preference.
                if (!((RadioButton) group.getChildAt(index)).isChecked()
                        || controls.getInt("input_mode", -1) == index) return;
                releaseTouches.run();
                controls.edit()
                        .putBoolean("touch_compatibility", index == 0)
                        .putInt("input_mode", index)
                        .apply();
                applyMouseMode.accept(mouseMode(index));
                changed.run();
            }
        }
        return new ModeSelection().group;
    }

    public static void audio(
            Activity activity,
            HubStreamPage page,
            String mode,
            PreferenceConfiguration prefConfig,
            BooleanSupplier managed) {
        if (RtStreamSession.TABLET.equals(mode)) {
            page.message("副屏模式默认不输出音频，电脑扬声器保持本机播放。");
            return;
        }
        int[] selected = {Math.max(0, Math.min(2, prefConfig.audioOutputMode))};
        page.message("音频输出将在下次连接时生效。");
        page.choices(
                new String[] {"仅平板扬声器（接管电脑输出设备）", "仅电脑扬声器", "电脑和平板同时输出"},
                selected[0],
                which -> selected[0] = which);
        page.action(
                "保存音频输出",
                () -> {
                    int which = selected[0];
                    Runnable apply =
                            () -> {
                                prefConfig.audioOutputMode = which;
                                boolean playOnComputer = which != 0;
                                prefConfig.playHostAudio = playOnComputer;
                                (managed.getAsBoolean()
                                                ? androidx.preference.PreferenceManager
                                                        .getDefaultSharedPreferences(activity)
                                                : ProfilesManager.getInstance()
                                                        .getOverlayingSharedPreferences(activity))
                                        .edit()
                                        .putBoolean("checkbox_host_audio", playOnComputer)
                                        .putString(
                                                "streamhub_audio_output",
                                                which == 0
                                                        ? "tablet"
                                                        : which == 1 ? "computer" : "both")
                                        .apply();
                                Toast.makeText(activity, "音频输出将在下次连接时生效", Toast.LENGTH_SHORT)
                                        .show();
                            };
                    if (which == 0 && managed.getAsBoolean()) {
                        page.confirm(
                                "仅在平板播放声音？",
                                "串流期间会接管电脑的默认音频设备，电脑手动切换可能被引擎切回。需要保留电脑自由切换时，请选电脑输出或同时输出。断开后恢复原设备。",
                                "仅平板输出",
                                false,
                                apply);
                    } else apply.run();
                });
    }
}
