package com.limelight.streamhub;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.LayerDrawable;
import android.view.View;
import android.graphics.drawable.StateListDrawable;
import android.view.Gravity;
import android.widget.Button;

/** Shared button surfaces and input states. */
final class HubButtons {
    private HubButtons() { }

    static void apply(Button button, boolean primary) {
        Context context = button.getContext();
        base(button);
        button.setTextColor(colors(context, primary ? HubTheme.onAccent(context) : HubTheme.text(context)));
        if (primary) button.setTypeface(null, Typeface.BOLD);
        button.setBackgroundTintList(null);
        button.setBackground(background(context, primary, false));
    }

    static void settingAction(Button button) {
        Context context = button.getContext();
        base(button);
        button.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        button.setTextSize(15);
        button.setTextColor(colors(context, HubTheme.accent(context)));
        button.setBackgroundTintList(null);
        button.setBackground(background(context, false, true));
        button.setPadding(0, dp(context, 8), 0, dp(context, 8));
        button.setMinHeight(dp(context, 56));
    }

    static void danger(Button button) {
        apply(button, false);
        button.setTextColor(colors(button.getContext(), HubTheme.danger(button.getContext())));
    }

    private static void base(Button button) {
        Context context = button.getContext();
        button.setAllCaps(false);
        button.setTextSize(16);
        button.setTypeface(null, Typeface.NORMAL);
        // Keep the rounded outline across states without a shadow clipped by the parent.
        HubUiKit.lift(button, 0);
        button.setDefaultFocusHighlightEnabled(false);
        button.setMinHeight(dp(context, 48));
        button.setPadding(dp(context, 16), dp(context, 8), dp(context, 16), dp(context, 8));
        HubMotion.tapFeedback(button);
        HubEdge.attach(button, HubTheme.CONTROL_RADIUS);
    }

    static void rowFeedback(View row) {
        row.setStateListAnimator(null);
        row.setBackground(background(row.getContext(), false, true));
        row.setElevation(0f);
        row.setTranslationZ(0f);
        HubMotion.tapFeedback(row);
        HubEdge.attach(row, HubTheme.CONTROL_RADIUS);
    }

    static Drawable background(Context context, boolean primary, boolean textOnly) {
        int normal = textOnly ? Color.TRANSPARENT : primary ? HubTheme.primary(context) : HubTheme.selected(context);
        int hover = primary ? HubTheme.primaryHover(context) : HubTheme.hover(context);
        int pressed = primary ? HubTheme.primaryPressed(context) : HubTheme.pressed(context);
        int border = textOnly ? Color.TRANSPARENT : primary ? HubTheme.primary(context)
                : HubMotion.highContrast(context) ? HubTheme.controlBorder(context)
                : androidx.core.graphics.ColorUtils.blendARGB(normal, HubTheme.accent(context), 0.22f);
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_focused, android.R.attr.state_pressed}, face(context, pressed, border, true));
        states.addState(new int[]{android.R.attr.state_focused}, face(context, normal, border, true));
        states.addState(new int[]{android.R.attr.state_pressed}, face(context, pressed, border, false));
        states.addState(new int[]{android.R.attr.state_selected}, face(context,
                primary ? pressed : HubTheme.selected(context), HubTheme.accent(context), false));
        states.addState(new int[]{android.R.attr.state_hovered}, face(context, hover, border, false));
        states.addState(new int[]{}, face(context, normal, border, false));
        StateListDrawable enabled = new StateListDrawable();
        enabled.addState(new int[]{-android.R.attr.state_enabled}, face(context,
                textOnly ? Color.TRANSPARENT : HubTheme.disabled(context),
                textOnly ? Color.TRANSPARENT : HubTheme.border(context), false));
        enabled.addState(new int[]{}, states);
        return enabled;
    }

    private static Drawable face(Context context, int fill, int border, boolean focused) {
        GradientDrawable surface = HubUiKit.outlined(context, fill, border, HubTheme.CONTROL_RADIUS);
        if (!focused) return surface;
        GradientDrawable ring = new GradientDrawable();
        ring.setColor(Color.TRANSPARENT);
        ring.setCornerRadius(dp(context, HubTheme.CONTROL_RADIUS));
        ring.setStroke(dp(context, 1), HubTheme.focus(context));
        LayerDrawable layers = new LayerDrawable(new Drawable[]{surface, ring});
        layers.setLayerInset(1, dp(context, 2), dp(context, 2), dp(context, 2), dp(context, 2));
        return layers;
    }

    static ColorStateList colors(Context context, int enabled) {
        return new ColorStateList(new int[][]{new int[]{-android.R.attr.state_enabled}, new int[]{}},
                new int[]{HubTheme.muted(context), enabled});
    }

    private static int dp(Context context, int value) {
        return HubUiKit.dp(context, value);
    }
}
