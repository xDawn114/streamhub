package com.limelight.streamhub;

import android.app.Activity;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.limelight.binding.input.KeyboardTranslator;

/** Builds the fixed controls around the scrollable toolbar pages. */
final class HubToolbarChrome {
    private static final int TEXT = HubStreamUi.TEXT;
    private static final int BORDER = HubStreamUi.BORDER;
    private static final int DANGER = HubStreamUi.DANGER;

    private final Activity activity;
    private final RtInputToolbar toolbar;
    private final RtInputToolbar.Callbacks callbacks;
    final FrameLayout handleArea;
    final View dragMark;
    final TextView sessionTitle;
    final Button backButton;
    final LinearLayout quickActions;
    final ImageButton disconnect;
    final Button diagnosticsQuick, audioQuick, watchQuick;
    final HubControlGlyph diagnosticGlyph = new HubControlGlyph("diagnostics", TEXT);
    final HubTabStrip tabRow;
    final Button[] tabs = new Button[3];

    HubToolbarChrome(Activity activity, RtInputToolbar toolbar, RtInputToolbar.Callbacks callbacks,
            LinearLayout panel, Runnable confirmDisconnect) {
        this.activity = activity;
        this.toolbar = toolbar;
        this.callbacks = callbacks;
        handleArea = new FrameLayout(activity);
        dragMark = new View(activity);
        dragMark.setBackground(HubUiKit.outlined(activity, BORDER, BORDER, 2));
        handleArea.addView(
                dragMark,
                new FrameLayout.LayoutParams(
                        dp(30), dp(4), Gravity.TOP | Gravity.CENTER_HORIZONTAL));
        sessionTitle = toolbar.text("远程电脑", 15, TEXT);
        sessionTitle.setTypeface(null, Typeface.BOLD);
        sessionTitle.setSingleLine(true);
        sessionTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        sessionTitle.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        FrameLayout.LayoutParams titleSize = new FrameLayout.LayoutParams(-1, -1, Gravity.START);
        titleSize.setMarginEnd(dp(56));
        handleArea.addView(sessionTitle, titleSize);
        backButton = toolbar.action("‹ 返回", toolbar::backFromSubpage, false);
        backButton.setBackground(toolbar.buttonBackground(0, 0));
        backButton.setPadding(0, 0, 0, 0);
        backButton.setVisibility(View.GONE);
        handleArea.addView(backButton, new FrameLayout.LayoutParams(dp(78), -1, Gravity.START));
        ImageButton close = toolbar.iconAction("collapse", 18, TEXT, "收起控制面板", toolbar::collapse);
        close.setBackground(toolbar.buttonBackground(0, 0));
        handleArea.addView(close, new FrameLayout.LayoutParams(dp(44), -1, Gravity.END));
        panel.addView(handleArea, new LinearLayout.LayoutParams(-1, dp(44)));

        quickActions = new LinearLayout(activity);
        quickActions.setGravity(Gravity.CENTER_VERTICAL);
        diagnosticsQuick = toolbar.action("诊断",
                () -> toolbar.openSubpage("串流诊断", callbacks::showDiagnostics), false);
        diagnosticGlyph.setBounds(0, 0, dp(20), dp(20));
        diagnosticsQuick.setCompoundDrawablesRelative(diagnosticGlyph, null, null, null);
        diagnosticsQuick.setCompoundDrawablePadding(dp(8));
        diagnosticsQuick.setTooltipText("查看串流诊断");
        quickAction(
                quickActions,
                "旋转",
                "rotate",
                () -> {
                    toolbar.collapse();
                    callbacks.rotateScreen();
                });
        audioQuick =
                quickAction(
                        quickActions,
                        "声音",
                        "audio",
                        () -> {
                             if (callbacks.audioAvailable()) {
                                 callbacks.toggleAudio();
                                 toolbar.refreshQuickState();
                             } else {
                                 toolbar.openSubpage("音频输出", callbacks::showAudioSettings);
                             }
                        });
        if (!callbacks.audioAvailable())
            audioQuick.setContentDescription("本次声音仅在电脑输出；可在音频输出设置中选择下次输出设备");
        watchQuick =
                quickAction(
                        quickActions,
                        "仅观看",
                        "watch",
                        () -> {
                            callbacks.toggleViewOnly();
                            toolbar.refreshQuickState();
                        });
        disconnect = toolbar.iconAction("exit", 22, DANGER, "断开当前电脑连接并返回设备页", confirmDisconnect);
        disconnect.setTooltipText("断开连接");
        disconnect.setBackground(toolbar.buttonBackground(0xff39282b, 0xff70464c));
        LinearLayout.LayoutParams exit = new LinearLayout.LayoutParams(dp(48), dp(48));
        exit.setMarginStart(dp(16));
        quickActions.addView(disconnect, exit);
        panel.addView(quickActions, new LinearLayout.LayoutParams(-1, -2));

        tabRow = new HubTabStrip(activity, HubStreamUi.PRIMARY, true);
        tabRow.setPadding(dp(4), dp(3), dp(4), dp(3));
        tabRow.setBackground(HubUiKit.outlined(activity, 0xff2a2a2c, BORDER, 28));
        HubUiKit.lift(tabRow, 2);
        String[] labels = {"操控", "快捷", "协同与画面"};
        for (int i = 0; i < labels.length; i++) {
            final int index = i;
            Button tab = toolbar.action(labels[i], () -> toolbar.selectTab(index), false);
            tabs[i] = tab;
            tab.setContentDescription(labels[i] + "，电脑控制选项");
            tab.setPadding(dp(2), dp(4), dp(2), dp(4));
            tabRow.addView(tab, new LinearLayout.LayoutParams(0, -2, i == 2 ? 1.4f : 1f));
        }
        panel.addView(tabRow, new LinearLayout.LayoutParams(-1, -2));
    }

