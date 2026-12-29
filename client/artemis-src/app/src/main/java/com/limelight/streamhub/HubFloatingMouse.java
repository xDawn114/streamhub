package com.limelight.streamhub;

import android.app.Activity;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.view.MotionEvent;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.FrameLayout;
import com.limelight.binding.input.touch.HighResolutionWheel;
import com.limelight.nvstream.input.MouseButtonPacket;
import com.limelight.streamhub.HubOverlayPlacement.Box;

/** Event-driven stream overlay. No sampling, repeating timer, or input while hidden. */
final class HubFloatingMouse {
    private final RtInputToolbar toolbar;
    private final RtInputToolbar.Callbacks callbacks;
    private final SharedPreferences preferences;
    private final FrameLayout parent;
    private final HubMousePosition position;
    private final HighResolutionWheel scroll = new HighResolutionWheel();
    private final HubMousePanel panel;
    private boolean enabled, expanded, moving;
    private View held;
    private byte heldButton;
    private int buttonPointer = -1, wheelPointer = -1, dragPointer = -1;
    private float lastY, dragX, dragY;

    HubFloatingMouse(Activity activity, FrameLayout parent, RtInputToolbar toolbar,
            RtInputToolbar.Callbacks callbacks, SharedPreferences preferences) {
        this.toolbar = toolbar;
        this.callbacks = callbacks;
        this.preferences = preferences;
        this.parent = parent;
        enabled = preferences.getBoolean("floating_mouse_enabled", false);
        expanded = preferences.getBoolean("floating_mouse_expanded", false);
        position = new HubMousePosition(toolbar, preferences);
        panel = new HubMousePanel(activity, toolbar);
        panel.setVisibility(View.GONE);
        panel.handle.setOnTouchListener((view, event) -> !active(view) || position.touch(view, event));
        panel.handle.setOnClickListener(view -> {
            if (!active(view)) return;
            expanded = !expanded;
            preferences.edit().putBoolean("floating_mouse_expanded", expanded).apply();
            toolbar.refreshLayout();
        });
        bind(panel.left, MouseButtonPacket.BUTTON_LEFT);
        bind(panel.middle, MouseButtonPacket.BUTTON_MIDDLE);
        bind(panel.right, MouseButtonPacket.BUTTON_RIGHT);
        panel.wheel.setOnTouchListener(this::wheelTouch);
        panel.wheel.setOnClickListener(view -> scrollStep(view, 120));
        panel.wheel.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setScrollable(true);
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD);
            }

            @Override public boolean performAccessibilityAction(View host, int action, Bundle args) {
                if (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) return scrollStep(host, -120);
                if (action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) return scrollStep(host, 120);
                return super.performAccessibilityAction(host, action, args);
            }
        });
    }

    private boolean available() {
        return enabled && callbacks.remoteDesktop() && callbacks.trackpadMode() && !callbacks.viewOnly();
    }

    private boolean active(View view) {
        if (!available()) hide();
        return view.isShown() && view.hasWindowFocus();
    }

    private boolean scrollStep(View view, int units) {
        if (!active(view)) return false;
        callbacks.sendMouseHighResScroll((short) units);
        return true;
    }

    private void bind(View key, byte button) {
        key.setOnClickListener(view -> {
            if (active(view) && held == null) callbacks.sendMouseButton(button);
        });
        key.setOnTouchListener((view, event) -> {
            if (!active(view)) return true;
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN && held == null) {
                held = view;
                heldButton = button;
                buttonPointer = event.getPointerId(0);
                view.setPressed(true);
                callbacks.mouseButtonState(button, true);
            } else if (held == view && ended(event, buttonPointer)) {
                releaseButton();
            }
            return true;
        });
    }

    private static boolean ended(MotionEvent event, int pointer) {
        int action = event.getActionMasked();
        return action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL ||
                action == MotionEvent.ACTION_POINTER_UP && event.getPointerId(event.getActionIndex()) == pointer;
    }

    // Consume the rest of the split surface gesture even if its button is released first.
    boolean drag(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            dragPointer = -1;
            if (held == null || !active(held)) return false;
            dragPointer = event.getPointerId(0);
            moving = true;
            dragX = event.getX();
            dragY = event.getY();
        } else if (dragPointer < 0) return false;
        if (action == MotionEvent.ACTION_MOVE && moving && active(held)) {
            int index = event.findPointerIndex(dragPointer);
            if (index >= 0) {
                float x = event.getX(index), y = event.getY(index);
                callbacks.moveHeldMouse(x - dragX, y - dragY);
                dragX = x;
                dragY = y;
            }
        }
        if (ended(event, dragPointer)) {
            dragPointer = -1;
            moving = false;
        }
        if (action == MotionEvent.ACTION_CANCEL) releaseButton();
        return true;
    }

    private boolean wheelTouch(View view, MotionEvent event) {
        if (!active(view)) return true;
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            wheelPointer = event.getPointerId(0);
            lastY = event.getY(0);
            scroll.reset();
            panel.pressWheel();
        } else if (action == MotionEvent.ACTION_MOVE && wheelPointer >= 0) {
            int index = event.findPointerIndex(wheelPointer);
            if (index >= 0) {
                float y = event.getY(index);
                float delta = y - lastY;
                lastY = y;
                panel.scrollByFinger(delta);
                short units = scroll.advance(-delta * 6f / view.getResources().getDisplayMetrics().density);
                if (units != 0) callbacks.sendMouseHighResScroll(units);
            }
        } else if (ended(event, wheelPointer)) releaseWheel(action != MotionEvent.ACTION_CANCEL);
        return true;
    }

    boolean enabled() { return enabled; }

    void setEnabled(boolean value) {
        enabled = value;
        preferences.edit().putBoolean("floating_mouse_enabled", value).apply();
        if (!value) hide();
        toolbar.refreshLayout();
    }

    void layout(Box safe, boolean allowed, Box entry, Box bar, int bottom, boolean floatingIme) {
        if (!allowed || !available()) { hide(); return; }
        position.cancelOnResize(safe, panel.handle);
        Box target = position.locate(safe, bottom, entry, bar, expanded, floatingIme);
        if (target == null) { hide(); return; }
        if (panel.getParent() == null) parent.addView(panel, new FrameLayout.LayoutParams(0, 0));
        FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) panel.getLayoutParams();
        boolean resized = params.width != target.width || params.height != target.height;
        if (resized || params.leftMargin != target.x || params.topMargin != target.y) {
            releaseButton();
            releaseWheel(false);
        }
        if (resized) panel.arrange(target.width, target.height);
        toolbar.place(panel, target);
        panel.setVisibility(View.VISIBLE);
    }

    private void releaseButton() {
        if (held == null) return;
        held.setPressed(false);
        held = null;
        moving = false;
        buttonPointer = -1;
        callbacks.mouseButtonState(heldButton, false);
    }

    private void releaseWheel(boolean animate) {
        wheelPointer = -1;
        scroll.reset();
        panel.resetWheel(animate);
    }

    void release() {
        releaseButton();
        releaseWheel(false);
        position.cancel(panel.handle);
    }

    void hide() {
        release();
        panel.setVisibility(View.GONE);
    }

    void dispose() {
        hide();
        parent.removeView(panel);
    }
}
