package com.limelight.streamhub;

import java.util.ArrayList;
import java.util.List;

/** Even dimensions with the source aspect ratio; no arbitrary or oversized modes. */
public final class HubStreamResolution {
    private HubStreamResolution() { }
    public static boolean valid(int width, int height, int fps) {
        return width >= 320 && height >= 320 && width <= 7680 && height <= 7680 &&
                width % 2 == 0 && height % 2 == 0 && (long)width * height <= 33177600 && fps >= 24 && fps <= 240;
    }
    static int[] balanced(int width, int height) {
        return scaled(width, height, 1920);
    }
    private static int[] scaled(int width, int height, int edge) {
        double ratio = Math.min(1.0, (double)edge / Math.max(width, height));
        return new int[]{Math.max(320, (int)Math.round(width * ratio / 2) * 2),
                Math.max(320, (int)Math.round(height * ratio / 2) * 2)};
    }
    static boolean matchesPanel(int width, int height, int panelWidth, int panelHeight) {
        // Allow rounding to an even pixel on either axis.
        return width > 0 && height > 0 && panelWidth > 0 && panelHeight > 0
                && Math.abs((long)width * panelHeight - (long)height * panelWidth) <= panelWidth + panelHeight;
    }
    // Some panels differ from the nominal aspect by a few pixels. Never label these as exact.
    static boolean nearPanel(int width, int height, int panelWidth, int panelHeight) {
        long x = (long)width * panelHeight, y = (long)height * panelWidth;
        return x > 0 && y > 0 && Math.abs(x - y) * 100 <= Math.max(x, y);
    }
    public static List<int[]> choices(int width, int height) {
        if (!valid(width, height, 60)) throw new IllegalArgumentException("画面尺寸无效");
        List<int[]> result = new ArrayList<>();
        int longest = Math.max(width, height);
        for (int edge : new int[]{1280, 1920, 2560, longest}) {
            if (edge > longest) continue;
            int[] size = scaled(width, height, edge);
            boolean duplicate = false;
            for (int[] item : result) if (item[0] == size[0] && item[1] == size[1]) duplicate = true;
            if (!duplicate) result.add(size);
        }
        return result;
    }
    /** Driver modes are authoritative for an extended desktop; never invent a VDD size. */
    public static List<int[]> supportedChoices(List<int[]> modes) {
        List<int[]> result = new ArrayList<>();
        for (int[] mode : modes) {
            if (mode == null || mode.length < 3 || !valid(mode[0], mode[1], mode[2])) continue;
            boolean duplicate = false;
            for (int[] item : result) if (item[0] == mode[0] && item[1] == mode[1]) duplicate = true;
            if (!duplicate) result.add(new int[]{mode[0], mode[1]});
        }
        result.sort((left, right) -> Long.compare((long)left[0] * left[1], (long)right[0] * right[1]));
        return result;
    }
}
