package com.limelight.streamhub;

import android.content.Context;
import android.graphics.Outline;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.view.ViewOutlineProvider;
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

    static void lift(View view, int heightDp) {
        lift(view, heightDp, HubTheme.CONTROL_RADIUS);
    }

    static void lift(View view, int heightDp, int cornerDp) {
        Context context = view.getContext();
        view.setStateListAnimator(null);
        view.setElevation(HubMotion.highContrast(context) ? 0 : dp(context, Math.max(0, heightDp)));
        view.setTranslationZ(0f);
        view.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View target, Outline outline) {
                Drawable background = target.getBackground();
                if (background instanceof HubGlass || background instanceof GradientDrawable) {
                    background.getOutline(outline);
                    return;
                }
                // State-list and ripple containers expose rectangular outlines on some Android builds.
                float radius = dp(context, cornerDp);
                outline.setRoundRect(0, 0, target.getWidth(), target.getHeight(),
                        Math.min(radius, Math.min(target.getWidth(), target.getHeight()) / 2f));
            }
        });
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            boolean darkSurface = HubTheme.isDark(context);
            for (View current = view; current != null; ) {
                Drawable background = current.getBackground();
                if (background instanceof HubGlass && ((HubGlass) background).isStreaming()) {
                    darkSurface = true;
                    break;
                }
                android.view.ViewParent parent = current.getParent();
                current = parent instanceof View ? (View) parent : null;
            }
            view.setOutlineAmbientShadowColor(darkSurface ? 0x163B4650 : 0x16000000);
            view.setOutlineSpotShadowColor(darkSurface ? 0x264B5965 : 0x26000000);
        }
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
