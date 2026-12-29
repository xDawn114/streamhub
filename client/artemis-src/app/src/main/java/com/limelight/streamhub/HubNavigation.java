package com.limelight.streamhub;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.LayerDrawable;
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
    private final FrameLayout surfaceHost;
    private final HubGlass.Backdrop sample;
    private final HubDockStrip navigation;
    private View current;

    static int dockInset(HubWindowLayout layout) {
        return layout.railWidthDp() > 0 ? 0 : layout.bottomHeightDp() + 12;
    }

    HubNavigation(Activity activity, View content, int selected, Listener listener) {
        this.activity = activity;
        HubWindowLayout layout = HubWindowLayout.of(activity);
        boolean rail = layout.railWidthDp() > 0;
        boolean railRight = layout.railOnRight();
        int dockHeight = rail ? 0 : layout.bottomHeightDp();
        view = new FrameLayout(activity);
        surfaceHost = new FrameLayout(activity);
        int corner = rail ? layout.railCapsuleWidthDp() / 2 : dockHeight / 2;
        sample = new HubGlass.Backdrop(content, corner, rail);
        surfaceHost.setOutlineProvider(sample.getOutlineProvider());
        surfaceHost.setClipToOutline(true);
        HubUiKit.lift(surfaceHost, rail ? 4 : 6, corner);
        surfaceHost.addView(sample, new FrameLayout.LayoutParams(-1, -1));
        navigation = new HubDockStrip(activity, rail, railRight);
        navigation.setGravity(rail ? Gravity.TOP : Gravity.CENTER);
        navigation.setPadding(dp(8), dp(8), dp(8), dp(8));
        surfaceHost.addView(navigation, new FrameLayout.LayoutParams(-1, rail ? -2 : -1));
        if (rail) {
            ScrollView railScroll = new ScrollView(activity);
            railScroll.setVerticalScrollBarEnabled(false);
            railScroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
            railScroll.addView(surfaceHost, new ScrollView.LayoutParams(-1, -2));
            FrameLayout.LayoutParams body = new FrameLayout.LayoutParams(-1, -1);
            if (railRight) body.setMarginEnd(dp(layout.railWidthDp()));
            else body.setMarginStart(dp(layout.railWidthDp()));
            view.addView(content, body);
            FrameLayout.LayoutParams railSize = new FrameLayout.LayoutParams(dp(layout.railCapsuleWidthDp()), -2,
                    (railRight ? Gravity.END : Gravity.START) | Gravity.CENTER_VERTICAL);
            if (railRight) railSize.setMarginEnd(dp(layout.railMarginDp()));
            else railSize.setMarginStart(dp(layout.railMarginDp()));
            railSize.topMargin = railSize.bottomMargin = dp(10);
            view.addView(railScroll, railSize);
        } else {
            view.addView(content, new FrameLayout.LayoutParams(-1, -1));
            FrameLayout.LayoutParams dock = new FrameLayout.LayoutParams(dp(layout.dockWidthDp()), dp(dockHeight),
                    Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
            dock.bottomMargin = dp(10);
            view.addView(surfaceHost, dock);
        }
        String[] labels = HubWindowLayout.NAV_LABELS;
        int[] pages = {0, 3, 2};
        int[] icons = {R.drawable.ic_nav_devices, R.drawable.ic_nav_files, R.drawable.ic_nav_settings};
        for (int i = 0; i < labels.length; i++) {
            final int page = pages[i];
            LinearLayout item = new LinearLayout(activity); item.setOrientation(LinearLayout.VERTICAL); item.setGravity(Gravity.CENTER);
            int padding = dp(HubWindowLayout.NAV_ITEM_PADDING);
            item.setMinimumHeight(dp(rail ? 64 : dockHeight - 2 * HubWindowLayout.NAV_PADDING));
            item.setPadding(padding, padding, padding, padding);
            ImageView icon = new ImageView(activity); icon.setImageResource(icons[i]); icon.setScaleType(ImageView.ScaleType.CENTER);
            icon.setPadding(dp(12),dp(4),dp(12),dp(4));
            icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            icon.setDuplicateParentStateEnabled(true);
            item.addView(icon, new LinearLayout.LayoutParams(dp(48), dp(HubWindowLayout.NAV_ICON_HEIGHT)));
            TextView label = layout.navigationLabel(labels[i]);
            item.addView(label, new LinearLayout.LayoutParams(-1, -2));
            item.setContentDescription(labels[i]); item.setFocusable(true); item.setClickable(true);
            item.setStateListAnimator(null); item.setElevation(0);
            item.setDefaultFocusHighlightEnabled(false);
            item.setOnClickListener(v -> listener.select(page));
            HubMotion.tapFeedback(item);
            HubEdge.attach(item, 16);
            item.setTag(page);
            navigation.addView(item, rail ? new LinearLayout.LayoutParams(-1, -2) : new LinearLayout.LayoutParams(0, -1, 1));
            items.add(item);
        }
        select(selected);
    }

    void select(int page) {
        sample.invalidate();
        for (int i = 0; i < items.size(); i++) {
            LinearLayout item = items.get(i); boolean selected = ((Integer)item.getTag()) == (page == 1 ? 0 : page);
            ImageView icon = (ImageView)item.getChildAt(0); TextView label = (TextView)item.getChildAt(1);
            int color = selected ? HubTheme.accent(activity) : HubTheme.muted(activity);
            label.setTextColor(color); icon.setImageTintList(android.content.res.ColorStateList.valueOf(color));
            StateListDrawable states = new StateListDrawable();
            states.addState(new int[]{android.R.attr.state_focused}, new LayerDrawable(new android.graphics.drawable.Drawable[]{
                    HubUiKit.outlined(activity, Color.TRANSPARENT, HubTheme.focus(activity), 24)}));
            states.addState(new int[]{}, new ColorDrawable(Color.TRANSPARENT));
            boolean newlySelected = selected && !item.isSelected();
            item.setBackground(states); item.setSelected(selected);
            if (newlySelected) {
                if (current != null) navigation.move(current, item);
                current = item;
                HubMotion.selected(icon);
            }
        }
    }

    void arriveFrom(int page) {
        if (current == null) return;
        for (View item : items) {
            if ((Integer) item.getTag() == (page == 1 ? 0 : page) && item != current)
                navigation.arrive(item, current);
        }
    }

    private int dp(int value) { return HubUiKit.dp(activity, value); }
}
