package com.limelight.streamhub;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.Switch;
import androidx.dynamicanimation.animation.FloatValueHolder;
import androidx.dynamicanimation.animation.SpringAnimation;

/** Native switch interaction/accessibility, with one bounded drawing for track and thumb. */
final class HubSwitch extends Switch {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final FloatValueHolder position = new FloatValueHolder();
    private SpringAnimation thumbMotion;
    private boolean lastChecked;

    private final boolean streaming;
    HubSwitch(Context context) { this(context,false); }
    HubSwitch(Context context,boolean streaming) {
        super(context);this.streaming=streaming;
        // Reserve space through the native layout, but avoid ROM-specific thumb insets/clipping.
        GradientDrawable track = new GradientDrawable();
        track.setColor(Color.TRANSPARENT); track.setSize(dp(52), dp(28));
        GradientDrawable thumb = new GradientDrawable();
        thumb.setColor(Color.TRANSPARENT); thumb.setSize(dp(24), dp(24));
        setTrackDrawable(track); setThumbDrawable(thumb);
        setThumbTintList(null); setTrackTintList(null);
        setShowText(false); setSplitTrack(false); setSwitchMinWidth(dp(52));
        setSwitchPadding(dp(12)); setGravity(Gravity.CENTER_VERTICAL);
        lastChecked = isChecked(); position.setValue(lastChecked ? 1f : 0f);
    }

    @Override protected void drawableStateChanged() {
        super.drawableStateChanged();
        if (position == null || lastChecked == isChecked()) return;
        lastChecked = isChecked();
        float target = lastChecked ? 1f : 0f;
        if (thumbMotion != null) thumbMotion.cancel();
        if (!isShown() || !isAttachedToWindow() || HubMotion.reduced(getContext())) {
            position.setValue(target);
            return;
        }
        thumbMotion = new SpringAnimation(position);
        thumbMotion.setSpring(HubMotion.force(target, 650f));
        thumbMotion.setMinimumVisibleChange(0.005f);
        thumbMotion.addUpdateListener((animation, value, velocity) -> invalidate());
        thumbMotion.start();
    }

    @Override protected void onDetachedFromWindow() {
        if (thumbMotion != null) thumbMotion.cancel();
        position.setValue(isChecked() ? 1f : 0f);
        super.onDetachedFromWindow();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        boolean rtl = getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        float left = rtl ? getPaddingLeft() : getWidth() - getPaddingRight() - dp(52);
        float top = getPaddingTop() + (getHeight() - getPaddingTop() - getPaddingBottom() - dp(28)) / 2f;
        int on=streaming?0xFF4B7BEC:HubTheme.primary(getContext());
        int off=streaming?0xFF6F7D91:HubTheme.controlBorder(getContext());
        paint.setColor(isEnabled() ? isChecked()?on:off : streaming?HubStreamUi.BORDER:HubTheme.disabled(getContext()));
        canvas.drawRoundRect(left, top, left + dp(52), top + dp(28), dp(14), dp(14), paint);
        if (!isEnabled() || isFocused()) {
            paint.setStyle(Paint.Style.STROKE); paint.setStrokeWidth(dp(2));
            paint.setColor(streaming?Color.WHITE:isFocused()?HubTheme.focus(getContext()):HubTheme.controlBorder(getContext()));
            canvas.drawRoundRect(left+dp(1), top+dp(1), left+dp(51), top+dp(27), dp(13), dp(13), paint);
            paint.setStyle(Paint.Style.FILL);
        }
        paint.setColor(isEnabled() ? Color.WHITE : streaming?Color.LTGRAY:HubTheme.muted(getContext()));
        float progress = HubMotion.reduced(getContext()) ? (isChecked() ? 1f : 0f) : position.getValue();
        progress = Math.max(0f, Math.min(1f, progress));
        float center = left + dp(14) + dp(24) * (rtl ? 1f - progress : progress);
        canvas.drawCircle(center, top + dp(14), dp(10), paint);
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
}
