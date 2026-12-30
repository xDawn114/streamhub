package com.limelight.streamhub;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.SharedPreferences;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.ToggleButton;

import com.limelight.binding.input.KeyboardTranslator;

import java.util.ArrayList;
import java.util.List;

/** Compact controls that remain reachable without taking over the remote desktop. */
public final class RtInputToolbar {
    public interface Callbacks {
        void showKeyboard();

        void sendText(String text);

        void sendKeys(short[] keys);

        default void sendMouseButton(byte button) {}

        default void mouseButtonState(byte button, boolean down) {}

        default void moveHeldMouse(float dx, float dy) {}

        default void sendMouseHighResScroll(short amount) {}

        void showFullKeyboard();

        default void toggleStats() {}

        default void showDiagnostics(HubStreamPage page) {}

        default void showAudioSettings(HubStreamPage page) {}

        default boolean audioAvailable() {
            return false;
        }

        default boolean audioMuted() {
            return false;
        }

        default void toggleAudio() {}

        default boolean viewOnly() {
            return false;
        }

        default void toggleViewOnly() {}

        default boolean pipAvailable() {
            return false;
        }

        default void enterPip() {}

        default boolean fullscreen() {
            return true;
        }

        default void toggleFullscreen() {}

        default boolean remoteDesktop() {
            return false;
        }

        default Rect videoBounds() {
            return null;
        }

        default android.view.SurfaceView frostSource() {
            return null;
        }

        default View mouseModes(Runnable changed) {
            return null;
        }

        default boolean trackpadMode() {
            return false;
        }

        default void setTrackpadMode(boolean value) {}

        default boolean gestureAvailable() { return remoteDesktop(); }

        default boolean gestureMode() { return false; }

        default void setGestureMode() {}

        default void showDisplaySettings(HubStreamPage page) {}

        default void showResolutionSettings(HubStreamPage page) {}

        default void showPrivacySettings(HubStreamPage page) {}

        default boolean privacyAvailable() {
            return false;
        }

        default void rotateScreen() {}

        default void toggleZoom() {}

        default boolean zoomEnabled() {
            return false;
        }

        default float zoomScale() {
            return 1f;
        }

        default void resetZoom() {}

        default void scaleZoom(float factor) {}

        default void sendClipboard() {}

        default void quickTransfer(String action) {}

        default void fetchClipboard() {}

        default View warningSettings() {
            return null;
        }

        default void showLockSettings(HubStreamPage page) {}

        default void disconnect() {}

        default void hideKeyboard() {}
    }

    private static final int CARD = HubStreamUi.CARD, BORDER = HubStreamUi.BORDER;
    private static final int TEXT = HubStreamUi.TEXT,
            MUTED = HubStreamUi.MUTED,
            ACCENT = HubStreamUi.ACCENT;
    private static final int SELECTED = HubStreamUi.SELECTED, DANGER = HubStreamUi.DANGER;
    private static final int CONTROL_GAP = 8;
    private final Activity activity;
    private final FrameLayout parent;
    private final Callbacks callbacks;
    private final java.util.function.Supplier<android.view.SurfaceView> frostSource;
    private final HubGlass panelGlass, viewportGlass;
    private final LinearLayout panel, pages;
    private final HubToolbarChrome chrome;
    private final HubToolbarChrome.Footer footer;
    private final HubToolbarPages.Input input;
    private final List<Button> writableActions = new ArrayList<>();
    private final HubControlGlyph entryGlyph;
    private final Runnable fadeEntry = this::fadeEntry;
    private final ScrollView body;
    private final Button statsButton;
    private final ImageButton entry;
    private final android.widget.Switch viewportSwitch;
    private final LinearLayout viewportControls, importedShortcuts;
    private final HubToolbarGrid[] shortcutGrids = new HubToolbarGrid[2];
    private Object shortcutValue = new Object();
    private String importedValue;
    private final TextView viewportLabel, viewportHint;
    private final Button viewportSmaller, viewportLarger, viewportReset, viewportDone, resetView;
    private final LinearLayout[] sections = new LinearLayout[3];
    private final TextView sessionDetail;
    private final HubToolbarNavigation navigation;
    private View expandedInline;
    private Button expandedRow;
    private CharSequence expandedLabel;
    private final ToggleButton[] modifiers = new ToggleButton[4];
    private final short[] modifierKeys = {
        KeyboardTranslator.VK_LCONTROL,
        KeyboardTranslator.VK_LMENU,
        KeyboardTranslator.VK_LSHIFT,
        KeyboardTranslator.VK_LWIN
    };
    private final ViewTreeObserver.OnGlobalLayoutListener layoutListener = this::refreshLayout;
    private final Rect usableFrame = new Rect();
    private final int[] parentLocation = new int[2];
    private AlertDialog textDialog, disconnectDialog, shortcutEditor;
    private String textDraft = "";
    private boolean pictureInPicture, disposed, keyboardVisible;
    private boolean adjustingViewport, updatingViewport;
    private float viewportScale = 1f;
    private final SharedPreferences positionPrefs;
    private final HubToolbarPosition position;
    private final HubFloatingMouse floatingMouse;
    private final HubQuickBarView quickBar;

