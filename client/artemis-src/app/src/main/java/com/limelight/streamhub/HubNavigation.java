package com.limelight.streamhub;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.*;
import com.limelight.R;
import java.util.ArrayList;
import java.util.List;

/** Shared by the hub and independent file browser, including landscape navigation. */
final class HubNavigation {
    private static int enter(Activity activity) {
        return HubMotion.reduced(activity) ? R.anim.hub_navigation_hold : R.anim.hub_navigation_enter;
    }

    // Keep the outgoing window opaque while the next one fades over it.
    static void prepareWindow(Activity activity) {
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            activity.overrideActivityTransition(Activity.OVERRIDE_TRANSITION_OPEN,
                    enter(activity), R.anim.hub_navigation_hold);
            activity.overrideActivityTransition(Activity.OVERRIDE_TRANSITION_CLOSE,
                    enter(activity), R.anim.hub_navigation_hold);
        }
    }
    static android.os.Bundle transition(Activity activity) {
        return android.app.ActivityOptions.makeCustomAnimation(activity,
                enter(activity), R.anim.hub_navigation_hold).toBundle();
    }
    static void overrideTransition(Activity activity) {
        activity.overridePendingTransition(enter(activity), R.anim.hub_navigation_hold);
    }
    interface Listener { void select(int page); }
    private final Activity activity;
    private final List<LinearLayout> items = new ArrayList<>();
    final FrameLayout view;
    private final FrameLayout selectionHost;
    private final View selection;

    static int dockInset(HubWindowLayout layout) {
        return layout.railWidthDp() > 0 ? 0 : layout.bottomHeightDp() + 12;
    }

    HubNavigation(Activity activity, View content, int selected, Listener listener) {
        this.activity = activity;
        HubWindowLayout layout = HubWindowLayout.of(activity);
        boolean rail = layout.railWidthDp() > 0;
        view = new FrameLayout(activity);
        selectionHost = new FrameLayout(activity);
        int corner = rail ? 16 : layout.bottomHeightDp() / 2;
        View sample = new HubGlass.Backdrop(content, corner, false);
        selectionHost.addView(sample, new FrameLayout.LayoutParams(-1, -1));
        View veil = new View(activity);
        veil.setBackground(new HubGlass(activity, corner));
        selectionHost.addView(veil, new FrameLayout.LayoutParams(-1, -1));
        selection = new View(activity);
        selection.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        GradientDrawable highlight = new GradientDrawable();
        highlight.setColor(HubTheme.selected(activity)); highlight.setCornerRadius(dp(16));
        selection.setBackground(highlight);
        selectionHost.addView(selection, new FrameLayout.LayoutParams(dp(48), dp(32)));
        selection.setVisibility(View.INVISIBLE);
        LinearLayout navigation = new LinearLayout(activity);
        navigation.setOrientation(rail ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        navigation.setGravity(rail ? Gravity.TOP : Gravity.CENTER);
        navigation.setPadding(dp(8), dp(8), dp(8), dp(8));
        selectionHost.addView(navigation, new FrameLayout.LayoutParams(-1, -1));
        if (rail) {
            if (!layout.compact()) {
                TextView brand = new TextView(activity); brand.setText("我控制"); brand.setTextColor(HubTheme.text(activity));
                brand.setTextSize(18); brand.setGravity(Gravity.CENTER); brand.setTypeface(null, android.graphics.Typeface.BOLD);
                navigation.addView(brand, new LinearLayout.LayoutParams(-1, dp(56)));
            }
            ScrollView railScroll = new ScrollView(activity);
            railScroll.setFillViewport(true); railScroll.setVerticalScrollBarEnabled(false);
            railScroll.addView(selectionHost, new ScrollView.LayoutParams(-1, -2));
            FrameLayout.LayoutParams body = new FrameLayout.LayoutParams(-1, -1);
            body.setMarginStart(dp(layout.railWidthDp()));
            view.addView(content, body);
            FrameLayout.LayoutParams railSize = new FrameLayout.LayoutParams(dp(layout.railWidthDp() - 8), -1, Gravity.START);
            railSize.setMargins(dp(4), dp(10), dp(4), dp(10));
            view.addView(railScroll, railSize);
        } else {
            view.addView(content, new FrameLayout.LayoutParams(-1, -1));
            FrameLayout.LayoutParams dock = new FrameLayout.LayoutParams(dp(layout.dockWidthDp()), dp(layout.bottomHeightDp()),
                    Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
            dock.bottomMargin = dp(10);
            view.addView(selectionHost, dock);
        }
        String[] labels = {"全部设备", "文件", "设置"};
        int[] pages = {0, 3, 2};
        int[] icons = {R.drawable.ic_nav_devices, R.drawable.ic_nav_files, R.drawable.ic_nav_settings};
        for (int i = 0; i < labels.length; i++) {
            final int page = pages[i];
            LinearLayout item = new LinearLayout(activity); item.setOrientation(LinearLayout.VERTICAL); item.setGravity(Gravity.CENTER);
            item.setMinimumHeight(dp(rail ? 64 : layout.bottomHeightDp() - 16)); item.setPadding(dp(2), dp(2), dp(2), dp(2));
            ImageView icon = new ImageView(activity); icon.setImageResource(icons[i]); icon.setScaleType(ImageView.ScaleType.CENTER);
            // Preserve a complete 24dp outline inside the existing selection capsule.
            icon.setPadding(dp(12),dp(4),dp(12),dp(4));
            icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            icon.setDuplicateParentStateEnabled(true);
            item.addView(icon, new LinearLayout.LayoutParams(dp(48), dp(32)));
            TextView label = new TextView(activity); label.setText(labels[i]); label.setTextSize(12); label.setGravity(Gravity.CENTER);
            label.setIncludeFontPadding(false); label.setTypeface(null, android.graphics.Typeface.BOLD);
            label.setMinHeight(dp(20));
            item.addView(label, new LinearLayout.LayoutParams(-1, -2));
            item.setContentDescription(labels[i]); item.setFocusable(true); item.setClickable(true);
            item.setStateListAnimator(null); item.setElevation(0);
            item.setDefaultFocusHighlightEnabled(false);
            item.setOnClickListener(v -> listener.select(page));
            HubMotion.tapFeedback(item);
            HubEdge.attach(item, 16);
            item.setTag(page);
            if (rail && page == 2) { View spacer = new View(activity); navigation.addView(spacer, new LinearLayout.LayoutParams(1, 0, 1)); }
            navigation.addView(item, rail ? new LinearLayout.LayoutParams(-1, -2) : new LinearLayout.LayoutParams(0, -1, 1));
            items.add(item);
        }
        select(selected);
    }
    void select(int page) {
        for (int i = 0; i < items.size(); i++) {
            LinearLayout item = items.get(i); boolean selected = ((Integer)item.getTag()) == (page == 1 ? 0 : page);
            ImageView icon = (ImageView)item.getChildAt(0); TextView label = (TextView)item.getChildAt(1);
            int color = selected ? HubTheme.accent(activity) : HubTheme.muted(activity);
            label.setTextColor(color); icon.setImageTintList(android.content.res.ColorStateList.valueOf(color));
            // Draw feedback in the icon's bounds so it stays aligned with the
            // selection capsule in both bottom navigation and the side rail.
            GradientDrawable pressed = new GradientDrawable();
            pressed.setColor(HubTheme.ripple(activity)); pressed.setCornerRadius(dp(16));
            StateListDrawable states = new StateListDrawable();
            states.addState(new int[]{android.R.attr.state_pressed}, pressed);
            states.addState(new int[]{android.R.attr.state_focused}, pressed);
            states.addState(new int[]{android.R.attr.state_hovered}, pressed);
            states.addState(new int[]{}, new ColorDrawable(Color.TRANSPARENT));
            boolean newlySelected = selected && !item.isSelected();
            icon.setBackground(states); item.setSelected(selected);
            if (selected) moveSelection(item, icon, newlySelected);
        }
    }
    private void moveSelection(LinearLayout item, ImageView icon, boolean animate) {
        if (!icon.isLaidOut()) {
            icon.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
                @Override public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                    icon.removeOnLayoutChangeListener(this);
                    if (item.isSelected()) moveSelection(item, icon, false);
                }
            });
            return;
        }
        android.graphics.Rect bounds = new android.graphics.Rect(0, 0, icon.getWidth(), icon.getHeight());
        selectionHost.offsetDescendantRectToMyCoords(icon, bounds);
        selection.animate().cancel();
        boolean slide = animate && selection.isShown() && !HubMotion.reduced(activity);
        selection.setVisibility(View.VISIBLE);
        if (slide) selection.animate().translationX(bounds.left).translationY(bounds.top)
                .setDuration(HubMotion.STANDARD_MS).setInterpolator(HubMotion.curve()).start();
        else { selection.setTranslationX(bounds.left); selection.setTranslationY(bounds.top); }
    }
    private int dp(int value) { return Math.round(value * activity.getResources().getDisplayMetrics().density); }
}
