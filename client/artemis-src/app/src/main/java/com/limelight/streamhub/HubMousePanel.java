package com.limelight.streamhub;

import static com.limelight.streamhub.HubStreamUi.*;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import com.limelight.streamhub.HubOverlayPlacement.Box;

/** A continuous mouse shell underneath independent, accessible touch targets. */
final class HubMousePanel extends FrameLayout {
    final ImageButton handle, left, middle, right, wheel;
    private final View[] keys;
    private final RtInputToolbar toolbar;
    private final int unit;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path shell = new Path();
    private final View leftShoulder, rightShoulder;
    private float wheelOffset;
    private boolean softenWheel;
    private ValueAnimator wheelReturn;

    HubMousePanel(Context context, RtInputToolbar toolbar) {
        super(context);
        this.toolbar = toolbar;
        unit = toolbar.dp(48);
        setBackground(new HubGlass(context, 22, true));
        HubUiKit.lift(this, 6);
        setMotionEventSplittingEnabled(true);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        setClickable(true);
        setWillNotDraw(false);
        keepColors(this);
        handle = control("展开悬浮鼠标");
        left = control("左键");
        middle = control("中键");
        right = control("右键");
        wheel = control("滚轮");
        keys = new View[]{left, middle, right};
        leftShoulder = shoulder(left);
        rightShoulder = shoulder(right);

        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (!focused) toolbar.releaseMouse();
    }

    @Override protected void onDetachedFromWindow() {
        toolbar.releaseMouse();
        super.onDetachedFromWindow();
    }

    private ImageButton control(String name) {
        ImageButton button = new ImageButton(getContext(), null, 0) {
            @Override protected void drawableStateChanged() {
                super.drawableStateChanged();
                HubMousePanel.this.invalidate();
            }
        };
        button.setContentDescription(name);
        button.setFocusable(true);
        addView(button, new LayoutParams(0, 0));
        return button;
    }

    // Separate targets keep a second finger on the wheel independent of a held shoulder.
    private View shoulder(ImageButton key) {
        View area = new View(getContext());
        area.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        area.setOnTouchListener((view, event) -> key.dispatchTouchEvent(event));
        addView(area, new LayoutParams(0, 0));
        return area;
    }

    private void place(View view, int x, int y, int w, int h) {
        view.setVisibility(VISIBLE);
        toolbar.place(view, new Box(x, y, w, h));
    }

    void arrange(int width, int height) {
        int columns = width / unit;
        handle.setContentDescription(columns == 1 ? "展开悬浮鼠标" : "收起悬浮鼠标");
        if (columns == 3 && height == 3 * unit) {
            int start = unit / 2;
            place(leftShoulder, 0, 0, start, unit);
            place(middle, start, 0, unit, unit);
            place(rightShoulder, start + unit, 0, unit - start, unit);
            place(left, 0, unit, unit, unit);
            place(right, unit, unit, unit, unit);
            place(wheel, 2 * unit, 0, unit, 2 * unit);
            place(handle, 0, 2 * unit, width, unit);
            shell.rewind();
            shell.addRoundRect(8, 8, 88, 136, 40, 40, Path.Direction.CW);
            return;
        }
        leftShoulder.setVisibility(GONE);
        rightShoulder.setVisibility(GONE);
        if (height == unit) {
            place(handle, 0, 0, unit, unit);
        } else {
            place(handle, 0, height - unit, columns == 3 ? 2 * unit : width, unit);
        }
        if (columns == 1) wheel.setVisibility(GONE);
        else if (columns == 3) place(wheel, 2 * unit, unit, unit, unit);
        else place(wheel, width - unit, 0, unit, Math.max(unit, height - unit));

        for (int i = 0; i < keys.length; i++) {
            if (columns < 3 && height == unit) keys[i].setVisibility(GONE);
            else if (columns == 2) place(keys[i], 0, i * unit, unit, unit);
            else place(keys[i], (i + (columns == 5 ? 1 : 0)) * unit, 0, unit, Math.max(unit, height - unit));
        }
    }

    void pressWheel() {
        if (wheelReturn != null) wheelReturn.cancel();
        softenWheel = !HubMotion.reduced(getContext());
        if (!softenWheel) wheelOffset = 0f;
        wheel.setPressed(true);
    }

    void scrollByFinger(float delta) {
        float limit = Math.max(0, wheel.getHeight() * .5f - unit * .71f);
        if (softenWheel && limit > 0) {
            // Approach the edge without accumulating travel beyond the track.
            float edge = Math.copySign(limit, delta);
            wheelOffset += (edge - wheelOffset) * (float) -Math.expm1(-Math.abs(delta) / limit);
        } else {
            wheelOffset = Math.max(-limit, Math.min(limit, wheelOffset + delta));
        }
        invalidate();
    }

