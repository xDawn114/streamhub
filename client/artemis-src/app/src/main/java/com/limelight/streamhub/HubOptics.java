package com.limelight.streamhub;

import android.content.Context;
import android.graphics.Color;
import org.json.JSONArray;
import org.json.JSONException;

final class HubOptics {
    final boolean enabled, reveal, heavy, shimmer;
    final int flow, palette, primary, secondary, highlight, location;
    final float strength, speed, x, y, intensity;
    static final HubOptics DEFAULT = new HubOptics(true, 1, true, true, 0, 0x357aff, 0x23d6cf,
            0xc965fa, true, 0.4f, 0.45f, 0, 0.2f, 0.2f);
    static final String KEY = "auroraOptics";
    static final String[] PALETTES = {"深空霓虹", "极光冰薄荷", "星云暮紫", "琥珀晨光", "自定义"};
    static final String[] LOCATIONS = {"中心柔光", "右上角", "左下角", "右下角", "对角双星", "自定义", "左上柔光"};
    private static final int[][] COLORS = {{0x357aff, 0x23d6cf, 0xc965fa}, {0x59bbe2, 0x63c8a0, 0x95e8d8},
            {0x9287eb, 0xc180bd, 0xacb7ff}, {0xf5ab64, 0xe88793, 0xffd19b}};

    HubOptics(boolean enabled, int flow, boolean reveal, boolean heavy, int palette, int primary, int secondary,
              int highlight, boolean shimmer, float strength, float speed, int location, float x, float y) {
        this(enabled, flow, reveal, heavy, palette, primary, secondary, highlight, shimmer, strength, speed, location, x, y, .78f);
    }

    HubOptics(boolean enabled, int flow, boolean reveal, boolean heavy, int palette, int primary, int secondary,
              int highlight, boolean shimmer, float strength, float speed, int location, float x, float y, float intensity) {
        this.enabled = enabled; this.reveal = reveal; this.heavy = heavy; this.shimmer = shimmer;
        this.flow = Math.max(0, Math.min(2, flow)); this.palette = Math.max(0, Math.min(4, palette));
        this.location = location == 1 ? 0 : Math.max(0, Math.min(7, location));
        this.x = unit(x); this.y = unit(y); this.strength = unit(strength); this.speed = unit(speed);
        this.intensity = unit(intensity);
        this.primary = primary & 0xffffff; this.secondary = secondary & 0xffffff; this.highlight = highlight & 0xffffff;
    }

    static float unit(float value) { return Float.isFinite(value) ? Math.max(0, Math.min(1, value)) : 0.5f; }
    int locationIndex() { return location == 0 ? 0 : location - 1; }
    static int locationAt(int index) { return index == 0 ? 0 : index + 1; }
    float anchorX() { return location == 6 ? x : location == 7 ? .25f : location == 5 ? .24f : location == 3 ? .2f : location == 2 || location == 4 ? .8f : .5f; }
    float anchorY() { return location == 6 ? y : location == 7 ? .25f : location == 5 ? .26f : location == 2 ? .2f : location == 3 || location == 4 ? .8f : .5f; }
    int swatch(int index) { return palette == 4 ? (index == 0 ? primary : index == 1 ? secondary : highlight) : COLORS[palette][index]; }

    HubOptics selectPalette(int next) {
        return new HubOptics(enabled, flow, reveal, heavy, next, next == 4 ? swatch(0) : primary,
                next == 4 ? swatch(1) : secondary, next == 4 ? swatch(2) : highlight,
                shimmer, strength, speed, location, x, y, intensity);
    }

    static int mist(int basis, int rgb, float weight) {
        return Color.rgb(blend(Color.red(basis), Color.red(rgb), weight),
                blend(Color.green(basis), Color.green(rgb), weight), blend(Color.blue(basis), Color.blue(rgb), weight));
    }
    private static int blend(int a, int b, float weight) { return Math.round(a + (b - a) * weight); }

    static int fieldTint(int basis, boolean dark, int rgb) {
        int r = Color.red(rgb), g = Color.green(rgb), b = Color.blue(rgb);
        if (!dark) {
            float basisY = .2126f * Color.red(basis) + .7152f * Color.green(basis) + .0722f * Color.blue(basis);
            float tintY = .2126f * r + .7152f * g + .0722f * b;
            return mist(basis, rgb, Math.min(.48f, (basisY - 204f) / Math.max(1f, basisY - tintY)));
        }
        float low = 0, high = 1;
        for (int i = 0; i < 10; i++) {
            float scale = (low + high) / 2;
            double luminance = .2126 * linear(r * scale) + .7152 * linear(g * scale) + .0722 * linear(b * scale);
            if (luminance <= .086) low = scale;
            else high = scale;
        }
        return Color.rgb((int)(r * low), (int)(g * low), (int)(b * low));
    }

    private static double linear(float component) {
        return component <= 10.31475 ? component / 3294.6 : Math.pow((component / 255 + .055) / 1.055, 2.4);
    }

    static HubOptics read(Context context) {
        var raw = HubTheme.preferences(context).getString(KEY, null);
        if (raw == null) return DEFAULT;
        try {
            JSONArray a = new JSONArray(raw);
            return new HubOptics(a.getBoolean(0), a.getInt(1), a.getBoolean(2), a.getBoolean(3), a.getInt(4),
                    a.getInt(5), a.getInt(6), a.getInt(7), a.getBoolean(8), (float)a.getDouble(9), (float)a.getDouble(10),
                    a.getInt(11), (float)a.getDouble(12), (float)a.getDouble(13), (float)a.optDouble(14, DEFAULT.intensity));
        } catch (JSONException malformed) { return DEFAULT; }
    }

    void save(Context context) {
        JSONArray a = new JSONArray(java.util.Arrays.asList(enabled, flow, reveal, heavy, palette, primary, secondary,
                highlight, shimmer, strength, speed, location, x, y, intensity));
        HubTheme.preferences(context).edit().putString(KEY, a.toString()).apply();
    }

    HubOptics withAnchor(float x, float y) {
        return new HubOptics(enabled, flow, reveal, heavy, palette, primary, secondary, highlight, shimmer, strength, speed, 6, x, y, intensity);
    }
}
