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
        computer.setPadding(dp(20), dp(20), dp(20), dp(20));
        computer.setBackground(new HubGlass(activity, 20));
        computer.setElevation(0);
        HubMotion.tapFeedback(computer);
        HubEdge.attach(computer, 20);
        LinearLayout.LayoutParams computerSize = new LinearLayout.LayoutParams(-1, -2);
        computerSize.topMargin = dp(16);
        home.addView(computer, computerSize);
        LinearLayout identity = new LinearLayout(activity);
        identity.setGravity(Gravity.CENTER_VERTICAL);
        ImageView icon = new ImageView(activity);
        preview = icon;
        icon.setImageResource(R.drawable.ic_hub_computer);
        icon.setImageTintList(android.content.res.ColorStateList.valueOf(accentColor));
        icon.setPadding(dp(12), dp(12), dp(12), dp(12));
        GradientDrawable iconBg = new GradientDrawable();
        iconBg.setColor(selectedColor);
        iconBg.setCornerRadius(dp(8));
        icon.setBackground(iconBg);
        icon.setContentDescription("电脑");
        identity.addView(
                icon,
                new LinearLayout.LayoutParams(
                        dp(HubWindowLayout.of(activity).compact() ? 72 : 112), dp(70)));
        identity.setClickable(true);
        identity.setFocusable(true);
        identity.setContentDescription("打开已绑定电脑详情");
        identity.setOnClickListener(v -> openDetails.run());
        LinearLayout identityText = HubUiKit.column(activity);
        LinearLayout.LayoutParams nameSize = new LinearLayout.LayoutParams(0, -2, 1);
        nameSize.leftMargin = dp(14);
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
        stateSize.leftMargin = dp(7);
        stateRow.addView(state, stateSize);
        identityText.addView(stateRow);
        computer.addView(identity);
    }

    private int dp(int value) {
        return HubUiKit.dp(activity, value);
    }

    private TextView label(String text, int size, int color) {
        return HubUiKit.label(activity, text, size, color, 4);
    }
}
