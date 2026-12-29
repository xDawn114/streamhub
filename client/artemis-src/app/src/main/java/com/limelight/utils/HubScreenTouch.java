package com.limelight.utils;

import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

import com.limelight.binding.input.touch.HighResolutionWheel;
import com.limelight.nvstream.NvConnection;
import com.limelight.nvstream.input.MouseButtonPacket;

import java.util.function.BiConsumer;

/** Decide before sending DOWN: Windows can promote a touch to a mouse drag immediately. */
public final class HubScreenTouch {
    private enum Phase { IDLE, PENDING, WHEEL, DRAG }

    private final View stream;
    private final NvConnection connection;
    private final BiConsumer<View, MotionEvent> forwardDown;
    private final HighResolutionWheel wheel = new HighResolutionWheel();
    private final int slop;
    private final float unitsPerPixel;
    private Phase phase = Phase.IDLE;
    private MotionEvent down;
    private float lastY;

    public HubScreenTouch(View stream, NvConnection connection, BiConsumer<View, MotionEvent> forwardDown) {
        this.stream = stream;
        this.connection = connection;
        this.forwardDown = forwardDown;
        slop = ViewConfiguration.get(stream.getContext()).getScaledTouchSlop();
        unitsPerPixel = 6f / stream.getResources().getDisplayMetrics().density;
    }

    public boolean active() { return phase != Phase.IDLE; }

    public void begin(MotionEvent event) {
        down = MotionEvent.obtainNoHistory(event);
        lastY = down.getY();
        phase = Phase.PENDING;
    }

    public void cancel() {
        if (phase == Phase.DRAG) connection.sendMouseButtonUp(MouseButtonPacket.BUTTON_LEFT);
        if (down != null) down.recycle();
        down = null;
        phase = Phase.IDLE;
        wheel.reset();
    }

    /** A tap or second contact hands the original DOWN and the rest of the sequence back together. */
    public boolean consume(View source, MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_POINTER_DOWN && phase == Phase.PENDING) {
            return handOff(source);
        }
        if (event.getPointerCount() != 1 || event.getPointerId(0) != down.getPointerId(0)) {
            cancel();
            return true;
        }
        if (action != MotionEvent.ACTION_MOVE && action != MotionEvent.ACTION_UP) return true;
        float scale = source == stream ? stream.getScaleY() : 1f;
        // A batched MOVE may have crossed slop before the hold deadline, then returned.
        for (int i = 0; i < event.getHistorySize() && phase == Phase.PENDING; i++) {
            classify(source, event.getHistoricalX(i), event.getHistoricalY(i), event.getHistoricalEventTime(i), scale);
        }
        float x = event.getX(), y = event.getY();
        if (phase == Phase.PENDING) classify(source, x, y, event.getEventTime(), scale);
        if (phase == Phase.WHEEL) {
            short delta = wheel.advance((y - lastY) * scale * unitsPerPixel);
            if (delta != 0) connection.sendMouseHighResScroll(delta);
            lastY = y;
        } else if (phase == Phase.DRAG) {
            position(source, x, y);
        } else if (action == MotionEvent.ACTION_UP) {
            if (!held(event.getEventTime())) return handOff(source);
            position(source, down.getX(), down.getY());
            connection.sendMouseButtonDown(MouseButtonPacket.BUTTON_RIGHT);
            connection.sendMouseButtonUp(MouseButtonPacket.BUTTON_RIGHT);
        }
        if (action == MotionEvent.ACTION_UP) cancel();
        return true;
    }

    private boolean handOff(View source) {
        forwardDown.accept(source, down);
        cancel();
        return false;
    }

    private boolean held(long time) {
        return time - down.getEventTime() >= ViewConfiguration.getLongPressTimeout();
    }

    private void classify(View source, float x, float y, long time, float scale) {
        float dx = x - down.getX(), dy = y - down.getY();
        if (Math.hypot(dx, dy) * scale <= slop) return;
        // Keep the cursor over the list where the swipe began even when a finger crosses a pane.
        position(source, down.getX(), down.getY());
        if (held(time) || Math.abs(dx) > Math.abs(dy)) {
            connection.sendMouseButtonDown(MouseButtonPacket.BUTTON_LEFT);
            phase = Phase.DRAG;
        } else {
            phase = Phase.WHEEL;
        }
    }

    private void position(View source, float x, float y) {
        if (source != stream) {
            x = (x - stream.getX()) / stream.getScaleX();
            y = (y - stream.getY()) / stream.getScaleY();
        }
        int w = stream.getWidth(), h = stream.getHeight();
        connection.sendMousePosition((short) Math.max(0, Math.min(w, Math.round(x))),
                (short) Math.max(0, Math.min(h, Math.round(y))), (short) w, (short) h);
    }
}
