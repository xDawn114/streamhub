package com.limelight.streamhub;

import android.app.Activity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.ToggleButton;
import com.limelight.binding.input.KeyboardTranslator;

import static com.limelight.streamhub.HubStreamUi.*;

/** Builds the three tab bodies; the toolbar owns the panel lifecycle. */
final class HubToolbarPages {
    private final RtInputToolbar toolbar;
    private final Activity activity;
    private final RtInputToolbar.Callbacks callbacks;

    HubToolbarPages(RtInputToolbar toolbar, Activity activity, RtInputToolbar.Callbacks callbacks) {
        this.toolbar = toolbar;
        this.activity = activity;
        this.callbacks = callbacks;
    }

    static final class Input {
        final Button directTouch, trackpadTouch, gestureTouch;
        final Switch mouse;

        Input(Button directTouch, Button trackpadTouch, Button gestureTouch, Switch mouse) {
            this.directTouch = directTouch;
            this.trackpadTouch = trackpadTouch;
            this.gestureTouch = gestureTouch;
            this.mouse = mouse;
        }
    }

    static final class Display {
        final TextView sessionDetail;
        final Switch viewportSwitch;
        final Button resetView, statsButton;

        Display(
                TextView sessionDetail,
                Switch viewportSwitch,
                Button resetView,
                Button statsButton) {
            this.sessionDetail = sessionDetail;
            this.viewportSwitch = viewportSwitch;
            this.resetView = resetView;
            this.statsButton = statsButton;
        }
    }

    Input input(LinearLayout input) {
        boolean desktop = callbacks.remoteDesktop();
        boolean gestures = callbacks.gestureAvailable();
        HubToolbarGrid modes = toolbar.grid(input, 84, gestures ? 3 : 2, 8);
        Button direct = mode("屏幕触控", "screen", () -> callbacks.setTrackpadMode(false));
        Button gesture = gestures ? mode("手势触控", "gesture", callbacks::setGestureMode) : null;
        Button trackpad = mode("触控板", "trackpad", () -> callbacks.setTrackpadMode(true));
        modes.addView(direct);
        if (gesture != null) modes.addView(gesture);
        modes.addView(trackpad);
        Switch mouse = null;
        if (desktop) {
            mouse = new HubSwitch(activity, true);
            mouse.setText("悬浮鼠标");
            mouse.setTextColor(TEXT);
            mouse.setMinHeight(toolbar.dp(48));
            mouse.setChecked(toolbar.floatingMouseEnabled());
            mouse.setOnCheckedChangeListener((button, enabled) -> toolbar.setFloatingMouseEnabled(enabled));
            toolbar.addWide(input, mouse);
        }

        HubToolbarGrid keys = toolbar.grid(input, 120, 2, 8);
        keys.addView(toolbar.withIcon(toolbar.action("中文输入", toolbar::showTextDialog, false), "text"));
        keys.addView(toolbar.withIcon(toolbar.action("完整键盘", () -> {
            toolbar.collapse();
            callbacks.showFullKeyboard();
        }, false), "keyboard"));
        Button send = toolbar.playerAction("发送剪贴板", "clipboard", callbacks::sendClipboard);
        send.setContentDescription("发送剪贴板到电脑");
        keys.addView(send);
        Button receive = toolbar.playerAction("获取剪贴板", "receive", callbacks::fetchClipboard);
        receive.setContentDescription("获取电脑剪贴板");
        keys.addView(receive);

        LinearLayout help = toolbar.controlGroup(input);
        ((LinearLayout.LayoutParams) help.getLayoutParams()).topMargin = toolbar.dp(8);
        toolbar.addInline(help, "更多模式", () -> callbacks.mouseModes(toolbar::refreshQuickState));
        toolbar.addInline(help, "手势说明", () -> HubStreamPage.note(activity,
                (gestures ? "手势触控：点按左击，单指移动放大后的画面，双指捏合缩放、上下滑动滚列表。\n\n" : "")
                + "触控板：单指移动指针，长按拖动，双指点按右击、上下滑动滚动。\n\n"
                + (gestures ? "屏幕触控：单指上下滑动滚动，按住再移动拖拽，长按松开右击。桌面兼容模式支持双指滚动。"
                        : "屏幕触控：原生滑动由电脑应用处理。桌面兼容模式下，单指拖动、双指滚动。")
                + "\n\n三指点按打开键盘。"));
        return new Input(direct, trackpad, gesture, mouse);
    }

    private Button mode(String label, String glyph, Runnable select) {
        Button button = toolbar.action(label, () -> toolbar.changeMode(select), false);
        button.setCompoundDrawablesWithIntrinsicBounds(null, new HubControlGlyph(glyph, TEXT, toolbar.dp(22)), null, null);
        button.setCompoundDrawablePadding(toolbar.dp(4));
        button.setPadding(toolbar.dp(2), toolbar.dp(8), toolbar.dp(2), toolbar.dp(8));
        return button;
    }

