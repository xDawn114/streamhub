package com.limelight.streamhub;

import android.app.Activity;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Owns tab selection and restoration of scroll after returning from a panel subpage. */
final class HubToolbarNavigation {
    private final Activity activity;
    private final View panel;
    private final ScrollView body;
    private final LinearLayout pages;
    private final HubTabStrip tabRow;
    private final Button[] tabs;
    private final LinearLayout[] sections;
    private final Button backButton;
    private final TextView sessionTitle;
    private final Runnable refreshLayout;
    private final Supplier<Drawable> tabBackground;
    private HubStreamPage subpage;
    private int selectedTab;
    private final int[] scrollPositions = new int[3];

    HubToolbarNavigation(
            Activity activity,
            View panel,
            ScrollView body,
            LinearLayout pages,
            HubTabStrip tabRow,
            Button[] tabs,
            LinearLayout[] sections,
            Button backButton,
            TextView sessionTitle,
            Runnable refreshLayout,
            Supplier<Drawable> tabBackground) {
        this.activity = activity;
        this.panel = panel;
        this.body = body;
        this.pages = pages;
        this.tabRow = tabRow;
        this.tabs = tabs;
        this.sections = sections;
        this.backButton = backButton;
        this.sessionTitle = sessionTitle;
        this.refreshLayout = refreshLayout;
        this.tabBackground = tabBackground;
    }

    boolean hasSubpage() {
        return subpage != null;
    }

    void setTitle(String title) {
        mainTitle = title == null ? "远程电脑" : title;
        if (subpage == null) sessionTitle.setText(mainTitle);
    }

    void openSubpage(String title, Consumer<HubStreamPage> build) {
        if (subpage != null) return;
        scrollPositions[selectedTab] = body.getScrollY();
        sections[selectedTab].animate().cancel();
        sections[selectedTab].setVisibility(View.GONE);
        subpage = new HubStreamPage(activity, () -> body.post(() -> body.scrollTo(0, 0)));
        subpageTitle = title;
        pages.addView(subpage, new LinearLayout.LayoutParams(-1, -2));
        build.accept(subpage);
        updatePageHeader();
        refreshLayout.run();
        HubMotion.contentIn(subpage, 20, 0, 0);
        body.post(
                () -> {
                    if (subpage != null) body.scrollTo(0, 0);
                });
        if (!backButton.isInTouchMode()) backButton.requestFocus();
    }

    void backFromSubpage() {
        if (subpage == null || subpage.back()) return;
        closeSubpage(true);
    }

    void closeSubpage(boolean animate) {
        if (subpage == null) return;
        subpage.close();
        pages.removeView(subpage);
        subpage = null;
        updatePageHeader();
        refreshLayout.run();
        for (int i = 0; i < sections.length; i++) {
            sections[i].setAlpha(1f);
            sections[i].setVisibility(i == selectedTab ? View.VISIBLE : View.GONE);
        }
        if (animate) HubMotion.contentIn(sections[selectedTab], -14, 0, 0);
        body.post(
                () -> {
                    if (subpage == null) body.scrollTo(0, scrollPositions[selectedTab]);
                });
    }

    private String subpageTitle, mainTitle = "远程电脑";

    private void updatePageHeader() {
        backButton.setVisibility(subpage == null ? View.GONE : View.VISIBLE);
        sessionTitle.setText(subpage == null ? mainTitle : subpageTitle);
        FrameLayout.LayoutParams size = (FrameLayout.LayoutParams) sessionTitle.getLayoutParams();
        size.setMarginStart(subpage == null ? HubUiKit.dp(activity, 4) : HubUiKit.dp(activity, 84));
        sessionTitle.setLayoutParams(size);
    }

    void selectTab(int index) {
        int previous = selectedTab;
        scrollPositions[previous] = body.getScrollY();
        selectedTab = index;
        for (int i = 0; i < sections.length; i++) {
            if (i == index || i == previous || !tabInitialized) {
                tabs[i].setSelected(i == index);
                tabs[i].setTextColor(i == index ? android.graphics.Color.WHITE : HubStreamUi.MUTED);
                tabs[i].setBackground(tabBackground.get());
            }
        }
        tabInitialized = true;
        tabRow.select(tabs[index]);
        for (int i = 0; i < sections.length; i++) {
            sections[i].animate().cancel();
            sections[i].setAlpha(1f);
            sections[i].setTranslationX(0f);
            sections[i].setVisibility(i == index ? View.VISIBLE : View.GONE);
        }
        if (previous != index && panel.isShown())
            HubMotion.contentIn(sections[index], index > previous ? 8 : -8, 0, 0);
        body.post(
                () -> {
                    if (selectedTab == index && subpage == null)
                        body.scrollTo(0, scrollPositions[index]);
                });
    }

    private boolean tabInitialized;
}
