package com.limelight.streamhub;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.LinearLayout;

final class HubTabStrip extends LinearLayout {
    private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final boolean segmented;
    private final int slop;
    private float downX, downY;
    private boolean dragging;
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
        slop = ViewConfiguration.get(context).getScaledTouchSlop();
    }

    void select(View target) {
        if (selected == target && !dragging) return;
        if (!dragging && selected != null && (animator == null || !animator.isRunning())) {
            left = selected.getLeft();
            right = selected.getRight();
        }
        dragging = false;
        if (animator != null) animator.cancel();
        View previous = selected;
        selected = target;
        if (previous == null || target.getWidth() == 0 || !isShown() || HubMotion.reduced(getContext())) {
            animator = null;
            left = target.getLeft();
            right = target.getRight();
            invalidate();
            return;
        }
        float start = left, end = right;
        float distance = center(target) - (start + end) * .5f;
        // Only the trailing edge lags. Bound it by its remaining travel even on reversal.
        float trailing = distance > 0 ? target.getLeft() - start : end - target.getRight();
        float stretch = segmented ? .24f * Math.min(Math.max(0f, trailing),
                Math.min(end - start, target.getWidth())) : 0f;
        animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(segmented ? HubMotion.PANEL_MS : HubMotion.STANDARD_MS);
        animator.setInterpolator(HubMotion.curve());
        animator.addUpdateListener(step -> {
            float t = (float)step.getAnimatedValue();
            float lag = stretch * 4f * t * (1f - t);
            left = start + (target.getLeft() - start) * t - (distance > 0 ? lag : 0f);
            right = end + (target.getRight() - end) * t + (distance < 0 ? lag : 0f);
            invalidate();
        });
        animator.start();
    }

    @Override public boolean onInterceptTouchEvent(MotionEvent event) {
        if (!segmented) return super.onInterceptTouchEvent(event);
        if (selected == null || !isEnabled()) return true;
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = event.getX();
                downY = event.getY();
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
                return true;
            case MotionEvent.ACTION_MOVE:
                float dx = Math.abs(event.getX() - downX);
                if (dx > slop && dx > Math.abs(event.getY() - downY)) {
                    if (animator != null) animator.cancel();
                    dragging = true;
                    follow(event.getX());
                    return true;
                }
                break;
        }
        return false;
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (!segmented) return super.onTouchEvent(event);
        if (!dragging) return true;
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_CANCEL || event.getPointerCount() != 1 || !isEnabled()) {
            select(selected);
        } else if (action == MotionEvent.ACTION_MOVE) {
            follow(event.getX());
        } else if (action == MotionEvent.ACTION_UP) {
            View target = follow(event.getX());
            if (target != selected && target.isEnabled() && event.getY() >= -slop
                    && event.getY() < getHeight() + slop) target.performClick();
            if (dragging) select(selected);
        }
        return true;
    }

    // Interpolate both edges: the last label has a wider hit area.
    private View follow(float x) {
        View before = null, after = null, hit = selected;
        for (int i = 0; i < getChildCount(); i++) {
            View tab = getChildAt(i);
            if (tab.getLeft() <= x && x < tab.getRight()) hit = tab;
            if (center(tab) <= x && (before == null || center(tab) > center(before))) before = tab;
            if (center(tab) > x && (after == null || center(tab) < center(after))) after = tab;
        }
        if (before == null || after == null) {
            hit = before == null ? after : before;
            left = hit.getLeft();
            right = hit.getRight();
        } else {
            float t = (x - center(before)) / (center(after) - center(before));
            left = before.getLeft() + (after.getLeft() - before.getLeft()) * t;
            right = before.getRight() + (after.getRight() - before.getRight()) * t;
        }
        invalidate();
        return hit;
    }

    private static float center(View tab) {
        return (tab.getLeft() + tab.getRight()) * .5f;
    }

    @Override protected void dispatchDraw(Canvas canvas) {
        if (!segmented) super.dispatchDraw(canvas);
        if (selected != null) drawSelection(canvas);
        if (segmented) super.dispatchDraw(canvas);
    }

    private void drawSelection(Canvas canvas) {
        if (!dragging && (animator == null || !animator.isRunning())) {
            left = selected.getLeft(); right = selected.getRight();
        }
        if (segmented) {
            float insetX = HubMotion.dp(getContext(), 4);
            float insetY = HubMotion.dp(getContext(), 2);
            float top = selected.getTop() + insetY;
            float bottom = selected.getBottom() - insetY;
            float radius = (bottom - top) / 2f;
            canvas.drawRoundRect(left + insetX, top, right - insetX, bottom, radius, radius, ink);
            return;
        }
        float height = HubMotion.dp(getContext(), 2);
        float bottom = getHeight() - Math.max(0, getPaddingBottom() - HubMotion.dp(getContext(), 4));
        canvas.drawRoundRect(left + height, bottom - height, right - height, bottom, height / 2, height / 2, ink);
    }

    @Override protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (visibility != VISIBLE) resetMotion();
    }

    private void resetMotion() {
        dragging = false;
        if (animator != null) { animator.cancel(); animator = null; }
    }

    @Override protected void onDetachedFromWindow() {
        resetMotion();
        super.onDetachedFromWindow();
    }
}
