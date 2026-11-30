package com.limelight.streamhub;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;
import android.widget.LinearLayout;

final class HubTabStrip extends LinearLayout {
    private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final boolean segmented;
    private View selected;
    private ValueAnimator animator;
    private float left, right;

    HubTabStrip(Context context, int color) {
        this(context, color, false);
    }

    HubTabStrip(Context context, int color, boolean segmented) {
        super(context);
        ink.setColor(color);
        this.segmented = segmented;
    }

    void select(View target) {
        if (selected == target) return;
        if (animator != null) animator.cancel();
        View previous = selected;
        selected = target;
        if (previous == null || target.getWidth() == 0 || !isShown() || HubMotion.reduced(getContext())) {
            animator = null;
            invalidate();
            return;
        }
        float start = left, end = right;
        animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(HubMotion.STANDARD_MS);
        animator.setInterpolator(HubMotion.curve());
        animator.addUpdateListener(step -> {
            float t = (float)step.getAnimatedValue();
            left = start + (target.getLeft() - start) * t;
            right = end + (target.getRight() - end) * t;
            invalidate();
        });
        animator.start();
    }

    @Override protected void dispatchDraw(Canvas canvas) {
        if (!segmented) super.dispatchDraw(canvas);
        if (selected != null) drawSelection(canvas);
        if (segmented) super.dispatchDraw(canvas);
    }

    private void drawSelection(Canvas canvas) {
        if (animator == null || !animator.isRunning()) {
            left = selected.getLeft(); right = selected.getRight();
        }
        if (segmented) {
            float radius = (selected.getBottom() - selected.getTop()) / 2f;
            canvas.drawRoundRect(left, selected.getTop(), right, selected.getBottom(), radius, radius, ink);
            return;
        }
        float height = HubMotion.dp(getContext(), 2);
        float bottom = getHeight() - Math.max(0, getPaddingBottom() - HubMotion.dp(getContext(), 4));
        canvas.drawRoundRect(left + height, bottom - height, right - height, bottom, height / 2, height / 2, ink);
    }

    @Override protected void onDetachedFromWindow() {
        if (animator != null) { animator.cancel(); animator = null; }
        super.onDetachedFromWindow();
    }
}