    public RtInputToolbar(Activity activity, FrameLayout parent, Callbacks callbacks) {
        this.activity = activity;
        this.parent = parent;
        this.callbacks = callbacks;
        entryGlyph = new HubControlGlyph("controls", TEXT, dp(18));
        frostSource = callbacks::frostSource;
        HubStreamFrost.register(activity, frostSource);
        positionPrefs = activity.getSharedPreferences("streamhub_controls", Context.MODE_PRIVATE);
        position = new HubToolbarPosition(activity, positionPrefs, this::refreshLayout);
        floatingMouse = new HubFloatingMouse(activity, parent, this, callbacks, positionPrefs);
        quickBar = callbacks.remoteDesktop()
                ? new HubQuickBarView(activity, parent, this, callbacks, positionPrefs) : null;

        panel = column();
        HubStreamUi.keepColors(panel);
        panelGlass = HubGlass.controlPanel(activity);
        panel.setBackground(panelGlass);
        HubUiKit.lift(panel, 6);
        panel.setPadding(dp(16), dp(14), dp(16), dp(16));
        panel.setVisibility(View.GONE);
        panel.setClickable(true);
        parent.addView(
                panel,
                new FrameLayout.LayoutParams(
                        dp(420), dp(500), Gravity.TOP | Gravity.CENTER_HORIZONTAL));

        chrome = new HubToolbarChrome(activity, this, callbacks, panel, this::confirmDisconnect);

        body = new ScrollView(activity);
        body.setFillViewport(false);
        body.setClipToPadding(false);
        body.setPadding(0, 0, 0, dp(10));
        body.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        body.setVerticalScrollBarEnabled(true);
        pages = column();
        body.addView(pages, new ScrollView.LayoutParams(-1, -2));
        panel.addView(body, new LinearLayout.LayoutParams(-1, 0, 1));
        for (int i = 0; i < sections.length; i++) {
            sections[i] = column();
            pages.addView(sections[i], new LinearLayout.LayoutParams(-1, -2));
        }

        navigation =
                new HubToolbarNavigation(
                        activity,
                        panel,
                        body,
                        pages,
                        chrome.tabRow,
                        chrome.tabs,
                        sections,
                        chrome.backButton,
                        chrome.sessionTitle,
                        this::refreshLayout,
                        () -> buttonBackground(0, 0, 20));

        HubToolbarPages menuPages = new HubToolbarPages(this, activity, callbacks);
        input = menuPages.input(sections[0]);
        importedShortcuts = menuPages.shortcuts(sections[1], modifiers);
        refreshShortcuts();
        refreshImportedShortcuts();
        HubToolbarPages.Display display = menuPages.display(sections[2], chrome.diagnosticsQuick);
        sessionDetail = display.sessionDetail;
        viewportSwitch = display.viewportSwitch;
        resetView = display.resetView;
        statsButton = display.statsButton;

        footer = chrome.attachFooter(panel, () -> {
            collapse();
            if (keyboardVisible) callbacks.hideKeyboard();
            else callbacks.showKeyboard();
        });

        entry = iconAction("controls", 18, TEXT, "展开电脑控制", this::show);
        entry.setImageDrawable(entryGlyph);
        entry.setContentDescription("展开电脑控制：输入、快捷键和画面设置");
        entry.setBackground(buttonBackground(0xDE232325, BORDER, 24));
        HubUiKit.lift(entry, 6);
        entry.setOnTouchListener(this::handleDrag);
        parent.addView(
                entry,
                new FrameLayout.LayoutParams(
                        dp(48), dp(48), Gravity.TOP | Gravity.CENTER_HORIZONTAL));

        viewportControls = column();
        HubStreamUi.keepColors(viewportControls);
        viewportControls.setPadding(dp(12), dp(8), dp(12), dp(12));
        viewportGlass = new HubGlass(activity, 16, true);
        viewportControls.setBackground(viewportGlass);
        HubUiKit.lift(viewportControls, 6);
        viewportControls.setClickable(true);
        viewportControls.setVisibility(View.GONE);
        LinearLayout viewportHeader = column();
        viewportHeader.setMinimumHeight(dp(48));
        viewportHeader.setGravity(Gravity.CENTER_VERTICAL);
        viewportHeader.setContentDescription("拖动缩放调整条");
        viewportHeader.setOnTouchListener(this::handleDrag);
        viewportLabel = text("调整视图 · 100%", 14, TEXT);
        viewportLabel.setTypeface(null, Typeface.BOLD);
        viewportHeader.addView(viewportLabel);
        viewportHint = text("单指拖动 · 双指缩放 · 不操作电脑", 12, MUTED);
        viewportHeader.addView(viewportHint);
        viewportControls.addView(viewportHeader, new LinearLayout.LayoutParams(-1, -2));
        HubToolbarGrid viewportActions = grid(viewportControls, 48, 4, 8);
        viewportSmaller = action("−", () -> changeViewportScale(0.8f), false);
        viewportSmaller.setContentDescription("缩小本机画面");
        viewportLarger = action("＋", () -> changeViewportScale(1.25f), false);
        viewportLarger.setContentDescription("放大本机画面，最大四倍");
        viewportReset =
                action(
                        "还原",
                        () -> {
                            callbacks.resetZoom();
                            setViewportState(callbacks.zoomEnabled(), callbacks.zoomScale());
                        },
                        false);
        viewportReset.setContentDescription("还原画面至100%，继续调整");
        viewportDone =
                action(
                        "完成",
                        () -> {
                            callbacks.toggleZoom();
                            setViewportState(callbacks.zoomEnabled(), callbacks.zoomScale());
                        },
                        true);
        viewportDone.setContentDescription("保留当前缩放，恢复触屏控制电脑");
        for (Button button :
                new Button[] {viewportSmaller, viewportLarger, viewportReset, viewportDone})
            viewportActions.addView(button);
        parent.addView(
                viewportControls,
                new FrameLayout.LayoutParams(dp(400), -2, Gravity.TOP | Gravity.LEFT));
        setViewportState(callbacks.zoomEnabled(), callbacks.zoomScale());
        selectTab(0);
        parent.getViewTreeObserver().addOnGlobalLayoutListener(layoutListener);
        // A tap on the surrounding root closes the expanded controls while the
        // event continues to the streaming surface underneath.
        parent.setOnTouchListener(
                (view, event) -> {
                    if (event.getActionMasked() == MotionEvent.ACTION_DOWN
                            && panel.getVisibility() == View.VISIBLE) {
                        Rect bounds = new Rect();
                        panel.getHitRect(bounds);
                        if (!bounds.contains(Math.round(event.getX()), Math.round(event.getY())))
                            collapse();
                    }
                    return false;
                });
        parent.post(this::refreshLayout);
        wakeEntry();
    }

    private void entryAlpha(float value) {
        entry.animate().cancel();
        if (HubMotion.reduced(activity)) entry.setAlpha(value);
        else
            entry.animate()
                    .alpha(value)
                    .setDuration(HubMotion.STANDARD_MS)
                    .setInterpolator(HubMotion.curve())
                    .start();
    }

    private void fadeEntry() {
        if (!disposed && entry.getVisibility() == View.VISIBLE) entryAlpha(0.5f);
    }

    private void wakeEntry() {
        entryAlpha(1f);
        entry.removeCallbacks(fadeEntry);
        entry.postDelayed(fadeEntry, 4000);
    }

    void addRowControl(LinearLayout row, Button button, int width, int height, float weight) {
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(width, height, weight);
        if (row.getChildCount() > 0) size.setMarginStart(dp(CONTROL_GAP));
        row.addView(button, size);
    }

    private void refreshImportedShortcuts() {
        String json =
                activity.getSharedPreferences(HubShortcutBindings.PREFS, Context.MODE_PRIVATE)
                        .getString(HubShortcutBindings.KEY, "");
        if (json.equals(importedValue)) return;
        importedValue = json;
        for (int i = 0; i < importedShortcuts.getChildCount(); i++) {
            View child = importedShortcuts.getChildAt(i);
            if (child instanceof HubToolbarGrid) clearKeyGrid((HubToolbarGrid) child);
        }
        importedShortcuts.removeAllViews();
        if (json.isEmpty()) return;
        try {
            List<HubShortcutBindings.Binding> bindings = HubShortcutBindings.parse(json);
            if (bindings.isEmpty()) return;
            sectionHeading(importedShortcuts, "导入的快捷键");
            HubToolbarGrid grid = grid(importedShortcuts, 128, 2, 0);
            for (HubShortcutBindings.Binding binding : bindings)
                importedShortcut(grid, binding.name, binding.keys);
        } catch (Exception error) {
            com.limelight.LimeLog.warning("Custom shortcuts: " + error);
            addHint(importedShortcuts, "已保存的快捷键文件格式无效，请在设置中重新导入。", 8);
        }
    }

