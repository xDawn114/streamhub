package com.limelight.streamhub;

import android.content.Context;
import android.graphics.Point;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.os.Build;
import android.view.Display;
import android.view.WindowManager;
import org.json.JSONArray;
import org.json.JSONObject;

/** Physical panel capabilities, independent of density and the current power-saving refresh rate. */
public final class HubDisplayCapabilities {
    private HubDisplayCapabilities() { }
    public static int currentOrientation(Context context) {
        Display display = ((WindowManager) context.getSystemService(Context.WINDOW_SERVICE)).getDefaultDisplay();
        Point size = new Point(); display.getRealSize(size);
        boolean sideways = display.getRotation() == android.view.Surface.ROTATION_90 || display.getRotation() == android.view.Surface.ROTATION_270;
        return HubRotationMonitor.toWindowsDegrees(sideways ? size.y > size.x : size.x > size.y, display.getRotation());
    }
    /** Remote desktop follows the active video profile, not the wireless tablet limit. */
    public static JSONObject describe(Context context, int orientation, String route) throws Exception {
        return describe(context, orientation, route, true, 0);
    }

    /** Native panel size must remain selectable after a smaller quality preset was applied. */
    public static JSONObject describeNative(Context context, int orientation) throws Exception {
        return describe(context, orientation, "usb", false, 0);
    }

    /** The remote desktop preset must not make a first tablet session start at native resolution. */
    public static JSONObject describeTablet(Context context, int orientation, String route) throws Exception {
        return describeTablet(context, orientation, route, 0);
    }

    static JSONObject describeTablet(Context context, int orientation, String route, int wirelessCap) throws Exception {
        HubStore store = new HubStore(context);
        JSONObject nativeMode = describe(context, orientation, route, false, wirelessCap);
        int[] size = HubStreamResolution.balanced(nativeMode.getInt("width"), nativeMode.getInt("height"));
        String saved = store.tabletSize();
        if (saved.matches("[0-9]{3,4}x[0-9]{3,4}")) {
            int split = saved.indexOf('x');
            int longSide = Integer.parseInt(saved.substring(0, split));
            int shortSide = Integer.parseInt(saved.substring(split + 1));
            if (longSide >= shortSide && HubStreamResolution.valid(longSide, shortSide, 60)) {
                boolean portrait = orientation == 90 || orientation == 270;
                size[0] = portrait ? shortSide : longSide;
                size[1] = portrait ? longSide : shortSide;
            }
        }
        if (saved.isEmpty()) nativeMode.put("refreshRate", Math.min(60, nativeMode.getInt("refreshRate")));
        return nativeMode.put("width", size[0]).put("height", size[1]);
    }

    private static JSONObject describe(Context context, int orientation, String route, boolean applyPreset, int wirelessCap) throws Exception {
        Display display = ((WindowManager) context.getSystemService(Context.WINDOW_SERVICE)).getDefaultDisplay();
        Point point = new Point(); display.getRealSize(point);
        int longSide = Math.max(point.x, point.y), shortSide = Math.min(point.x, point.y);
        float maximum = display.getRefreshRate();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Display.Mode[] modes = display.getSupportedModes();
            // A foldable can list a larger mode belonging to the other display surface.
            Display.Mode active = applyPreset ? null : display.getMode();
            if (active != null) {
                longSide = Math.max(active.getPhysicalWidth(), active.getPhysicalHeight());
                shortSide = Math.min(active.getPhysicalWidth(), active.getPhysicalHeight());
            }
            int activeLong = longSide, activeShort = shortSide;
            for (Display.Mode mode : modes) {
                int a = Math.max(mode.getPhysicalWidth(), mode.getPhysicalHeight());
                int b = Math.min(mode.getPhysicalWidth(), mode.getPhysicalHeight());
                if (!applyPreset && !HubStreamResolution.nearPanel(a, b, activeLong, activeShort)) continue;
                if ((long)a * b > (long)longSide * shortSide) { longSide = a; shortSide = b; }
            }
            // A faster mode at a lower resolution does not describe native-panel capability.
            float nativeMaximum = 0;
            for (Display.Mode mode : modes) {
                int a = Math.max(mode.getPhysicalWidth(), mode.getPhysicalHeight());
                int b = Math.min(mode.getPhysicalWidth(), mode.getPhysicalHeight());
                if (a == longSide && b == shortSide) nativeMaximum = Math.max(nativeMaximum, mode.getRefreshRate());
            }
            if (nativeMaximum > 0) maximum = nativeMaximum;
        }
        float requested = Math.min(90, maximum);
        // The custom settings page and decoder read the same active profile.
        android.content.SharedPreferences prefs = HubAdvancedPreferences.active(context);
        HubStore store = new HubStore(context);
        // list_fps is the selected entry, including a selected custom numeric value.
        // custom_refresh_rate only remembers the editor's last input.
        if ((applyPreset || "usb".equals(route)) && prefs.contains("list_fps")) {
            try {
                float selected = Float.parseFloat(prefs.getString("list_fps", "90"));
                if (Float.isFinite(selected) && selected > 0) requested = Math.min(requested, selected);
            }
            catch (NumberFormatException ignored) { }
        }
        String preset = store.get("qualityPreset", "advanced");
        if (applyPreset && !"advanced".equals(preset)) {
            int maxEdge = "smooth".equals(preset) ? 1280 : "quality".equals(preset) ? 2560 : 1920;
            float scale = Math.min(1f, maxEdge / (float)longSide);
            longSide = Math.max(2, Math.round(longSide * scale) / 2 * 2);
            shortSide = Math.max(2, Math.round(shortSide * scale) / 2 * 2);
            requested = Math.min(maximum, "smooth".equals(preset) ? 30 : "quality".equals(preset) && "usb".equals(route) ? 90 : 60);
        }
        if (applyPreset) requested = Math.min(requested, "usb".equals(route) ? 90 : 60);
        else if (HubTransportPolicy.wireless(route) && (wirelessCap == 60 || wirelessCap == 90))
            requested = Math.min(requested, wirelessCap);
        else requested = HubTransportPolicy.limitFps(requested, route, store);
        boolean portrait = orientation == 90 || orientation == 270;
        return new JSONObject().put("width", portrait ? shortSide : longSide)
                .put("height", portrait ? longSide : shortSide)
                .put("refreshRate", Math.max(30, Math.round(requested)));
    }
    public static JSONArray codecs() {
        JSONArray result = new JSONArray(); boolean hevc = false, av1 = false;
        try {
            for (MediaCodecInfo codec : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                if (codec.isEncoder()) continue;
                for (String type : codec.getSupportedTypes()) {
                    hevc |= "video/hevc".equalsIgnoreCase(type); av1 |= "video/av01".equalsIgnoreCase(type);
                }
            }
        } catch (RuntimeException ignored) { }
        if (av1) result.put("av1"); if (hevc) result.put("hevc"); return result.put("h264");
    }
}
