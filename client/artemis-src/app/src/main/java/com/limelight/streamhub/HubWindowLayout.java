package com.limelight.streamhub;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Window classes, not device models: also applies to tablet split-screen windows. */
final class HubWindowLayout {
    final int widthDp, heightDp;
    final float fontScale;
    private final Context context;
    static final int NAV_PADDING = 8;
    static final int NAV_ITEM_PADDING = 2;
    static final int NAV_ICON_HEIGHT = 32;
    static final String[] NAV_LABELS = {"全部设备", "文件", "设置"};

    private HubWindowLayout(Context context) {
        this.context = context;
        Configuration configuration = context.getResources().getConfiguration();
        widthDp = configuration.screenWidthDp;
        heightDp = configuration.screenHeightDp;
        fontScale = Math.max(1f, configuration.fontScale);
    }

    static HubWindowLayout of(Context context) {
        return new HubWindowLayout(context);
    }

    static String landscapeDockPosition(Context context) {
        String value = context.getSharedPreferences("streamhub_controls", Context.MODE_PRIVATE)
                .getString("landscape_quick_bar_position", "left");
        return "right".equals(value) || "bottom".equals(value) ? value : "left";
    }

    boolean compact() { return Math.min(widthDp, heightDp) < 600; }
    boolean landscapeRail() {
        return widthDp > heightDp && widthDp >= 600 && !"bottom".equals(landscapeDockPosition(context));
    }
    boolean railOnRight() {
        return landscapeRail() && "right".equals(landscapeDockPosition(context));
    }
    int railWidthDp() {
        if (!landscapeRail()) return 0;
        return railCapsuleWidthDp() + 2 * railMarginDp();
    }
    int railMarginDp() { return compact() ? 6 : 12; }
    int railCapsuleWidthDp() { return compact() ? 72 : 84; }
    int bottomHeightDp() {
        int outer = HubUiKit.dp(context, NAV_PADDING);
        int inner = HubUiKit.dp(context, NAV_ITEM_PADDING);
        int labelWidth = Math.max(1, (HubUiKit.dp(context, dockWidthDp()) - 2 * outer)
                / NAV_LABELS.length - 2 * inner);
        int labelHeight = 0;
        for (String text : NAV_LABELS) {
            TextView label = navigationLabel(text);
            label.measure(View.MeasureSpec.makeMeasureSpec(labelWidth, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            labelHeight = Math.max(labelHeight, label.getMeasuredHeight());
        }
        // Measure the same label style so font scaling and fallback font metrics fit the dock.
        int height = 2 * (outer + inner) + HubUiKit.dp(context, NAV_ICON_HEIGHT) + labelHeight;
        return Math.max(66, (int) Math.ceil(height / (double) context.getResources().getDisplayMetrics().density));
    }

    TextView navigationLabel(String text) {
        TextView label = new TextView(context);
        label.setText(text);
        label.setTextSize(12);
        label.setGravity(android.view.Gravity.CENTER);
        label.setIncludeFontPadding(false);
        label.setTypeface(null, Typeface.BOLD);
        label.setMinimumHeight(HubUiKit.dp(context, 20));
        return label;
    }
    int dockWidthDp() { return Math.max(1, Math.min(336, widthDp - 24)); }
    int pageInsetDp() { return compact() ? 16 : 20; }
    int cardInsetDp() { return compact() ? 16 : 24; }
    int contentWidthDp() { return Math.max(1, Math.min(720, widthDp - railWidthDp())); }

    /** Reflows based on the row's actual measured width, including nested card padding. */
    static final class ActionRow extends LinearLayout {
        private final int minimumCell, gap;
        ActionRow(Context context, int minimumCellDp, int gapDp) {
            super(context);
            float density = getResources().getDisplayMetrics().density;
            minimumCell = Math.round(minimumCellDp * density);
            gap = Math.round(gapDp * density);
            setBaselineAligned(false);
        }
        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            int count = 0;
            for (int i = 0; i < getChildCount(); i++) if (getChildAt(i).getVisibility() != View.GONE) count++;
            int width = MeasureSpec.getSize(widthSpec) - getPaddingLeft() - getPaddingRight();
            float scale = Math.max(1f, getResources().getConfiguration().fontScale);
            boolean stacked = MeasureSpec.getMode(widthSpec) != MeasureSpec.UNSPECIFIED
                    && width < Math.round(count * minimumCell * scale) + Math.max(0, count - 1) * gap;
            int direction = stacked ? VERTICAL : HORIZONTAL;
            if (getOrientation() != direction) setOrientation(direction);
            int visible = 0;
            for (int i = 0; i < getChildCount(); i++) {
                View child = getChildAt(i);
                if (child.getVisibility() == View.GONE) continue;
                LayoutParams size = (LayoutParams)child.getLayoutParams();
                int targetWidth = stacked ? LayoutParams.MATCH_PARENT : 0;
                int left = !stacked && visible > 0 ? gap : 0;
                int top = stacked && visible > 0 ? gap : 0;
                float weight = stacked ? 0 : 1;
                if (size.width != targetWidth || size.height != LayoutParams.WRAP_CONTENT || size.weight != weight
                        || size.leftMargin != left || size.topMargin != top) {
                    size.width = targetWidth; size.height = LayoutParams.WRAP_CONTENT; size.weight = weight;
                    size.leftMargin = left; size.topMargin = top;
                    child.setLayoutParams(size);
                }
                visible++;
            }
            super.onMeasure(widthSpec, heightSpec);
        }
    }
}