    void refreshQuickState() {
        boolean audible = callbacks.audioAvailable() && !callbacks.audioMuted(),
                viewOnly = callbacks.viewOnly();
        chrome.audioQuick.setSelected(audible);
        chrome.audioQuick.setText(audible ? "声音开" : "声音关");
        chrome.audioQuick.setBackground(
                buttonBackground(audible ? SELECTED : 0, 0, 12));
        chrome.watchQuick.setSelected(viewOnly);
        chrome.watchQuick.setText(viewOnly ? "观看中" : "仅观看");
        chrome.watchQuick.setBackground(
                buttonBackground(viewOnly ? SELECTED : 0, 0, 12));
        boolean trackpad = callbacks.trackpadMode();
        boolean gestures = callbacks.gestureMode();
        selectMode(input.directTouch, !trackpad && !gestures);
        selectMode(input.trackpadTouch, trackpad);
        if (input.gestureTouch != null) selectMode(input.gestureTouch, gestures);
        if (input.mouse != null) {
            input.mouse.setVisibility(trackpad ? View.VISIBLE : View.GONE);
            input.mouse.setEnabled(!viewOnly);
        }
        if (!trackpad || viewOnly) floatingMouse.hide();
        if (viewOnly) {
            sections[1].cancelPendingInputEvents();
            clearModifiers();
        }
        for (Button action : writableActions) action.setEnabled(!viewOnly);
    }

    private void selectMode(Button button, boolean selected) {
        button.setSelected(selected);
        button.setBackground(buttonBackground(selected ? SELECTED : CARD, selected ? ACCENT : BORDER));
    }

    void changeMode(Runnable select) {
        closeInline();
        releaseMouse();
        select.run();
        refreshQuickState();
    }

    Button playerAction(String label, String glyph, Runnable task) {
        Button button = withIcon(action(label, task, false), glyph);
        button.setOnClickListener(v -> {
            if (disposed || pictureInPicture || callbacks.viewOnly() || !v.isShown() || !v.isEnabled()
                    || !activity.hasWindowFocus() || activity.isFinishing() || activity.isDestroyed()) return;
            collapse();
            task.run();
        });
        writableActions.add(button);
        return button;
    }

    public void setWarning(boolean visible, String detail) {
        entryGlyph.warning(visible);
        chrome.diagnosticGlyph.warning(visible);
        chrome.diagnosticsQuick.setTextColor(visible ? HubStreamUi.WARNING : TEXT);
        String label = visible ? detail + " · 查看串流诊断" : "查看串流诊断";
        if (!label.contentEquals(
                chrome.diagnosticsQuick.getContentDescription() == null
                        ? ""
                        : chrome.diagnosticsQuick.getContentDescription())) {
            chrome.diagnosticsQuick.setContentDescription(label);
            chrome.diagnosticsQuick.setTooltipText(label);
        }
        entry.setContentDescription("展开电脑控制：输入、快捷键和画面设置" + (visible ? "，" + detail : ""));
    }

    LinearLayout column() {
        LinearLayout view = new LinearLayout(activity);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }

    TextView text(String value, int size, int color) {
        TextView view = new TextView(activity);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setLineSpacing(dp(3), 1);
        return view;
    }

    void sectionHeading(LinearLayout section, String title) {
        TextView heading = text(title, 14, MUTED);
        heading.setTypeface(null, Typeface.BOLD);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = section.getChildCount() == 0 ? 0 : dp(20);
        params.bottomMargin = dp(10);
        section.addView(heading, params);
    }

    LinearLayout controlGroup(LinearLayout section) {
        LinearLayout group = column();
        group.setBackground(shape(CARD, BORDER, 12));
        group.setPadding(dp(2), dp(2), dp(2), dp(2));
        addWide(section, group);
        return group;
    }

