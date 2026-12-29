package com.limelight.streamhub;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.PixelCopy;
import android.view.SurfaceView;
import android.widget.FrameLayout;
import android.widget.TextView;

/** A new Windows output can send black frames before the compositor paints the desktop. */
public final class HubTabletStartup {
    private final FrameLayout parent;
    private final SurfaceView video;
    private final HubStartupTrace startup;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Bitmap sample = Bitmap.createBitmap(32, 24, Bitmap.Config.ARGB_8888);
    private final long start = SystemClock.uptimeMillis();
    private final Runnable retry = this::read;
    private final Runnable timeout = () -> finish("timeout");
    private TextView hint;
    private boolean finished;

    public HubTabletStartup(FrameLayout parent, SurfaceView video, HubStartupTrace startup) {
        this.startup = startup;
        this.parent = parent;
        this.video = video;
        // A genuinely black desktop is valid. Never hold up decoding, input or disconnect.
        main.postDelayed(timeout, 3000);
        read();
    }

    private void read() {
        if (!startup.acceptsMedia() || !video.getHolder().getSurface().isValid()) {
            close();
            return;
        }
        try {
            PixelCopy.request(video, sample, this::copied, main);
        } catch (IllegalArgumentException surfaceGone) {
            close();
        }
    }

    private void copied(int result) {
        if (finished) return;
        // A copy already in flight can outlive the video that requested it.
        if (!startup.acceptsMedia()) {
            close();
            return;
        }
        if (result == PixelCopy.ERROR_SOURCE_NO_DATA) {
            main.postDelayed(retry, 120);
            return;
        }
        if (result != PixelCopy.SUCCESS) {
            finish("unavailable");
            return;
        }
        for (int y = 0; y < sample.getHeight(); y++) {
            for (int x = 0; x < sample.getWidth(); x++) {
                int rgb = sample.getPixel(x, y);
                if (Color.red(rgb) > 16 || Color.green(rgb) > 16 || Color.blue(rgb) > 16) {
                    finish("content");
                    return;
                }
            }
        }
        if (hint == null) showHint();
        main.postDelayed(retry, 120);
    }

    private void showHint() {
        hint = new TextView(parent.getContext());
        hint.setText("副屏已连接，可从电脑拖入窗口");
        hint.setTextColor(Color.WHITE);
        hint.setTextSize(15);
        int pad = HubMotion.dp(parent.getContext(), 12);
        hint.setPadding(2 * pad, pad, 2 * pad, pad);
        GradientDrawable background = new GradientDrawable();
        background.setColor(0xEE252830);
        background.setCornerRadius(pad);
        hint.setBackground(background);
        parent.addView(hint, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        trace("blank");
    }

    public void close() {
        finish("closed");
    }

    private void finish(String reason) {
        if (finished) return;
        finished = true;
        main.removeCallbacks(timeout);
        main.removeCallbacks(retry);
        if (hint != null) parent.removeView(hint);
        trace(reason);
    }

    private void trace(String event) {
        if (!startup.acceptsMedia()) return;
        Log.i("HubConnection", "tablet-startup event=" + event +
                " elapsedMs=" + (SystemClock.uptimeMillis() - start));
        // Use the connection clock for diagnostics, not the time since PixelCopy started.
        if (!"closed".equals(event)) startup.event("tablet-" + event);
    }
}