    LinearLayout shortcuts(LinearLayout shortcuts, ToggleButton[] modifiers) {
        toolbar.sectionHeading(shortcuts, "常用组合");
        HubToolbarGrid combinations = toolbar.grid(shortcuts, 128, 2, 0);
        toolbar.shortcut(
                combinations,
                "切换窗口 · Alt+Tab",
                KeyboardTranslator.VK_LMENU,
                KeyboardTranslator.VK_TAB);
        toolbar.shortcut(
                combinations,
                "窗口列表 · Ctrl+Alt+Tab",
                KeyboardTranslator.VK_LCONTROL,
                KeyboardTranslator.VK_LMENU,
                KeyboardTranslator.VK_TAB);
        toolbar.shortcut(
                combinations,
                "任务视图 · Win+Tab",
                KeyboardTranslator.VK_LWIN,
                KeyboardTranslator.VK_TAB);
        toolbar.shortcut(
                combinations,
                "复制 · Ctrl+C",
                KeyboardTranslator.VK_LCONTROL,
                KeyboardTranslator.VK_C);
        toolbar.shortcut(
                combinations,
                "粘贴 · Ctrl+V",
                KeyboardTranslator.VK_LCONTROL,
                KeyboardTranslator.VK_V);
        toolbar.shortcut(
                combinations,
                "全选 · Ctrl+A",
                KeyboardTranslator.VK_LCONTROL,
                KeyboardTranslator.VK_A);
        toolbar.shortcut(combinations, "撤销 · Ctrl+Z", KeyboardTranslator.VK_LCONTROL, 'Z');
        toolbar.shortcut(
                combinations,
                "保存 · Ctrl+S",
                KeyboardTranslator.VK_LCONTROL,
                KeyboardTranslator.VK_S);
        toolbar.shortcut(
                combinations, "显示桌面 · Win+D", KeyboardTranslator.VK_LWIN, KeyboardTranslator.VK_D);
        toolbar.shortcut(
                combinations,
                "任务管理器",
                KeyboardTranslator.VK_LCONTROL,
                KeyboardTranslator.VK_LSHIFT,
                KeyboardTranslator.VK_ESCAPE);
        LinearLayout importedShortcuts = toolbar.column();
        shortcuts.addView(importedShortcuts);
        toolbar.sectionHeading(shortcuts, "常用按键");
        HubToolbarGrid plainKeys = toolbar.grid(shortcuts, 64, 4, 0);
        toolbar.plainKey(plainKeys, "Tab", KeyboardTranslator.VK_TAB);
        toolbar.plainKey(plainKeys, "回车", KeyboardTranslator.VK_RETURN);
        toolbar.plainKey(plainKeys, "退格", KeyboardTranslator.VK_BACK_SPACE);
        toolbar.plainKey(plainKeys, "Esc", KeyboardTranslator.VK_ESCAPE);
        toolbar.plainKey(plainKeys, "空格", KeyboardTranslator.VK_SPACE);
        toolbar.plainKey(plainKeys, "←", KeyboardTranslator.VK_LEFT);
        toolbar.plainKey(plainKeys, "↑", KeyboardTranslator.VK_UP);
        toolbar.plainKey(plainKeys, "↓", KeyboardTranslator.VK_DOWN);
        toolbar.plainKey(plainKeys, "→", KeyboardTranslator.VK_RIGHT);
        toolbar.plainKey(plainKeys, "Home", KeyboardTranslator.VK_HOME);
        toolbar.plainKey(plainKeys, "End", KeyboardTranslator.VK_END);
        toolbar.plainKey(plainKeys, "删除", 0x2E);

        LinearLayout custom = toolbar.column();
        toolbar.addInline(toolbar.controlGroup(shortcuts), "自定义组合", () -> custom);
        HubToolbarGrid modifierGrid = toolbar.grid(custom, 56, 4, 8);
        String[] modifierLabels = {"Ctrl", "Alt", "Shift", "Win"};
        for (int i = 0; i < modifierLabels.length; i++) {
            ToggleButton toggle = new ToggleButton(activity);
            toolbar.configureButton(toggle);
            toggle.setTextOff(modifierLabels[i]);
            toggle.setTextOn(modifierLabels[i]);
            toggle.setChecked(false);
            toggle.setContentDescription(modifierLabels[i] + " 组合键修饰符");
            toggle.setOnCheckedChangeListener(
                    (button, checked) -> {
                        button.setTextColor(checked ? TEXT : MUTED);
                        button.setBackground(
                                toolbar.buttonBackground(
                                        checked ? SELECTED : CARD, checked ? ACCENT : BORDER));
                    });
            toggle.setTextColor(MUTED);
            toggle.setBackground(toolbar.buttonBackground(CARD, BORDER));
            modifierGrid.addView(toggle);
            modifiers[i] = toggle;
        }
        HubToolbarGrid customKeys = toolbar.grid(custom, 56, 4, 8);
        toolbar.customKey(customKeys, "Tab", KeyboardTranslator.VK_TAB);
        toolbar.customKey(customKeys, "回车", KeyboardTranslator.VK_RETURN);
        toolbar.customKey(customKeys, "退格", KeyboardTranslator.VK_BACK_SPACE);
        toolbar.customKey(customKeys, "Esc", KeyboardTranslator.VK_ESCAPE);
        for (char letter : new char[] {'A', 'C', 'V', 'X', 'Z', 'S', 'F', 'R', 'D', 'L', 'T', 'W'})
            toolbar.customKey(customKeys, String.valueOf(letter), letter);
        toolbar.customKey(customKeys, "←", KeyboardTranslator.VK_LEFT);
        toolbar.customKey(customKeys, "↑", KeyboardTranslator.VK_UP);
        toolbar.customKey(customKeys, "↓", KeyboardTranslator.VK_DOWN);
        toolbar.customKey(customKeys, "→", KeyboardTranslator.VK_RIGHT);
        toolbar.customKey(customKeys, "F5", KeyboardTranslator.VK_F1 + 4);
        toolbar.customKey(customKeys, "F11", KeyboardTranslator.VK_F11);
        toolbar.addWide(custom, toolbar.action("清除修饰键", toolbar::clearModifiers, false), 8);
        return importedShortcuts;
    }

