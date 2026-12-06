package com.limelight.streamhub;

import android.app.Activity;
import android.content.SharedPreferences;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import com.limelight.binding.input.touch.HighResolutionWheel;
import com.limelight.nvstream.input.MouseButtonPacket;

/** Event-driven stream overlay. No sampling, repeating timer, or input while hidden. */
final class HubFloatingMouse {
    private final RtInputToolbar toolbar;
    private final RtInputToolbar.Callbacks callbacks;
    private final SharedPreferences preferences;
    private final FrameLayout parent;
    private final HubToolbarPosition position;
    private final HighResolutionWheel scroll = new HighResolutionWheel();
    private final LinearLayout panel, controls;
    private final Button handle;
    private boolean enabled, expanded;
    private int wheelPointer = -1;
    private float lastY;

    HubFloatingMouse(Activity activity, FrameLayout parent, RtInputToolbar toolbar,
            RtInputToolbar.Callbacks callbacks, SharedPreferences preferences) {
        this.toolbar = toolbar;
        this.callbacks = callbacks;
        this.preferences = preferences;
        this.parent = parent;
        enabled = preferences.getBoolean("floating_mouse_enabled", false);
        expanded = preferences.getBoolean("floating_mouse_expanded", false);
        position = new HubToolbarPosition(activity, preferences, toolbar::refreshLayout, "floating_mouse");
        panel = toolbar.column();
        panel.setClickable(true);
        panel.setElevation(toolbar.dp(21));
        panel.setBackground(new HubGlass(activity, 18, true));
        HubStreamUi.keepColors(panel);
        handle = toolbar.action("鼠标", this::toggleExpanded, false);
        handle.setContentDescription("展开或收起悬浮鼠标；拖动可移动");
        handle.setPadding(0, 0, 0, 0);
        handle.setOnTouchListener((view, event) -> position.handleDrag(panel, false, event,
                () -> {}, view::performClick));
        panel.addView(handle, new LinearLayout.LayoutParams(-1, toolbar.dp(48)));
        controls = new LinearLayout(activity);
        LinearLayout buttons = toolbar.column();
        addButton(buttons, "左键", MouseButtonPacket.BUTTON_LEFT);
        addButton(buttons, "中键", MouseButtonPacket.BUTTON_MIDDLE);
        addButton(buttons, "右键", MouseButtonPacket.BUTTON_RIGHT);
        controls.addView(buttons, new LinearLayout.LayoutParams(0, -1, 1));
        Button wheel = toolbar.action("↕", () -> callbacks.sendMouseHighResScroll((short) 120), false);
        wheel.setContentDescription("滚轮；上下滑动滚动远程页面");
        wheel.setOnTouchListener(this::wheelTouch);
        controls.addView(wheel, new LinearLayout.LayoutParams(toolbar.dp(48), -1));
        panel.addView(controls, new LinearLayout.LayoutParams(-1, toolbar.dp(144)));
        panel.setVisibility(View.GONE);
    }

    private void addButton(LinearLayout row, String label, byte button) {
        Button action = toolbar.action(label, () -> {
            if (panel.isShown() && !callbacks.viewOnly()) callbacks.sendMouseButton(button);
        }, false);
        row.addView(action, new LinearLayout.LayoutParams(-1, 0, 1));
    }

    private boolean wheelTouch(View view, MotionEvent event) {
        if (callbacks.viewOnly()) { wheelPointer = -1; scroll.reset(); return true; }
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            wheelPointer = event.getPointerId(0);
            lastY = event.getY(0);
            scroll.reset();
            view.setPressed(true);
        } else if (action == MotionEvent.ACTION_MOVE) {
            int index = event.findPointerIndex(wheelPointer);
            if (index >= 0) {
                float y = event.getY(index);
                short units = scroll.advance((lastY - y) * 6f / view.getResources().getDisplayMetrics().density);
                if (units != 0) callbacks.sendMouseHighResScroll(units);
                lastY = y;
            }
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL ||
                action == MotionEvent.ACTION_POINTER_UP && event.getPointerId(event.getActionIndex()) == wheelPointer) {
            wheelPointer = -1;
            scroll.reset();
            view.setPressed(false);
        }
        return true;
    }

    boolean enabled() { return enabled; }

    void setEnabled(boolean value) {
        enabled = value;
        preferences.edit().putBoolean("floating_mouse_enabled", value).apply();
        toolbar.refreshLayout();
    }

    private void toggleExpanded() {
        expanded = !expanded;
        preferences.edit().putBoolean("floating_mouse_expanded", expanded).apply();
        toolbar.refreshLayout();
    }

    void layout(HubOverlayPlacement.Box safe, boolean allowed) {
        if (!allowed || !enabled || callbacks.viewOnly()) { hide(); return; }
        if (panel.getParent() == null) parent.addView(panel, new FrameLayout.LayoutParams(0, 0));
        boolean open = expanded && safe.height >= toolbar.dp(192) && safe.width >= toolbar.dp(144);
        controls.setVisibility(open ? View.VISIBLE : View.GONE);
        int width = toolbar.dp(open ? 144 : 56);
        int height = toolbar.dp(open ? 192 : 48);
        HubOverlayPlacement.Box box = HubOverlayPlacement.anchor(
                Math.round(position.anchorX(safe.x + toolbar.dp(8))),
                Math.round(position.anchorY(safe.y + safe.height - height - toolbar.dp(8))), width, height, safe);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) panel.getLayoutParams();
        if (lp.width != box.width || lp.height != box.height || lp.leftMargin != box.x || lp.topMargin != box.y) {
            lp.gravity = Gravity.TOP | Gravity.LEFT;
            lp.width = box.width;
            lp.height = box.height;
            lp.leftMargin = box.x;
            lp.topMargin = box.y;
            panel.setLayoutParams(lp);
        }
        panel.setVisibility(View.VISIBLE);
    }

    void hide() {
        wheelPointer = -1;
        scroll.reset();
        panel.setVisibility(View.GONE);
    }

    void dispose() { parent.removeView(panel); }
}
