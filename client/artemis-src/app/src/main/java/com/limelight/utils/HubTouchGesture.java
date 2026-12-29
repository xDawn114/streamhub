package com.limelight.utils;

import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

import com.limelight.binding.input.touch.HighResolutionWheel;
import com.limelight.nvstream.NvConnection;
import com.limelight.nvstream.input.MouseButtonPacket;

/** One decision per contact sequence. Only a completed tap or a vertical wheel moves the PC cursor. */
public final class HubTouchGesture {
    private enum Phase { IDLE, TAP, PAN, PAIR, PINCH, WHEEL }
    private static final int TAP_MS = 230;
    private static final float SCROLL_UNITS_PER_DP = 6f;

    private final View stream;
    private final PanZoomHandler viewport;
    private final NvConnection connection;
    private final HighResolutionWheel wheel = new HighResolutionWheel();
    private final int slop;
    private Phase phase = Phase.IDLE;
    private boolean allowMouse;
    private long downTime;
    private int firstId, secondId;
    private float x1, y1, x2, y2;

    public HubTouchGesture(View stream, PanZoomHandler viewport, NvConnection connection) {
        this.stream = stream;
        this.viewport = viewport;
        this.connection = connection;
        slop = ViewConfiguration.get(stream.getContext()).getScaledTouchSlop();
    }

    public void cancel() {
        if (phase == Phase.PINCH) viewport.finishScale();
        phase = Phase.IDLE;
        wheel.reset();
    }

    public void handle(View source, MotionEvent event, boolean inputAllowed) {
        int action = event.getActionMasked();
        // Lifting either finger ends the entire gesture, including any remaining finger.
        if (action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_POINTER_UP
                || event.getPointerCount() > 2) {
            cancel();
            return;
        }
        if (action != MotionEvent.ACTION_DOWN && phase == Phase.IDLE) return;
        MotionEvent local = viewport.obtainParentEvent(source, event);
        if (local == null) {
            cancel();
            return;
        }
        try {
            if (action == MotionEvent.ACTION_DOWN) {
                phase = Phase.TAP;
                firstId = local.getPointerId(0);
                downTime = local.getEventTime();
                x1 = local.getX();
                y1 = local.getY();
                allowMouse = inputAllowed;
                return;
            }
            // Granting input mid-gesture must not replay a view-only touch.
            allowMouse &= inputAllowed;
            int first = local.findPointerIndex(firstId);
            if (first < 0) {
                cancel();
            } else if (action == MotionEvent.ACTION_POINTER_DOWN && local.getPointerCount() == 2) {
                secondId = local.getPointerId(1 - first);
                phase = Phase.PAIR;
                samplePair(local.getX(first), local.getY(first), local.getX(1 - first), local.getY(1 - first));
            } else if (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_UP) {
                if (phase == Phase.TAP || phase == Phase.PAN) {
                    single(local);
                } else {
                    int second = local.findPointerIndex(secondId);
                    if (second < 0 || action == MotionEvent.ACTION_UP) cancel();
                    else pair(local.getX(first), local.getY(first), local.getX(second), local.getY(second));
                }
            }
        } finally {
            local.recycle();
        }
    }

    private void single(MotionEvent event) {
        if (event.getPointerCount() != 1) {
            cancel();
            return;
        }
        // A buffered excursion and return is still a drag, not a tap.
        for (int i = 0; i < event.getHistorySize() && phase == Phase.TAP; i++) {
            if (moved(event.getHistoricalX(i), event.getHistoricalY(i))) phase = Phase.PAN;
        }
        float x = event.getX(), y = event.getY();
        if (phase == Phase.TAP && moved(x, y)) phase = Phase.PAN;
        if (event.getActionMasked() == MotionEvent.ACTION_UP) {
            if (phase == Phase.TAP && event.getEventTime() - downTime <= TAP_MS && position(x, y)) {
                connection.sendMouseButtonDown(MouseButtonPacket.BUTTON_LEFT);
                connection.sendMouseButtonUp(MouseButtonPacket.BUTTON_LEFT);
            }
            cancel();
        } else if (phase == Phase.PAN) {
            if (viewport.getScaleFactor() > 1f) viewport.panBy(x - x1, y - y1);
            x1 = x;
            y1 = y;
        }
    }

    private boolean moved(float x, float y) {
        return Math.hypot(x - x1, y - y1) > slop;
    }

    private void samplePair(float ax, float ay, float bx, float by) {
        x1 = ax;
        y1 = ay;
        x2 = bx;
        y2 = by;
    }

    private void pair(float ax, float ay, float bx, float by) {
        float cx = (ax + bx) * .5f, cy = (ay + by) * .5f;
        float lastX = (x1 + x2) * .5f, lastY = (y1 + y2) * .5f;
        float span = (float) Math.hypot(x2 - x1, y2 - y1);
        float distance = (float) Math.hypot(bx - ax, by - ay);
        float dy1 = ay - y1, dy2 = by - y2;
        float travel = Math.abs(cy - lastY);
        float tolerance = Math.max(slop, travel * .5f);
        float spread = Math.abs(distance - span);
        boolean parallel = dy1 * dy2 > 0 && Math.abs(dy1) > Math.abs(ax - x1)
                && Math.abs(dy2) > Math.abs(bx - x2)
                && Math.abs(dy1 - dy2) <= tolerance && spread <= tolerance;
        if (phase == Phase.PAIR) {
            if (parallel && travel > slop) {
                phase = Phase.WHEEL;
            } else if (spread > slop) {
                phase = Phase.PINCH;
            } else return;
        }
        if (phase == Phase.PINCH) {
            if (span > 0 && distance > 0) {
                viewport.scaleAt(viewport.getScaleFactor() * distance / span, cx, cy, lastX, lastY);
            }
        } else if (parallel) {
            float density = stream.getResources().getDisplayMetrics().density;
            short units = wheel.advance((cy - lastY) * SCROLL_UNITS_PER_DP / density);
            if (units != 0 && position(cx, cy)) connection.sendMouseHighResScroll(units);
        } else if (travel < slop && spread < slop) {
            // Unbuffered input can report the two fingers in successive samples.
            return;
        }
        samplePair(ax, ay, bx, by);
    }

    private boolean position(float x, float y) {
        if (!allowMouse) return false;
        float videoX = (x - stream.getX()) / stream.getScaleX();
        float videoY = (y - stream.getY()) / stream.getScaleY();
        int width = stream.getWidth(), height = stream.getHeight();
        if (videoX < 0 || videoY < 0 || videoX > width || videoY > height) return false;
        connection.sendMousePosition((short) Math.round(videoX), (short) Math.round(videoY),
                (short) width, (short) height);
        return true;
    }
}
