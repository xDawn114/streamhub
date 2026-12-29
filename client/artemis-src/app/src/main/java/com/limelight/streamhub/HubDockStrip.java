package com.limelight.streamhub;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.view.View;
import android.widget.LinearLayout;

/** Draw the moving reflections above the cached glass, not in the backdrop capture. */
final class HubDockStrip extends LinearLayout {
    private final boolean rail, right;
    private final Paint light = reflection(0xffffffff);
    private final Paint shade = reflection(0xff192b43);
    private final Path rim = new Path();
    private final int peak;
    private ValueAnimator sweep;
    private float position, strength;

    HubDockStrip(Context context, boolean rail, boolean right) {
        super(context);
        this.rail = rail;
        this.right = right;
        peak = HubTheme.isDark(context) ? 45 : 225;
        setOrientation(rail ? VERTICAL : HORIZONTAL);
        setWillNotDraw(false);
    }

    private static Paint reflection(int color) {
        Paint paint = new Paint();
        paint.setShader(new RadialGradient(0, 0, 1, color, color & 0xffffff, Shader.TileMode.CLAMP));
        return paint;
    }

    private float center(View item) {
        return rail ? (item.getTop() + item.getBottom()) * .5f : (item.getLeft() + item.getRight()) * .5f;
    }

    void arrive(View from, View to) {
        // A resumed hub may still have a switch queued from before the file window.
        stop();
        move(from, to);
    }

    void move(View from, View to) {
        float start = sweep != null && sweep.isRunning() ? position : center(from);
        float end = center(to);
        float initial = strength;
        stop();
        if (start == end || !isShown() || HubMotion.reduced(getContext())
                || HubAurora.powerSaver(getContext()) || HubAurora.videoVisible()) return;
        sweep = ValueAnimator.ofFloat(0f, 1f);
        sweep.setDuration(HubMotion.PANEL_MS);
        sweep.setInterpolator(null);
        sweep.addUpdateListener(step -> {
            float t = (float) step.getAnimatedValue();
            position = start + (end - start) * HubAurora.motionEnvelope(t);
            // The derivative of smoothstep peaks in transit and is zero at rest.
            strength = Math.max(initial * (1f - t), 4f * t * (1f - t));
            invalidate();
        });
        sweep.start();
    }

    @Override protected void onSizeChanged(int w, int h, int oldWidth, int oldHeight) {
        super.onSizeChanged(w, h, oldWidth, oldHeight);
        float radius = Math.min(w, h) * .5f;
        float inset = HubMotion.dp(getContext(), 1);
        rim.rewind();
        rim.addRoundRect(inset, inset, w - inset, h - inset, radius - inset, radius - inset, Path.Direction.CW);
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (strength <= 0f) return;
        int save = canvas.save();
        canvas.clipPath(rim);
        if (rail) {
            canvas.translate(right ? 0 : getWidth(), position);
            canvas.rotate(90);
            if (right) canvas.scale(1, -1);
        } else canvas.translate(position, 0);
        float depth = rail ? getWidth() : getHeight();
        canvas.scale(depth * (.68f + .47f * strength), depth);
        light.setAlpha(Math.round(peak * strength));
        canvas.save();
        canvas.scale(1, .58f);
        canvas.drawRect(-1, 0, 1, 1, light);
        canvas.restore();
        shade.setAlpha(Math.round(27 * strength));
        canvas.translate(0, 1);
        canvas.scale(1, -.26f);
        canvas.drawRect(-1, 0, 1, 1, shade);
        canvas.restoreToCount(save);
    }

    private void stop() {
        if (sweep != null) sweep.cancel();
        strength = 0f;
        invalidate();
    }

    @Override protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (visibility != VISIBLE) stop();
    }

    @Override protected void onDetachedFromWindow() {
        stop();
        super.onDetachedFromWindow();
    }
}