    void addControlRow(LinearLayout group, Button row, boolean opensDialog) {
        if (group.getChildCount() > 0) {
            View divider = new View(activity);
            divider.setBackgroundColor(BORDER);
            LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-1, dp(1));
            size.setMarginStart(dp(12));
            size.setMarginEnd(dp(12));
            group.addView(divider, size);
        }
        row.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(8), dp(12), dp(8));
        row.setBackground(buttonBackground(0, 0));
        if (opensDialog) {
            HubControlGlyph chevron = new HubControlGlyph("chevron", MUTED);
            chevron.setBounds(0, 0, dp(16), dp(16));
            row.setCompoundDrawablesRelative(row.getCompoundDrawablesRelative()[0], null, chevron, null);
        }
        addWide(group, row);
    }

    String panelLayoutLabel() {
        return "面板展开方式 · " + HubPanelLayout.label(activity);
    }

    void refreshPanelLayoutChoice() {
        expandedLabel = panelLayoutLabel();
        expandedRow.setText(expandedLabel + "  ▴");
        expandedRow.setContentDescription(expandedLabel + "，已展开");
        refreshLayout();
    }

    boolean updatingViewport() {
        return updatingViewport;
    }

    void addInline(LinearLayout group, String label, java.util.function.Supplier<View> build) {
        Button row = action(label + "  ▾", () -> {}, false);
        row.setContentDescription(label + "，已收起");
        addControlRow(group, row, false);
        row.setOnClickListener(
                v -> {
                    boolean open = expandedRow != row;
                    closeInline();
                    if (!open) return;
                    View options = build.get();
                    if (options == null) return;
                    expandedLabel = row.getText().toString().replaceFirst("  ▾$", "");
                    expandedRow = row;
                    expandedInline = options;
                    row.setText(expandedLabel + "  ▴");
                    row.setContentDescription(expandedLabel + "，已展开");
                    LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-1, -2);
                    size.setMarginStart(dp(12));
                    size.setMarginEnd(dp(12));
                    size.bottomMargin = dp(6);
                    group.addView(options, group.indexOfChild(row) + 1, size);
                    HubMotion.contentIn(options, 0, -4, 0);
                });
    }

    private void closeInline() {
        if (expandedInline == null) return;
        clearModifiers();
        ((ViewGroup) expandedInline.getParent()).removeView(expandedInline);
        expandedRow.setText(expandedLabel + "  ▾");
        expandedRow.setContentDescription(expandedLabel + "，已收起");
        expandedInline = null;
        expandedRow = null;
    }

    void addSubpage(
            LinearLayout group, String title, java.util.function.Consumer<HubStreamPage> build) {
        addControlRow(group, action(title, () -> openSubpage(title, build), false), true);
    }

    void backFromSubpage() {
        navigation.backFromSubpage();
    }

    void openSubpage(String title, java.util.function.Consumer<HubStreamPage> build) {
        navigation.openSubpage(title, build);
    }

    void addHint(LinearLayout section, String value, int top) {
        addWide(section, text(value, 12, MUTED), top);
    }

    void addWide(LinearLayout section, View view) {
        addWide(section, view, 0);
    }

    void addWide(LinearLayout section, View view, int top) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(top);
        section.addView(view, params);
    }

    HubToolbarGrid grid(LinearLayout section, int minimumCell, int maxColumns, int top) {
        HubToolbarGrid grid =
                new HubToolbarGrid(activity, dp(minimumCell), maxColumns, dp(CONTROL_GAP));
        addWide(section, grid, top);
        return grid;
    }

    void configureButton(Button button) {
        button.setAllCaps(false);
        button.setTextSize(14);
        button.setGravity(Gravity.CENTER);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(dp(48));
        button.setMinimumHeight(dp(48));
        button.setPadding(dp(10), dp(8), dp(10), dp(8));
        button.setMaxLines(2);
        button.setStateListAnimator(null);
    }

    Button action(String label, Runnable action, boolean primary) {
        Button button = new Button(activity);
        configureButton(button);
        button.setText(label);
        button.setTextColor(
                new ColorStateList(
                        new int[][] {{-android.R.attr.state_enabled}, {}},
                        new int[] {MUTED, primary ? 0xFFFFFFFF : TEXT}));
        button.setBackground(
                buttonBackground(
                        primary ? HubStreamUi.PRIMARY : CARD,
                        primary ? HubStreamUi.PRIMARY : BORDER));
        HubUiKit.lift(button, primary ? 2 : 1);
        button.setOnClickListener(view -> action.run());
        HubEdge.attach(button, 10);
        HubMotion.tapFeedback(button);
        return button;
    }

    Button withIcon(Button button, String kind) {
        HubControlGlyph icon = new HubControlGlyph(kind, TEXT, dp(20));
        button.setCompoundDrawablesRelativeWithIntrinsicBounds(icon, null, null, null);
        button.setCompoundDrawablePadding(dp(8));
        button.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        button.setPaddingRelative(dp(12), dp(6), dp(8), dp(6));
        return button;
    }

    ImageButton iconAction(
            String glyph, int size, int color, String description, Runnable action) {
        ImageButton button = new ImageButton(activity);
        button.setBackground(buttonBackground(CARD, BORDER));
        HubUiKit.lift(button, 1);
        button.setPadding(0, 0, 0, 0);
        button.setStateListAnimator(null);
        button.setScaleType(ImageView.ScaleType.CENTER);
        button.setImageDrawable(new HubControlGlyph(glyph, color, dp(size)));
        button.setContentDescription(description);
        button.setOnClickListener(view -> action.run());
        HubEdge.attach(button, 10);
        HubMotion.tapFeedback(button);
        return button;
    }

    void shortcutSection(LinearLayout section, int index) {
        String title = HubQuickBarModel.SECTIONS[index];
        LinearLayout header = new LinearLayout(activity);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView heading = text(title, 14, MUTED);
        heading.setTypeface(null, Typeface.BOLD);
        header.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));
        Button edit = action("编辑", () -> editShortcuts(index), false);
        edit.setContentDescription("编辑" + title);
        header.addView(edit, dp(64), -2);
        addWide(section, header, index == HubQuickBarModel.COMBOS ? 8 : 16);
        shortcutGrids[index] = index == HubQuickBarModel.COMBOS
                ? grid(section, 128, 2, 8) : grid(section, 64, 4, 8);
    }

    private void editShortcuts(int index) {
        if (disposed || pictureInPicture || editingShortcuts()) return;
        panel.cancelPendingInputEvents();
        clearModifiers();
        shortcutEditor = HubQuickBarEditor.showMenu(activity, true, index, this::refreshShortcuts);
    }

    private boolean editingShortcuts() {
        return shortcutEditor != null && shortcutEditor.isShowing();
    }

    private void refreshShortcuts() {
        Object saved = positionPrefs.getAll().get(HubQuickBarModel.MENU_PREF);
        if (java.util.Objects.equals(shortcutValue, saved)) return;
        shortcutValue = saved;
        HubQuickBarModel model = HubQuickBarModel.loadMenu(activity);
        for (int index = 0; index < shortcutGrids.length; index++) {
            HubToolbarGrid grid = shortcutGrids[index];
            clearKeyGrid(grid);
            List<HubQuickBarModel.Item> items = model.groups.get(index).items;
            for (int i = 0; i < items.size(); i++) {
                HubQuickBarModel.Item item = items.get(i);
                if (index == HubQuickBarModel.SINGLES) {
                    Button key = keyAction(item.name, () -> sendChord(item.keys));
                    key.setContentDescription(item.label() + "，发送到电脑");
                    grid.addView(key);
                } else {
                    int target = i;
                    Button key = combination(item.label(), item.keys, i < model.pinned);
                    key.setOnLongClickListener(v -> {
                        if (!model.recovered && !editingShortcuts()) togglePin(target);
                        return true;
                    });
                    grid.addView(key);
                }
            }
        }
    }

    private void togglePin(int index) {
        HubQuickBarModel menu = HubQuickBarModel.loadMenu(activity);
        if (menu.recovered || !java.util.Objects.equals(shortcutValue,
                positionPrefs.getAll().get(HubQuickBarModel.MENU_PREF))) {
            refreshShortcuts();
            return;
        }
        menu.togglePin(index);
        try {
            if (!menu.save(activity)) android.widget.Toast.makeText(activity,
                    "置顶设置未保存，请重试", android.widget.Toast.LENGTH_SHORT).show();
        } catch (org.json.JSONException invalid) {
            android.widget.Toast.makeText(activity, invalid.getMessage(), android.widget.Toast.LENGTH_SHORT).show();
        }
        refreshShortcuts();
    }

    private void clearKeyGrid(HubToolbarGrid grid) {
        grid.cancelPendingInputEvents();
        for (int i = 0; i < grid.getChildCount(); i++) writableActions.remove(grid.getChildAt(i));
        grid.removeAllViews();
    }

    private Button keyAction(String label, Runnable action) {
        Button button = action(label, action, false);
        button.setOnClickListener(v -> {
            if (disposed || pictureInPicture || editingShortcuts() || callbacks.viewOnly()
                    || !v.isEnabled() || !v.isShown() || !activity.hasWindowFocus()
                    || activity.isFinishing() || activity.isDestroyed()) return;
            action.run();
            clearModifiers();
        });
        button.setEnabled(!callbacks.viewOnly());
        writableActions.add(button);
        return button;
    }

    private void sendChord(int[] codes) {
        short[] chord = new short[codes.length];
        for (int i = 0; i < chord.length; i++) chord[i] = (short) codes[i];
        callbacks.sendKeys(chord);
    }

    void customKey(HubToolbarGrid grid, String label, int code) {
        Button button = keyAction(label, () -> {
            List<Short> keys = new ArrayList<>();
            for (int i = 0; i < modifiers.length; i++)
                if (modifiers[i].isChecked() && modifierKeys[i] != code) keys.add(modifierKeys[i]);
            keys.add((short) code);
            short[] chord = new short[keys.size()];
            for (int i = 0; i < chord.length; i++) chord[i] = keys.get(i);
            callbacks.sendKeys(chord);
        });
        button.setContentDescription(label + "，与选中的修饰键一起发送到电脑");
        grid.addView(button);
    }

    private Button combination(String label, int[] codes, boolean pinned) {
        Button button = keyAction((pinned ? "★ " : "") + label, () -> {
            sendChord(codes);
            if (codes[codes.length - 1] == KeyboardTranslator.VK_TAB) collapse();
        });
        button.setTextSize(13);
        button.setContentDescription(label + "，组合键发送到电脑，长按" + (pinned ? "取消置顶" : "置顶"));
        return button;
    }

    private void importedShortcut(HubToolbarGrid grid, String label, int[] codes) {
        String pref = "pinned_" + label;
        boolean pinned = positionPrefs.getBoolean(pref, false);
        Button button = combination(label, codes, pinned);
        button.setOnLongClickListener(v -> {
            positionPrefs.edit().putBoolean(pref, !pinned).apply();
            grid.removeView(button);
            writableActions.remove(button);
            importedShortcut(grid, label, codes);
            return true;
        });
        grid.addView(button, pinned ? 0 : grid.getChildCount());
    }

    void selectTab(int index) {
        closeInline();
        clearModifiers();
        navigation.selectTab(index);
    }

    void clearModifiers() {
        for (ToggleButton modifier : modifiers) if (modifier != null) modifier.setChecked(false);
    }

    private boolean handleDrag(View view, MotionEvent event) {
        boolean floating =
                view == chrome.handleArea && HubPanelLayout.FLOAT.equals(HubPanelLayout.mode(activity));
        View anchor =
                floating ? panel : view.getParent() == viewportControls ? viewportControls : entry;
        return position.handleDrag(
                anchor,
                floating,
                event,
                this::wakeEntry,
                () -> {
                    if (view == entry) show();
                });
    }

    void place(View view, HubOverlayPlacement.Box bounds) {
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) view.getLayoutParams();
        if (lp.gravity != (Gravity.TOP | Gravity.LEFT)
                || lp.leftMargin != bounds.x
                || lp.topMargin != bounds.y
                || lp.width != bounds.width
                || lp.height != bounds.height
                || lp.rightMargin != 0) {
            lp.gravity = Gravity.TOP | Gravity.LEFT;
            lp.leftMargin = bounds.x;
            lp.topMargin = bounds.y;
            lp.rightMargin = 0;
            lp.width = bounds.width;
            lp.height = bounds.height;
            view.setLayoutParams(lp);
        }
    }

    public void show() {
        if (disposed || pictureInPicture) return;
        setViewportState(callbacks.zoomEnabled(), callbacks.zoomScale());
        if (adjustingViewport) return;
        boolean opening = panel.getVisibility() != View.VISIBLE;
        refreshLayout();
        if (opening) {
            boolean left =
                    ((FrameLayout.LayoutParams) entry.getLayoutParams()).leftMargin
                            < parent.getWidth() / 2;
            HubMotion.showPanelFromEdge(activity, panel, left ? -1 : 1);
        }
        refreshQuickState();
        refreshShortcuts();
        refreshImportedShortcuts();
        entry.setVisibility(View.GONE);
        refreshLayout();
        if (opening)
            panel.post(
                    () -> {
                        if (panel.isShown() && !disposed) {
                            HubMotion.actionRailIn(chrome.quickActions);
                            HubMotion.actionRailIn(chrome.tabRow);
                            HubMotion.actionRailIn(footer.root);
                            HubStreamFrost.sample(activity, panel, null, panelGlass);
                        }
                    });
    }

    void collapse() {
        if (editingShortcuts()) shortcutEditor.dismiss();
        navigation.closeSubpage(false);
        closeInline();
        // The panel remains visible during its exit animation.
        for (Button action : writableActions) action.setEnabled(false);
        panelGlass.clearSample();
        HubMotion.hidePanel(
                activity,
                panel,
                () -> {
                    entry.setVisibility(
                            pictureInPicture || disposed || adjustingViewport
                                    ? View.GONE
                                    : View.VISIBLE);
                    clearModifiers();
                    wakeEntry();
                    refreshLayout();
                });
    }

    boolean floatingMouseEnabled() { return floatingMouse.enabled(); }

    public void releaseMouse() { floatingMouse.release(); }

    public boolean dragHeldMouse(MotionEvent event) { return floatingMouse.drag(event); }

    void setFloatingMouseEnabled(boolean enabled) {
        floatingMouse.setEnabled(enabled);
        if (enabled) collapse();
    }

    /** True means the Back action closed local controls and should not leave the stream. */
    public boolean collapseOrConsumeBack() {
        if (editingShortcuts()) {
            shortcutEditor.dismiss();
            return true;
        }
        if (textDialog != null && textDialog.isShowing()) {
            textDialog.dismiss();
            return true;
        }
        if (disconnectDialog != null && disconnectDialog.isShowing()) {
            disconnectDialog.dismiss();
            return true;
        }
        if (navigation.hasSubpage()) {
            backFromSubpage();
            return true;
        }
        if (adjustingViewport) {
            callbacks.toggleZoom();
            setViewportState(callbacks.zoomEnabled(), callbacks.zoomScale());
            return true;
        }
        if (panel.getVisibility() == View.VISIBLE) {
            collapse();
            return true;
        }
        return false;
    }

    /** Close the panel when a touch is delivered to the stream surface. */
    public void collapseFromOutsideTouch() {
        if (panel.getVisibility() == View.VISIBLE) collapse();
    }

    public void setSessionInfo(String title, String detail) {
        navigation.setTitle(title);
        sessionDetail.setText(detail);
        sessionDetail.setVisibility(android.text.TextUtils.isEmpty(detail) ? View.GONE : View.VISIBLE);
    }

    public void setStatsVisible(boolean visible) {
        statsButton.setText(visible ? "隐藏性能信息" : "显示性能信息");
        statsButton.setSelected(visible);
        statsButton.setBackground(
                buttonBackground(visible ? SELECTED : CARD, visible ? ACCENT : BORDER));
    }

    private void changeViewportScale(float factor) {
        callbacks.scaleZoom(factor);
        setViewportState(callbacks.zoomEnabled(), callbacks.zoomScale());
    }

    public void setViewportState(boolean adjusting, float scale) {
        boolean modeChanged = adjustingViewport != adjusting;
        adjustingViewport = adjusting;
        viewportScale =
                Float.isNaN(scale) || Float.isInfinite(scale)
                        ? 1f
                        : Math.max(1f, Math.min(4f, scale));
        updatingViewport = true;
        try {
            viewportSwitch.setChecked(adjusting);
        } finally {
            updatingViewport = false;
        }
        String label = "调整视图 · " + Math.round(viewportScale * 100) + "%";
        if (!label.contentEquals(viewportLabel.getText())) viewportLabel.setText(label);
        String resetLabel = "还原画面 · 当前 " + Math.round(viewportScale * 100) + "%";
        if (!resetLabel.contentEquals(resetView.getText())) resetView.setText(resetLabel);
        viewportSmaller.setEnabled(viewportScale > 1.005f);
        viewportLarger.setEnabled(viewportScale < 3.995f);
        viewportReset.setEnabled(viewportScale > 1.005f);
        resetView.setEnabled(viewportScale > 1.005f);
        syncViewportVisibility();
        if (adjusting) {
            navigation.closeSubpage(false);
            panelGlass.clearSample();
            HubMotion.hideImmediately(panel);
        }
        entry.setVisibility(
                !adjusting
                                && !pictureInPicture
                                && !disposed
                                && panel.getVisibility() != View.VISIBLE
                        ? View.VISIBLE
                        : View.GONE);
        if (modeChanged) refreshLayout();
    }

    private void syncViewportVisibility() {
        if (adjustingViewport && !pictureInPicture && !disposed) {
            if (viewportControls.getVisibility() != View.VISIBLE) {
                HubMotion.showPanel(activity, viewportControls);
                HubStreamFrost.sample(activity, viewportControls, null, viewportGlass);
            }
        } else {
            viewportGlass.clearSample();
            // Once remote input resumes, the zoom controls must no longer intercept it.
            HubMotion.hideImmediately(viewportControls);
        }
    }

    public static boolean imeVisible(WindowInsets insets, boolean frameObscured) {
        // Floating IMEs may only set visibility. Docked IMEs may only shrink the frame.
        return frameObscured || (Build.VERSION.SDK_INT >= 30 && insets != null
                && insets.isVisible(WindowInsets.Type.ime()));
    }

    private static int bottomInset(WindowInsets insets) {
        // The legacy system inset can exclude a docked IME in a full-screen window.
        int bottom = insets.getSystemWindowInsetBottom();
        return Build.VERSION.SDK_INT >= 30
                ? Math.max(bottom, insets.getInsets(WindowInsets.Type.ime()).bottom) : bottom;
    }

    private boolean measureWindow(WindowInsets insets, boolean useParentIfEmpty) {
        int left = 0, right = 0, top = 0, bottom = 0;
        if (insets != null) {
            left = insets.getSystemWindowInsetLeft();
            right = insets.getSystemWindowInsetRight();
            top = insets.getSystemWindowInsetTop();
            bottom = bottomInset(insets);
            if (Build.VERSION.SDK_INT >= 28 && insets.getDisplayCutout() != null) {
                left = Math.max(left, insets.getDisplayCutout().getSafeInsetLeft());
                right = Math.max(right, insets.getDisplayCutout().getSafeInsetRight());
                top = Math.max(top, insets.getDisplayCutout().getSafeInsetTop());
                bottom = Math.max(bottom, insets.getDisplayCutout().getSafeInsetBottom());
            }
        }
        parent.getWindowVisibleDisplayFrame(usableFrame);
        parent.getLocationOnScreen(parentLocation);
        int y = parentLocation[1];
        if (useParentIfEmpty && usableFrame.isEmpty()) {
            usableFrame.top = y;
            usableFrame.bottom = y + parent.getHeight();
        }
        // IME detection uses screen coordinates; placement is relative to the player.
        boolean obscured = bottom > dp(100) || parent.getRootView().getHeight() - usableFrame.bottom > dp(100);
        usableFrame.set(left, Math.max(top, Math.max(0, usableFrame.top - y)),
                parent.getWidth() - right, Math.min(parent.getHeight() - bottom, usableFrame.bottom - y));
        return obscured;
    }

    public void refreshLayout() {
        if (disposed || parent.getWidth() <= 0 || parent.getHeight() <= 0) return;
        WindowInsets insets = parent.getRootWindowInsets();
        boolean frameObscured = measureWindow(insets, true);
        int margin = dp(8);
        HubOverlayPlacement.Box safe =
                new HubOverlayPlacement.Box(
                        usableFrame.left + margin,
                        usableFrame.top + margin,
                        Math.max(1, usableFrame.width() - 2 * margin),
                        Math.max(1, usableFrame.height() - 2 * margin));
        boolean minimalWindow = safe.height < dp(216);
        boolean compact = safe.height < dp(264) || navigation.hasSubpage();
        keyboardVisible = imeVisible(insets, frameObscured);
        boolean floatingIme = keyboardVisible && !frameObscured && Build.VERSION.SDK_INT >= 30
                && insets != null && insets.getInsets(WindowInsets.Type.ime()).bottom == 0;
        String keyboardLabel = keyboardVisible ? "收起键盘" : "键盘";
        if (!keyboardLabel.contentEquals(footer.keyboard.getText()))
            footer.keyboard.setText(keyboardLabel);
        HubOverlayPlacement.Box anchor =
                HubOverlayPlacement.anchor(
                        Math.round(position.anchorX(safe.x + (safe.width - dp(48)))),
                        Math.round(position.anchorY(safe.y + dp(12))),
                        dp(48),
                        dp(48),
                        safe);
        Rect video = callbacks.videoBounds();
        HubOverlayPlacement.Box picture =
                video == null || video.isEmpty()
                        ? null
                        : new HubOverlayPlacement.Box(
                                video.left, video.top, video.width(), video.height());
        String expansion = HubPanelLayout.mode(activity);
        int menuHeight = dp(minimalWindow ? 108 : 568);
        HubOverlayPlacement.Box menu =
                HubPanelLayout.SIDE.equals(expansion)
                        ? HubOverlayPlacement.sidePanel(anchor, dp(440), menuHeight, safe, dp(8))
                        : HubPanelLayout.FLOAT.equals(expansion)
                                ? HubOverlayPlacement.anchor(
                                        Math.round(
                                                position.floatingX(
                                                        safe.x
                                                                + (safe.width
                                                                                - Math.min(
                                                                                        dp(440),
                                                                                        safe.width))
                                                                        / 2f)),
                                        Math.round(
                                                position.floatingY(
                                                        safe.y
                                                                + (safe.height
                                                                                - Math.min(
                                                                                        menuHeight,
                                                                                        safe.height))
                                                                        / 2f)),
                                        dp(440),
                                        menuHeight,
                                        safe)
                                : HubOverlayPlacement.blackBars(
                                        dp(440), menuHeight, safe, picture, dp(280), anchor);
        // Keep the two essential rows reachable above a landscape keyboard.
        chrome.tabRow.setVisibility(minimalWindow || navigation.hasSubpage() ? View.GONE : View.VISIBLE);
        chrome.quickActions.setVisibility(compact ? View.GONE : View.VISIBLE);
        boolean shortPanel = menu.height < dp(320);
        LinearLayout.LayoutParams rail = (LinearLayout.LayoutParams) chrome.tabRow.getLayoutParams();
        int gap = dp(compact ? 0 : shortPanel ? 8 : 12);
        if (rail.topMargin != gap) {
            rail.topMargin = gap;
            chrome.tabRow.setLayoutParams(rail);
        }
        LinearLayout.LayoutParams divider = (LinearLayout.LayoutParams) footer.divider.getLayoutParams();
        int space = dp(shortPanel ? 0 : 5);
        if (divider.bottomMargin != space) {
            divider.bottomMargin = space;
            footer.divider.setLayoutParams(divider);
        }
        footer.divider.setVisibility(minimalWindow ? View.GONE : View.VISIBLE);
        chrome.positionDisconnect(footer.root, compact);
        boolean keyboardOnly = minimalWindow || (compact && keyboardVisible);
        footer.desktop.setVisibility(keyboardOnly ? View.GONE : View.VISIBLE);
        footer.windows.setVisibility(keyboardOnly ? View.GONE : View.VISIBLE);
        LinearLayout.LayoutParams keyboardSize =
                (LinearLayout.LayoutParams) footer.keyboard.getLayoutParams();
        int keyboardStart = dp(keyboardOnly ? 0 : CONTROL_GAP);
        if (keyboardSize.getMarginStart() != keyboardStart) {
            keyboardSize.setMarginStart(keyboardStart);
            footer.keyboard.setLayoutParams(keyboardSize);
        }
        body.setVisibility(minimalWindow && !navigation.hasSubpage() ? View.GONE : View.VISIBLE);
        footer.root.setVisibility(navigation.hasSubpage() && minimalWindow ? View.GONE : View.VISIBLE);
        if (navigation.hasSubpage() && minimalWindow)
            menu = HubOverlayPlacement.anchor(menu.x, menu.y, menu.width, safe.height, safe);
        boolean floating = HubPanelLayout.FLOAT.equals(HubPanelLayout.mode(activity));
        chrome.dragMark.setVisibility(floating ? View.VISIBLE : View.GONE);
        chrome.handleArea.setContentDescription(floating ? "拖动自由浮动面板" : "控制面板");
        chrome.handleArea.setOnTouchListener(floating ? this::handleDrag : null);
        int verticalPadding = dp(shortPanel && !compact ? 2 : minimalWindow ? 4 : 6);
        int topPadding = dp(shortPanel && !compact ? 2 : 4);
        if (panel.getPaddingBottom() != verticalPadding || panel.getPaddingTop() != topPadding)
            panel.setPadding(dp(12), topPadding, dp(12), verticalPadding);
        // Keep the user's preferred position. A temporary IME/rotation clamp
        // must not permanently move the floating control button.
        boolean remoteControls = callbacks.remoteDesktop() && !pictureInPicture && !adjustingViewport
                && panel.getVisibility() != View.VISIBLE;
        HubOverlayPlacement.Box bar = quickBar == null ? null
                : quickBar.layout(safe, remoteControls, keyboardVisible, floatingIme);
        if (bar != null) anchor = HubOverlayPlacement.avoid(anchor, safe, bar);
        place(entry, anchor);
        int viewportWidth = Math.min(dp(400), safe.width);
        viewportControls.measure(
                View.MeasureSpec.makeMeasureSpec(viewportWidth, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        HubOverlayPlacement.Box viewportBounds =
                HubOverlayPlacement.anchor(
                        anchor.x,
                        anchor.y,
                        viewportWidth,
                        viewportControls.getMeasuredHeight(),
                        safe);
        place(viewportControls, viewportBounds);
        place(panel, menu);
        int mouseBottom = bar == null ? safe.y + safe.height : quickBar.mouseBottom(safe, bar);
        floatingMouse.layout(safe, remoteControls, anchor, bar, mouseBottom, floatingIme);
    }

    public void setPictureInPicture(boolean active) {
        pictureInPicture = active;
        if (active) floatingMouse.hide();
        if (active) collapse();
        else if (panel.getVisibility() != View.VISIBLE && !adjustingViewport)
            entry.setVisibility(View.VISIBLE);
        syncViewportVisibility();
        refreshLayout();
    }

    private Context dialogContext() {
        return HubStreamUi.context(activity);
    }

    private void positionTextDialog(AlertDialog dialog, EditText text) {
        if (!dialog.isShowing()
                || dialog.getWindow() == null
                || parent.getWidth() <= 0
                || parent.getHeight() <= 0) return;
        measureWindow(parent.getRootWindowInsets(), false);
        int top = usableFrame.top;
        int usableHeight = usableFrame.height() - dp(24);
        int width = Math.max(1, Math.min(dp(640), usableFrame.width() - dp(24)));
        int editorHeight =
                Math.max(
                        dp(48),
                        Math.min(
                                dp(parent.getWidth() > parent.getHeight() ? 88 : 120),
                                usableHeight - dp(176)));
        int editorMinimum = Math.min(dp(72), editorHeight);
        if (text.getMinHeight() != editorMinimum) text.setMinHeight(editorMinimum);
        if (text.getMaxHeight() != editorHeight) text.setMaxHeight(editorHeight);
        // Floating IMEs may report zero bottom inset. Keep actions at the top,
        // rather than centering the dialog behind the keyboard's floating area.
        WindowManager.LayoutParams layout = dialog.getWindow().getAttributes();
        int gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        if (layout.width != width
                || layout.height != WindowManager.LayoutParams.WRAP_CONTENT
                || layout.gravity != gravity
                || layout.y != top + dp(12)) {
            layout.width = width;
            layout.height = WindowManager.LayoutParams.WRAP_CONTENT;
            layout.gravity = gravity;
            layout.y = top + dp(12);
            dialog.getWindow().setAttributes(layout);
        }
    }

    void showTextDialog() {
        if (textDialog != null && textDialog.isShowing()) return;
        collapse();
        Context context = dialogContext();
        EditText text = new EditText(context);
        text.setHint("在这里输入中文或粘贴文本，然后发送到电脑当前光标位置");
        text.setInputType(
                InputType.TYPE_CLASS_TEXT
                        | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                        | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        text.setTextSize(16);
        text.setTextColor(TEXT);
        text.setHintTextColor(MUTED);
        text.setMinLines(2);
        text.setMaxLines(4);
        text.setGravity(Gravity.TOP);
        text.setPadding(dp(18), dp(12), dp(18), dp(12));
        text.setHorizontallyScrolling(false);
        text.setVerticalScrollBarEnabled(true);
        text.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        text.setText(textDraft);
        text.setSelection(text.length());
        LinearLayout form = column();
        form.setPadding(dp(18), dp(4), dp(18), dp(16));
        LinearLayout actions = new LinearLayout(context);
        Button cancel = action("取消", () -> {}, false);
        Button hideKeyboard =
                action(
                        "收起键盘",
                        () ->
                                ((InputMethodManager)
                                                activity.getSystemService(
                                                        Context.INPUT_METHOD_SERVICE))
                                        .hideSoftInputFromWindow(text.getWindowToken(), 0),
                        false);
        hideKeyboard.setContentDescription("收起当前文字输入键盘");
        Button send = action("发送", () -> {}, true);
        for (Button button : new Button[] {cancel, hideKeyboard, send}) {
            LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, dp(48), 1);
            if (actions.getChildCount() > 0) size.leftMargin = dp(8);
            actions.addView(button, size);
        }
        form.addView(actions, new LinearLayout.LayoutParams(-1, dp(48)));
        LinearLayout.LayoutParams editorSize = new LinearLayout.LayoutParams(-1, -2);
        editorSize.topMargin = dp(12);
        form.addView(text, editorSize);
        AlertDialog dialog =
                HubStreamUi.dialog(activity).setTitle("发送文字到电脑").setView(form).create();
        final ViewTreeObserver.OnGlobalLayoutListener layoutText =
                () -> positionTextDialog(dialog, text);
        final android.os.IBinder[] inputWindow = new android.os.IBinder[1];
        textDialog = dialog;
        dialog.setOnShowListener(
                ignored -> {
                    inputWindow[0] = text.getWindowToken();
                    cancel.setOnClickListener(view -> dialog.dismiss());
                    send.setEnabled(text.length() > 0);
                    send.setOnClickListener(
                            view -> {
                                callbacks.sendText(text.getText().toString());
                                text.setText("");
                                textDraft = "";
                                dialog.dismiss();
                            });
                    text.addTextChangedListener(
                            new TextWatcher() {
                                @Override
                                public void beforeTextChanged(
                                        CharSequence s, int start, int count, int after) {}

                                @Override
                                public void onTextChanged(
                                        CharSequence s, int start, int before, int count) {
                                    send.setEnabled(s.length() > 0);
                                }

                                @Override
                                public void afterTextChanged(Editable s) {}
                            });
                    text.requestFocus();
                    if (dialog.getWindow() != null)
                        dialog.getWindow()
                                .setSoftInputMode(
                                        WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
                                                | WindowManager.LayoutParams
                                                        .SOFT_INPUT_ADJUST_RESIZE);
                    positionTextDialog(dialog, text);
                    if (dialog.getWindow() != null)
                        dialog.getWindow()
                                .getDecorView()
                                .getViewTreeObserver()
                                .addOnGlobalLayoutListener(layoutText);
                    text.postDelayed(
                            () -> {
                                if (dialog.isShowing())
                                    ((InputMethodManager)
                                                    activity.getSystemService(
                                                            Context.INPUT_METHOD_SERVICE))
                                            .showSoftInput(text, InputMethodManager.SHOW_IMPLICIT);
                            },
                            100);
                });
        dialog.setOnDismissListener(
                ignored -> {
                    if (dialog.getWindow() != null
                            && dialog.getWindow().getDecorView().getViewTreeObserver().isAlive())
                        dialog.getWindow()
                                .getDecorView()
                                .getViewTreeObserver()
                                .removeOnGlobalLayoutListener(layoutText);
                    textDraft = text.getText().toString();
                    InputMethodManager keyboard =
                            (InputMethodManager)
                                    activity.getSystemService(Context.INPUT_METHOD_SERVICE);
                    if (inputWindow[0] != null) keyboard.hideSoftInputFromWindow(inputWindow[0], 0);
                    // A floating IME can transfer to the streaming window as the dialog
                    // closes, without changing the visible frame used by Android layouts.
                    callbacks.hideKeyboard();
                    if (textDialog == dialog) textDialog = null;
                });
        dialog.show();
    }

    private void confirmDisconnect() {
        if (disconnectDialog != null && disconnectDialog.isShowing()) return;
        AlertDialog dialog =
                HubStreamUi.dialog(activity)
                        .setTitle(RtStreamSession.TABLET.equals(RtStreamSession.mode(activity.getIntent()))
                                ? "断开无线副屏？" : "断开远程连接？")
                        .setMessage("结束本次串流并返回设备页。")
                        .setNegativeButton("取消", null)
                        .setPositiveButton(
                                "断开",
                                (ignored, which) -> {
                                    collapse();
                                    callbacks.disconnect();
                                })
                        .create();
        disconnectDialog = dialog;
        dialog.setOnDismissListener(
                ignored -> {
                    if (disconnectDialog == dialog) disconnectDialog = null;
                });
        dialog.show();
        // The platform alert theme can render muted gray text over a gray
        // surface on some tablet skins. Apply an explicit high-contrast theme.
        int titleId = activity.getResources().getIdentifier("alertTitle", "id", "android");
        TextView title = titleId == 0 ? null : dialog.findViewById(titleId);
        TextView message = dialog.findViewById(android.R.id.message);
        if (title != null) {
            title.setTextColor(TEXT);
            title.setTypeface(null, Typeface.BOLD);
        }
        if (message != null) message.setTextColor(TEXT);
        Button cancel = dialog.getButton(AlertDialog.BUTTON_NEGATIVE);
        Button disconnect = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        if (cancel != null) {
            cancel.setTextColor(ACCENT);
            cancel.setMinHeight(dp(48));
        }
        if (disconnect != null) {
            disconnect.setTextColor(DANGER);
            disconnect.setMinHeight(dp(48));
        }
    }

    public void dispose() {
        entry.removeCallbacks(fadeEntry);
        disposed = true;
        floatingMouse.dispose();
        if (quickBar != null) quickBar.dispose();
        navigation.closeSubpage(false);
        HubStreamFrost.unregister(activity);
        panelGlass.clearSample();
        viewportGlass.clearSample();
        viewportControls.setVisibility(View.GONE);
        if (parent.getViewTreeObserver().isAlive())
            parent.getViewTreeObserver().removeOnGlobalLayoutListener(layoutListener);
        if (textDialog != null) textDialog.dismiss();
        if (disconnectDialog != null) disconnectDialog.dismiss();
        if (shortcutEditor != null) shortcutEditor.dismiss();
        clearModifiers();
        textDraft = "";
    }

    int dp(int value) {
        return HubUiKit.dp(activity, value);
    }

    private GradientDrawable shape(int fill, int stroke, int radius) {
        return HubUiKit.outlined(activity, fill, stroke, radius);
    }

    RippleDrawable buttonBackground(int fill, int border) {
        return buttonBackground(fill, border, 10);
    }

    RippleDrawable buttonBackground(int fill, int border, int radius) {
        return new RippleDrawable(
                ColorStateList.valueOf(HubStreamUi.ripple(activity)),
                shape(fill, border, radius),
                shape(-1, 0, radius));
    }
}
