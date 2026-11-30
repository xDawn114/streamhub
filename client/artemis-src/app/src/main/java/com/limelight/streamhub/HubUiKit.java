package com.limelight.streamhub;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.widget.LinearLayout;
import android.widget.TextView;

final class HubUiKit {
    private HubUiKit() {}

    static int dp(Context context, int value) {
        return dp(context.getResources().getDisplayMetrics().density, value);
    }

    static int dp(float density, int value) {
        return Math.round(value * density);
    }

    static GradientDrawable rounded(Context context, int fill, int radius) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(fill);
        background.setCornerRadius(dp(context, radius));
        return background;
    }

    static GradientDrawable outlined(Context context, int fill, int stroke, int radius) {
        GradientDrawable background = rounded(context, fill, radius);
        background.setStroke(dp(context, 1), stroke);
        return background;
    }

    static LinearLayout column(Context context) {
        LinearLayout column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
        return column;
    }

    static TextView label(Context context, String text, int sizeSp, int color, int extraLineSpacingDp) {
        TextView label = new TextView(context);
        label.setText(text);
        label.setTextSize(sizeSp);
        label.setTextColor(color);
        label.setLineSpacing(dp(context, extraLineSpacingDp), 1);
        return label;
    }
}