    void positionDisconnect(LinearLayout footer, boolean compact) {
        LinearLayout target = compact ? footer : quickActions;
        if (disconnect.getParent() == target) return;
        ((LinearLayout) disconnect.getParent()).removeView(disconnect);
        target.addView(disconnect);
    }

    Footer attachFooter(LinearLayout panel, Runnable toggleKeyboard) {
        LinearLayout footer;
        Button keyboardEntry, windowsQuick, desktopQuick;
        View footerDivider;
        footer = new LinearLayout(activity);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout fixed = new LinearLayout(activity);
        keyboardEntry = toolbar.action("键盘", toggleKeyboard, false);
        windowsQuick =
                toolbar.action(
                        "窗口",
                        () ->
                                callbacks.sendKeys(
                                        new short[] {
                                            KeyboardTranslator.VK_LWIN, KeyboardTranslator.VK_TAB
                                        }),
                        false);
        desktopQuick =
                toolbar.action(
                        "桌面",
                        () ->
                                callbacks.sendKeys(
                                        new short[] {
                                            KeyboardTranslator.VK_LWIN, KeyboardTranslator.VK_D
                                        }),
                        false);
        toolbar.withIcon(windowsQuick, "windows");
        toolbar.withIcon(desktopQuick, "screen");
        toolbar.withIcon(keyboardEntry, "keyboard");
        for (Button action : new Button[] {windowsQuick, desktopQuick, keyboardEntry}) {
            action.setBackground(toolbar.buttonBackground(0, 0));
            toolbar.addRowControl(fixed, action, 0, -2, 1);
        }
        footer.addView(fixed, new LinearLayout.LayoutParams(0, -2, 1));
        footerDivider = new View(activity);
        footerDivider.setBackgroundColor(BORDER);
        LinearLayout.LayoutParams dividerSize = new LinearLayout.LayoutParams(-1, dp(1));
        dividerSize.bottomMargin = dp(5);
        panel.addView(footerDivider, dividerSize);
        panel.addView(footer, new LinearLayout.LayoutParams(-1, -2));
        return new Footer(footer, footerDivider, windowsQuick, desktopQuick, keyboardEntry);
    }

    static final class Footer {
        final LinearLayout root;
        final View divider;
        final Button windows, desktop, keyboard;

        Footer(LinearLayout footer, View divider, Button windows, Button desktop, Button keyboard) {
            this.root = footer;
            this.divider = divider;
            this.windows = windows;
            this.desktop = desktop;
            this.keyboard = keyboard;
        }
    }

    private int dp(int value) {
        return HubUiKit.dp(activity, value);
    }

    private Button quickAction(LinearLayout row, String label, String glyph, Runnable callback) {
        HubControlGlyph icon = new HubControlGlyph(glyph, TEXT);
        Button button = toolbar.action(label, callback, false);
        button.setTextSize(12);
        button.setIncludeFontPadding(false);
        button.setPadding(dp(2), dp(2), dp(2), dp(2));
        icon.setBounds(0, 0, dp(20), dp(20));
        button.setCompoundDrawables(null, icon, null, null);
        button.setCompoundDrawablePadding(dp(2));
        button.setBackground(toolbar.buttonBackground(0, 0, 22));
        row.addView(button, new LinearLayout.LayoutParams(0, -2, 1));
        return button;
    }
}
