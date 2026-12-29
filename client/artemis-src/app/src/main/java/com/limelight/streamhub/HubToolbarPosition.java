package com.limelight.streamhub;

import android.app.Activity;
import android.content.SharedPreferences;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;

/** Keeps the preferred coordinates independent of temporary IME and viewport clamps. */
final class HubToolbarPosition {
    private final Activity activity;
    private final SharedPreferences positionPrefs;
    private final Runnable refreshLayout;
    private final String anchorKey;
    private float toolbarX = Float.NaN, toolbarY = Float.NaN;
    private float dragDownX, dragDownY, dragOriginX, dragOriginY;
    private boolean dragging, draggingPanel;
    private float floatingX = Float.NaN, floatingY = Float.NaN;

    HubToolbarPosition(Activity activity, SharedPreferences positionPrefs, Runnable refreshLayout) {
        this(activity, positionPrefs, refreshLayout, "toolbar");
    }

    HubToolbarPosition(Activity activity, SharedPreferences positionPrefs, Runnable refreshLayout, String anchorKey) {
        this.activity = activity;
        this.positionPrefs = positionPrefs;
        this.refreshLayout = refreshLayout;
        this.anchorKey = anchorKey;
        floatingX = positionPrefs.getFloat("panel_x", Float.NaN);
        floatingY = positionPrefs.getFloat("panel_y", Float.NaN);
        if (positionPrefs.contains(anchorKey + "_x") && positionPrefs.contains(anchorKey + "_y")) {
            toolbarX = positionPrefs.getFloat(anchorKey + "_x", 0f);
            toolbarY = positionPrefs.getFloat(anchorKey + "_y", 0f);
        }
    }

    float anchorX(float fallback) {
        return Float.isNaN(toolbarX) ? fallback : toolbarX;
    }

    float anchorY(float fallback) {
        return Float.isNaN(toolbarY) ? fallback : toolbarY;
    }

    float floatingX(float fallback) {
        return Float.isNaN(floatingX) ? fallback : floatingX;
    }

    float floatingY(float fallback) {
        return Float.isNaN(floatingY) ? fallback : floatingY;
    }

    boolean handleDrag(
            View anchorView, boolean panelDrag, MotionEvent event, Runnable wake, Runnable click) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                wake.run();
                dragDownX = event.getRawX();
                dragDownY = event.getRawY();
                // Start a new drag from the visible anchor, which may currently
                // be clamped by the keyboard or a different orientation.
                draggingPanel = panelDrag;
                FrameLayout.LayoutParams anchor =
                        (FrameLayout.LayoutParams) anchorView.getLayoutParams();
                dragOriginX = anchor.leftMargin;
                dragOriginY = anchor.topMargin;
                dragging = false;
                return true;
            case MotionEvent.ACTION_MOVE:
                float dx = event.getRawX() - dragDownX, dy = event.getRawY() - dragDownY;
                if (!dragging && Math.hypot(dx, dy) < HubUiKit.dp(activity, 8)) return true;
                dragging = true;
                if (draggingPanel) {
                    floatingX = dragOriginX + dx;
                    floatingY = dragOriginY + dy;
                } else {
                    toolbarX = dragOriginX + dx;
                    toolbarY = dragOriginY + dy;
                }
                refreshLayout.run();
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (dragging) {
                    // A layout-triggered CANCEL must save the last move without re-entering layout.
                    String key = draggingPanel ? "panel" : anchorKey;
                    positionPrefs.edit()
                            .putFloat(key + "_x", draggingPanel ? floatingX : toolbarX)
                            .putFloat(key + "_y", draggingPanel ? floatingY : toolbarY)
                            .apply();
                } else if (event.getActionMasked() == MotionEvent.ACTION_UP) click.run();
                dragging = false;
                return true;
            default:
                return true;
        }
    }
}
