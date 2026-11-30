package com.limelight.streamhub;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.Bitmap;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.PixelCopy;
import android.view.SurfaceView;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import java.lang.ref.WeakReference;
import java.util.WeakHashMap;
import java.util.function.Supplier;

/** A single small, memory-only sample for each opening; no subscription to the video surface. */
final class HubStreamFrost {
    private static final WeakHashMap<Activity, WeakReference<Supplier<SurfaceView>>> sources = new WeakHashMap<>();

    private HubStreamFrost() { }

    static void register(Activity activity, Supplier<SurfaceView> source) {
        sources.put(activity, new WeakReference<>(source));
    }

    static void unregister(Activity activity) { sources.remove(activity); }

    static void sample(Context context, View target, Window dialog, HubGlass glass) {
        if (Build.VERSION.SDK_INT < 31) return;
        Activity activity = activity(context);
        if (activity == null || !eligible(activity, dialog, target)) return;
        var source = sources.get(activity);
        Supplier<SurfaceView> lookup = source == null ? null : source.get();
        SurfaceView video = lookup == null ? null : lookup.get();
        if (video == null || video.getWidth() < 1 || video.getHeight() < 1 ||
                !video.isShown() || !video.getHolder().getSurface().isValid()) return;
        int generation = glass.clearSample();
        float ratio = 96f / Math.max(video.getWidth(), video.getHeight());
        Bitmap raw = Bitmap.createBitmap(Math.max(1, Math.round(ratio * video.getWidth())),
                Math.max(1, Math.round(ratio * video.getHeight())), Bitmap.Config.ARGB_8888);
        try {
            PixelCopy.request(video, raw, result -> {
                try {
                    if (result == PixelCopy.SUCCESS && glass.sampleGeneration() == generation &&
                            eligible(activity, dialog, target) && sources.get(activity) == source && lookup.get() == video) {
                        glass.setSample(soften(raw), target, video);
                        android.util.Log.i("HubStreamFrost", "cached one softened frame " + raw.getWidth() + "x" + raw.getHeight());
                    }
                } finally { raw.recycle(); }
            }, new Handler(Looper.getMainLooper()));
        } catch (IllegalArgumentException invalid) { raw.recycle(); }
    }

    private static Activity activity(Context context) {
        while (context instanceof ContextWrapper) {
            if (context instanceof Activity) return (Activity) context;
            Context next = ((ContextWrapper) context).getBaseContext();
            if (next == context) break;
            context = next;
        }
        return null;
    }

    private static boolean eligible(Activity activity, Window dialog, View target) {
        return !activity.isFinishing() && !activity.isDestroyed() && !activity.isInPictureInPictureMode() &&
                !secure(activity.getWindow()) && (dialog == null || !secure(dialog)) && target.isShown() &&
                target.isAttachedToWindow() && target.getWindowVisibility() == View.VISIBLE &&
                !HubMotion.reduced(activity) && !HubAurora.powerSaver(activity) && HubTheme.optics(activity).enabled;
    }

    private static boolean secure(Window window) {
        return (window.getAttributes().flags & WindowManager.LayoutParams.FLAG_SECURE) != 0;
    }

    private static Bitmap soften(Bitmap bitmap) {
        int w = bitmap.getWidth(), h = bitmap.getHeight();
        int[] pixels = new int[w * h], scratch = new int[pixels.length];
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h);
        for (int pass = 0; pass < 3; pass++) {
            blur(pixels, scratch, h, w, w, 1);
            blur(scratch, pixels, w, h, 1, w);
        }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888);
    }

    private static void blur(int[] from, int[] to, int rows, int length, int stepRow, int stepPixel) {
        final int radius = 4, taps = 2 * radius + 1;
        for (int row = 0; row < rows; row++) {
            int r = 0, g = 0, b = 0, offset = row * stepRow;
            for (int i = -radius; i <= radius; i++) {
                int c = from[offset + Math.min(length - 1, Math.max(0, i)) * stepPixel];
                r += (c >> 16) & 255; g += (c >> 8) & 255; b += c & 255;
            }
            for (int x = 0; x < length; x++) {
                to[offset + x * stepPixel] = 0xff000000 | (r / taps << 16) | (g / taps << 8) | b / taps;
                int a = from[offset + Math.max(0, x - radius) * stepPixel];
                int z = from[offset + Math.min(length - 1, x + radius + 1) * stepPixel];
                r += ((z >> 16) & 255) - ((a >> 16) & 255);
                g += ((z >> 8) & 255) - ((a >> 8) & 255);
                b += (z & 255) - (a & 255);
            }
        }
    }
}
