package com.limelight.streamhub;

import android.app.Activity;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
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
    final HorizontalScrollView quickActions;
    final Button diagnosticsQuick, audioQuick, watchQuick;
    final HubControlGlyph diagnosticGlyph = new HubControlGlyph("diagnostics", TEXT);
    final HubTabStrip tabRow;
    final Button[] tabs = new Button[3];

    HubToolbarChrome(Activity activity, RtInputToolbar toolbar, RtInputToolbar.Callbacks callbacks,
            LinearLayout panel) {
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

        quickActions = new HorizontalScrollView(activity);
        quickActions.setFillViewport(true);
        LinearLayout quickRow = new LinearLayout(activity);
        quickActions.addView(quickRow);
        diagnosticsQuick =
                quickAction(
                        quickRow,
                        "诊断",
                        diagnosticGlyph,
                        () -> toolbar.openSubpage("串流诊断", callbacks::showDiagnostics));
        diagnosticsQuick.setTooltipText("查看串流诊断");
        quickAction(
                quickRow,
                "旋转",
                "rotate",
                () -> {
                    toolbar.collapse();
                    callbacks.rotateScreen();
                });
        audioQuick =
                quickAction(
                        quickRow,
                        "声音",
                        "audio",
                        () -> {
                            callbacks.toggleAudio();
                            toolbar.refreshQuickState();
                        });
        audioQuick.setEnabled(callbacks.audioAvailable());
        if (!callbacks.audioAvailable())
            audioQuick.setContentDescription("本次声音仅在电脑输出；可在音频输出设置中选择下次输出设备");
        watchQuick =
                quickAction(
                        quickRow,
                        "仅观看",
                        "watch",
                        () -> {
                            callbacks.toggleViewOnly();
                            toolbar.refreshQuickState();
                        });
        Button pipQuick =
                quickAction(
                        quickRow,
                        "小窗",
                        "pip",
                        () -> {
                            toolbar.collapse();
                            callbacks.enterPip();
                        });
        pipQuick.setEnabled(callbacks.pipAvailable());
        quickAction(
                quickRow,
                "全屏",
                "fullscreen",
                () -> {
                    callbacks.toggleFullscreen();
                    toolbar.refreshLayout();
                });
        panel.addView(quickActions, new LinearLayout.LayoutParams(-1, -2));

        tabRow = new HubTabStrip(activity, HubStreamUi.selection(activity), true);
        tabRow.setPadding(dp(3), dp(2), dp(3), dp(2));
        tabRow.setBackground(HubUiKit.outlined(activity, 0x342A3B50, 0, 22));
        String[] labels = {"快捷键", "输入", "画面"};
        for (int i = 0; i < labels.length; i++) {
            final int index = i;
            Button tab = toolbar.action(labels[i], () -> toolbar.selectTab(index), false);
            tabs[i] = tab;
            tab.setContentDescription(labels[i] + "，电脑控制选项");
            tab.setMinHeight(dp(44));
            tabRow.addView(tab, new LinearLayout.LayoutParams(0, -2, 1));
        }
        panel.addView(tabRow);
    }

    Footer attachFooter(LinearLayout panel, Runnable toggleKeyboard, Runnable disconnect, int gap) {
        LinearLayout footer;
        Button keyboardEntry, windowsQuick, desktopQuick;
        ImageButton quickDisconnect;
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
        for (Button action : new Button[] {windowsQuick, desktopQuick, keyboardEntry}) {
            toolbar.addRowControl(fixed, action, 0, -2, 1);
        }
        footer.addView(fixed, new LinearLayout.LayoutParams(0, -2, 1));
        quickDisconnect = toolbar.iconAction("exit", 20, DANGER, "断开当前电脑连接并返回设备页", disconnect);
        quickDisconnect.setTooltipText("断开连接");
        quickDisconnect.setBackground(toolbar.buttonBackground(0xff392936, 0xff745462));
        LinearLayout.LayoutParams disconnectSize = new LinearLayout.LayoutParams(dp(48), dp(48));
        disconnectSize.setMarginStart(dp(gap));
        footer.addView(quickDisconnect, disconnectSize);
        footerDivider = new View(activity);
        footerDivider.setBackgroundColor(BORDER);
        LinearLayout.LayoutParams dividerSize = new LinearLayout.LayoutParams(-1, dp(1));
        dividerSize.bottomMargin = dp(5);
        panel.addView(footerDivider, dividerSize);
        panel.addView(footer, new LinearLayout.LayoutParams(-1, -2));
        return new Footer(footer, footerDivider, windowsQuick, desktopQuick, keyboardEntry, quickDisconnect);
    }

    static final class Footer {
        final LinearLayout root;
        final View divider;
        final Button windows, desktop, keyboard;
        final ImageButton disconnect;

        Footer(LinearLayout footer, View divider, Button windows, Button desktop, Button keyboard,
                ImageButton disconnect) {
            this.root = footer;
            this.divider = divider;
            this.windows = windows;
            this.desktop = desktop;
            this.keyboard = keyboard;
            this.disconnect = disconnect;
        }
    }

    private int dp(int value) {
        return HubUiKit.dp(activity, value);
    }

    private Button quickAction(LinearLayout row, String label, String glyph, Runnable callback) {
        return quickAction(
                row,
                label,
                new HubControlGlyph(glyph, "exit".equals(glyph) ? DANGER : TEXT),
                callback);
    }

    private Button quickAction(
            LinearLayout row, String label, HubControlGlyph icon, Runnable callback) {
        Button button = toolbar.action(label, callback, false);
        button.setTextSize(12);
        button.setPadding(dp(3), dp(4), dp(3), dp(4));
        icon.setBounds(0, 0, dp(17), dp(17));
        button.setCompoundDrawables(null, icon, null, null);
        button.setCompoundDrawablePadding(dp(2));
        button.setBackground(toolbar.buttonBackground(0, 0, 22));
        int width = Math.max(dp(48), (int) Math.ceil(button.getTextSize() * 3) + dp(6));
        int height = Math.max(dp(44), Math.round(button.getTextSize() * 1.35f) + dp(27));
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(width, height, 1);
        row.addView(button, size);
        return button;
    }
}