    private void transfer(HubToolbarGrid grid, String label, String action) {
        grid.addView(toolbar.playerAction(label, action, () -> callbacks.quickTransfer(action)));
    }

    Display display(LinearLayout settings, Button diagnostics) {
        if (callbacks.remoteDesktop()) {
            HubToolbarGrid files = toolbar.grid(settings, 120, 2, 8);
            transfer(files, "发图片", HubQuickBarModel.IMAGE);
            transfer(files, "上传文件", HubQuickBarModel.FILE);
            transfer(files, "保存到本机", HubQuickBarModel.QUICK_SAVE);
            transfer(files, "最近传输", HubQuickBarModel.RECENT);
        }
        HubToolbarGrid window = toolbar.grid(settings, 120, 2, 8);
        Button pip = toolbar.withIcon(toolbar.action("小窗", () -> {
            toolbar.collapse();
            callbacks.enterPip();
        }, false), "pip");
        pip.setEnabled(callbacks.pipAvailable());
        window.addView(pip);
        window.addView(toolbar.withIcon(toolbar.action("全屏", () -> {
            callbacks.toggleFullscreen();
            toolbar.refreshLayout();
        }, false), "fullscreen"));
        TextView sessionDetail = toolbar.text("", 13, MUTED);
        sessionDetail.setVisibility(View.GONE);
        toolbar.sectionHeading(settings, "当前画面");
        LinearLayout display = toolbar.controlGroup(settings);
        Switch viewportSwitch = new HubSwitch(activity, true);
        viewportSwitch.setText("调整视图（暂停触控）");
        viewportSwitch.setTextColor(TEXT);
        viewportSwitch.setTextSize(14);
        viewportSwitch.setMinHeight(toolbar.dp(48));
        viewportSwitch.setOnCheckedChangeListener(
                (view, enabled) -> {
                    if (!toolbar.updatingViewport() && enabled != callbacks.zoomEnabled()) {
                        toolbar.collapse();
                        callbacks.toggleZoom();
                        toolbar.setViewportState(callbacks.zoomEnabled(), callbacks.zoomScale());
                    }
                });
        viewportSwitch.setPadding(toolbar.dp(12), 0, toolbar.dp(12), 0);
        viewportSwitch.setContentDescription("调整视图，开启后暂停电脑触控");
        toolbar.addWide(display, viewportSwitch);
        Button resetView =
                toolbar.action(
                        "还原画面 · 100%",
                        () -> {
                            callbacks.resetZoom();
                            toolbar.setViewportState(
                                    callbacks.zoomEnabled(), callbacks.zoomScale());
                        },
                        false);
        toolbar.addControlRow(display, resetView, false);
        toolbar.addSubpage(display, "当前分辨率", callbacks::showResolutionSettings);
        if (callbacks.privacyAvailable())
            toolbar.addSubpage(display, "InPalm 隐私保护", callbacks::showPrivacySettings);
        toolbar.sectionHeading(settings, "性能与声音");
        LinearLayout performance = toolbar.controlGroup(settings);
        toolbar.addControlRow(performance, diagnostics, true);
        toolbar.addWide(performance, sessionDetail);
        Button statsButton = toolbar.action("显示性能信息", callbacks::toggleStats, false);
        toolbar.addControlRow(performance, statsButton, false);
        toolbar.addSubpage(performance, "音频输出", callbacks::showAudioSettings);
        toolbar.addInline(performance, "串流提示", callbacks::warningSettings);
        if (callbacks.privacyAvailable())
            toolbar.addSubpage(performance, "锁屏与退出", callbacks::showLockSettings);
        toolbar.addInline(
                performance,
                toolbar.panelLayoutLabel(),
                () -> HubPanelLayout.inline(activity, toolbar::refreshPanelLayoutChoice));
        toolbar.sectionHeading(settings, "下次连接");
        toolbar.addSubpage(
                toolbar.controlGroup(settings), "画质与编码设置", callbacks::showDisplaySettings);
        return new Display(sessionDetail, viewportSwitch, resetView, statsButton);
    }
}
