package com.limelight.streamhub;

import android.app.Activity;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.limelight.R;

/** Holds the device identity views updated by presence and preview results. */
final class HubHomeDeviceView {
    private final Activity activity;
    final LinearLayout computer;
    final ImageView preview;
    final View stateDot;
    final TextView computerName, state;

    HubHomeDeviceView(
            Activity activity,
            LinearLayout home,
            String name,
            int textColor,
            int mutedColor,
            int selectedColor,
            int accentColor,
            Runnable openDetails) {
        this.activity = activity;
        computer = HubUiKit.column(activity);
        computer.setPadding(dp(16), dp(16), dp(16), dp(16));
        computer.setBackground(new HubGlass(activity, HubTheme.CARD_RADIUS));
        HubUiKit.lift(computer, 5);
        HubMotion.tapFeedback(computer);
        HubEdge.attach(computer, HubTheme.CARD_RADIUS);
        LinearLayout.LayoutParams computerSize = new LinearLayout.LayoutParams(-1, -2);
        computerSize.topMargin = dp(16);
        home.addView(computer, computerSize);
        LinearLayout identity = new LinearLayout(activity);
        identity.setGravity(Gravity.CENTER_VERTICAL);
        ImageView icon = new ImageView(activity);
        preview = icon;
        icon.setImageResource(R.drawable.ic_hub_computer);
        icon.setImageTintList(android.content.res.ColorStateList.valueOf(accentColor));
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        icon.setPadding(dp(16), dp(16), dp(16), dp(16));
        GradientDrawable iconBg = HubUiKit.rounded(activity, selectedColor, HubTheme.TAG_RADIUS);
        icon.setBackground(iconBg);
        icon.setClipToOutline(true);
        icon.setContentDescription("电脑");
        identity.addView(
                icon,
                new LinearLayout.LayoutParams(
                        dp(HubWindowLayout.of(activity).compact() ? 72 : 112), dp(72)));
        identity.setClickable(true);
        identity.setFocusable(true);
        identity.setContentDescription("设备与权限");
        identity.setOnClickListener(v -> openDetails.run());
        LinearLayout identityText = HubUiKit.column(activity);
        LinearLayout.LayoutParams nameSize = new LinearLayout.LayoutParams(0, -2, 1);
        nameSize.leftMargin = dp(16);
        identity.addView(identityText, nameSize);
        computerName = label(name, 20, textColor);
        computerName.setTypeface(null, Typeface.BOLD);
        computerName.setMaxLines(1);
        computerName.setEllipsize(android.text.TextUtils.TruncateAt.END);
        identityText.addView(computerName);
        LinearLayout stateRow = new LinearLayout(activity);
        stateRow.setGravity(Gravity.CENTER_VERTICAL);
        stateDot = new View(activity);
        stateDot.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        stateRow.addView(stateDot, new LinearLayout.LayoutParams(dp(8), dp(8)));
        state = label("已绑定 · 待检查", 14, mutedColor);
        LinearLayout.LayoutParams stateSize = new LinearLayout.LayoutParams(-2, -2);
        stateSize.leftMargin = dp(8);
        stateRow.addView(state, stateSize);
        identityText.addView(stateRow);
        TextView arrow = label("›", 24, mutedColor);
        arrow.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        arrow.setPadding(dp(8), 0, 0, 0);
        identity.addView(arrow);
        computer.addView(identity);
    }

    private int dp(int value) {
        return HubUiKit.dp(activity, value);
    }

    private TextView label(String text, int size, int color) {
        return HubUiKit.label(activity, text, size, color, 4);
    }
}