    void resetWheel(boolean animate) {
        if (wheelReturn != null) wheelReturn.cancel();
        wheel.setPressed(false);
        if (wheelOffset == 0f) return;
        if (!animate || !softenWheel || !isShown() || HubMotion.reduced(getContext())) {
            wheelOffset = 0f;
            invalidate();
            return;
        }
        if (wheelReturn == null) {
            wheelReturn = new ValueAnimator();
            wheelReturn.setDuration(HubMotion.PAGE_MS);
            wheelReturn.setInterpolator(HubMotion.curve());
            wheelReturn.addUpdateListener(step -> {
                wheelOffset = (float) step.getAnimatedValue();
                invalidate();
            });
        }
        wheelReturn.setFloatValues(wheelOffset, 0f);
        wheelReturn.start();
    }

    private Paint fill(int color) {
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(color);
        return paint;
    }

    private Paint line(int color, float width) {
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(width);
        paint.setColor(color);
        return paint;
    }

    private static boolean active(View control) {
        return control.isPressed() || control.isFocused();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float scale = unit / 48f;
        canvas.save();
        canvas.scale(scale, scale);
        if (wheel.getVisibility() != VISIBLE) {
            icon(canvas, 24, 24, handle);
        } else {
            float h = getHeight() / scale;
            if (getWidth() == 3 * unit && getHeight() == 3 * unit) {
                drawShell(canvas);
            } else if (left.getVisibility() == VISIBLE) {
                for (View key : keys)
                    icon(canvas, key.getLeft() / scale + 24, key.getTop() / scale + 24, key);
            }
            track(canvas, wheel.getLeft() / scale + 24, wheel.getTop() / scale,
                    wheel.getHeight() / scale, wheelOffset / scale);
            float x = handle.getRight() / scale - 24, y = h - 24;
            int gripColor = active(handle) ? ACCENT : MUTED;
            chevron(canvas, x, y, 1, gripColor);
            if (handle.getWidth() > unit) {
                float grip = (x - 24) / 2;
                canvas.drawLine(grip - 12, y, grip + 12, y, line(gripColor, 3));
            }
        }
        canvas.restore();
    }

    private void drawShell(Canvas canvas) {
        float split = 98;
        int save = canvas.save();
        canvas.clipPath(shell);
        if (active(left)) canvas.drawRect(0, 0, 48, split, fill(PRIMARY));
        if (active(right)) canvas.drawRect(48, 0, 96, split, fill(PRIMARY));
        canvas.drawLine(8, split, 88, split, line(TEXT, 2));
        canvas.drawLine(48, 8, 48, split, paint);
        canvas.restoreToCount(save);
        canvas.drawPath(shell, line(TEXT, 2.25f));
        canvas.drawRoundRect(31, 12, 65, 52, 17, 17, fill(SURFACE));
        canvas.drawRoundRect(35, 16, 61, 48, 13, 13, fill(active(middle) ? PRIMARY : MUTED));
    }

    // In the small layouts each miniature highlights its own physical key.
    private void icon(Canvas c, float x, float y, View key) {
        if (active(key)) c.drawCircle(x, y, 21, fill(PRIMARY));
        c.drawRoundRect(x - 10, y - 15, x + 10, y + 15, 10, 10, line(TEXT, 2));
        c.drawLine(x - 9, y - 1, x + 9, y - 1, line(TEXT, 1.5f));
        c.drawLine(x, y - 14, x, y - 1, paint);
        if (key == left || key == right) {
            float center = x + (key == left ? -5 : 5);
            c.drawRoundRect(center - 3, y - 11, center + 3, y - 3, 3, 3, fill(TEXT));
        } else {
            c.drawRoundRect(x - 3, y - 12, x + 3, y - 3, 3, 3, fill(SURFACE));
            c.drawLine(x, y - 10, x, y - 5, line(TEXT, 3));
        }
    }

    private void track(Canvas c, float x, float top, float height, float offset) {
        float y = top + height / 2 + offset;
        float radius = Math.min(16, height / 2 - 17);
        c.drawRoundRect(x - 16, top + 5, x + 16, top + height - 5, 16, 16, fill(BACKGROUND));
        int color = active(wheel) ? TEXT : MUTED;
        chevron(c, x, top + 12, -1, color);
        chevron(c, x, top + height - 12, 1, color);
        c.drawRoundRect(x - 11, y - radius, x + 11, y + radius, 9, 9, fill(active(wheel) ? PRIMARY : 0xff39393c));
        for (int i = -1; i <= 1; i++) c.drawLine(x - 5, y + i * 4, x + 5, y + i * 4, line(color, 1.8f));
    }

    private void chevron(Canvas c, float x, float y, int sign, int color) {
        c.drawLine(x - 5, y - sign * 2, x, y + sign * 2, line(color, 2));
        c.drawLine(x, y + sign * 2, x + 5, y - sign * 2, paint);
    }
}
