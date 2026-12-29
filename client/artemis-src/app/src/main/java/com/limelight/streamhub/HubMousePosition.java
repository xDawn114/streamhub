package com.limelight.streamhub;

import android.content.SharedPreferences;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import com.limelight.streamhub.HubOverlayPlacement.Box;

/** One dock for both sizes. Only a completed drag changes the preferred edge and height. */
final class HubMousePosition {
    private final RtInputToolbar toolbar;
    private final SharedPreferences preferences;
    private final int unit;
    private boolean right, dragging;
    private float level, downX, downY;
    private int originX, originY, x, y, pointer = -1;
    private Box area;
    private int base;
    private Box last;
    private boolean lastExpanded;

    HubMousePosition(RtInputToolbar toolbar, SharedPreferences preferences) {
        this.toolbar = toolbar;
        this.preferences = preferences;
        unit = toolbar.dp(48);
        right = preferences.getBoolean("floating_mouse_right", false);
        level = preferences.getFloat("floating_mouse_level", Float.NaN);
    }

    Box locate(Box safe, int bottom, Box entry, Box bar, boolean expanded, boolean preserve) {
        if (safe.height < unit || safe.width < unit) return null;
        if (preserve && last != null && lastExpanded == expanded
                && area != null && area.x == safe.x && area.y == safe.y
                && area.width == safe.width && area.height == safe.height
                && safe.x <= last.x && safe.y <= last.y
                && last.x + last.width <= safe.x + safe.width
                && last.y + last.height <= safe.y + safe.height)
            return last;
        area = safe;
        // The bar's old dock is a preferred baseline, not an obstacle after it moves for a floating IME.
        base = Float.isNaN(level) ? bottom - toolbar.dp(8)
                : safe.y + Math.round(level * (safe.height - unit)) + unit;
        Box[] occupied = {entry, bar};
        Box box = null;
        if (expanded) {
            box = fit(3 * unit, 3 * unit, occupied);
            if (box == null && safe.height >= 2 * unit) {
                int height = Math.min(3 * unit, area.height - unit);
                int step = Math.max(1, toolbar.dp(4));
                for (; height >= 2 * unit && box == null; height -= step)
                    box = fit(4 * unit, height, occupied);
            }
            // Keep all five targets even in a single IME row or a narrow split window.
            if (box == null) box = fit(5 * unit, unit, occupied);
            if (box == null) box = fit(3 * unit, 2 * unit, occupied);
            if (box == null) box = fit(2 * unit, 4 * unit, occupied);
            if (box == null) box = fit(2 * unit, unit, occupied);
        }
        Box result = box != null ? box : fit(unit, unit, occupied);
        if (result != null) {
            last = result;
            lastExpanded = expanded;
        }
        return result;
    }

    void cancelOnResize(Box safe, View handle) {
        if (pointer >= 0 && (area.x != safe.x || area.y != safe.y
                || area.width != safe.width || area.height != safe.height)) cancel(handle);
        if (area != null && (area.x != safe.x || area.y != safe.y
                || area.width != safe.width || area.height != safe.height)) last = null;
    }

    private Box fit(int width, int height, Box[] occupied) {
        if (width > area.width || height > area.height) return null;
        int left = right ? area.x + area.width - width : area.x;
        Box preferred = HubOverlayPlacement.anchor(dragging ? x : left, dragging ? y : base - height,
                width, height, area);
        if (!dragging) {
            Box edge = new Box(left, area.y, width, area.height);
            Box docked = HubOverlayPlacement.avoid(preferred, edge, occupied);
            if (docked != null) return docked;
        }
        return HubOverlayPlacement.avoid(preferred, area, occupied);
    }

    boolean touch(View handle, MotionEvent event) {
        int action = event.getActionMasked();
        FrameLayout.LayoutParams bounds = (FrameLayout.LayoutParams) ((View) handle.getParent()).getLayoutParams();
        if (action == MotionEvent.ACTION_DOWN) {
            pointer = event.getPointerId(0);
            downX = event.getRawX();
            downY = event.getRawY();
            originX = bounds.leftMargin;
            originY = bounds.topMargin;
            handle.setPressed(true);
        } else if (pointer < 0) {
            return true;
        } else if (action == MotionEvent.ACTION_MOVE) {
            float dx = event.getRawX() - downX, dy = event.getRawY() - downY;
            if (!dragging && Math.hypot(dx, dy) < toolbar.dp(8)) return true;
            dragging = true;
            x = originX + Math.round(dx);
            y = originY + Math.round(dy);
            toolbar.refreshLayout();
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL
                || action == MotionEvent.ACTION_POINTER_UP && event.getPointerId(event.getActionIndex()) == pointer) {
            boolean moved = dragging;
            cancel(handle);
            if (action == MotionEvent.ACTION_CANCEL) {
                if (moved) toolbar.refreshLayout();
            } else if (!moved) {
                handle.performClick();
            } else {
                right = x + bounds.width / 2 >= area.x + area.width / 2;
                float travel = Math.max(1, area.height - unit);
                level = Math.max(0f, Math.min(1f, (y + bounds.height - unit - area.y) / travel));
                preferences.edit().putBoolean("floating_mouse_right", right)
                        .putFloat("floating_mouse_level", level).apply();
                toolbar.refreshLayout();
            }
        }
        return true;
    }

    void cancel(View handle) {
        pointer = -1;
        dragging = false;
        handle.setPressed(false);
    }
}
