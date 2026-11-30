package com.limelight.streamhub;

import android.app.Activity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.ToggleButton;
import com.limelight.binding.input.KeyboardTranslator;
import com.limelight.nvstream.input.MouseButtonPacket;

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
        final Button directTouch, trackpadTouch;

        Input(Button directTouch, Button trackpadTouch) {
            this.directTouch = directTouch;
            this.trackpadTouch = trackpadTouch;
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
        toolbar.sectionHeading(input, "触控模式");
        HubToolbarGrid modes = toolbar.grid(input, 128, 2, 0);
        Button directTouch =
                toolbar.action(
                        "屏幕触控",
                        () -> {
                            callbacks.setTrackpadMode(false);
                            toolbar.refreshQuickState();
                        },
                        false);
        Button trackpadTouch =
                toolbar.action(
                        "鼠标指针",
                        () -> {
                            callbacks.setTrackpadMode(true);
                            toolbar.refreshQuickState();
                        },
                        false);
        modes.addView(directTouch);
        modes.addView(trackpadTouch);
        toolbar.sectionHeading(input, "文字与键盘");
        LinearLayout keyboards = new LinearLayout(activity);
        toolbar.addRowControl(
                keyboards, toolbar.action("中文输入", toolbar::showTextDialog, false), 0, -2, 1);
        toolbar.addRowControl(
                keyboards,
                toolbar.action(
                        "完整键盘",
                        () -> {
                            toolbar.collapse();
                            callbacks.showFullKeyboard();
                        },
                        false),
                0,
                -2,
                1);
        toolbar.addWide(input, keyboards);
        toolbar.sectionHeading(input, "常用按键");
        HubToolbarGrid plainKeys = toolbar.grid(input, 64, 4, 0);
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

        toolbar.sectionHeading(input, "虚拟鼠标");
        HubToolbarGrid mouseButtons = toolbar.grid(input, 96, 3, 0);
        mouseButtons.addView(
                toolbar.action(
                        "左键",
                        () -> callbacks.sendMouseButton(MouseButtonPacket.BUTTON_LEFT),
                        false));
        mouseButtons.addView(
                toolbar.action(
                        "右键",
                        () -> callbacks.sendMouseButton(MouseButtonPacket.BUTTON_RIGHT),
                        false));
        mouseButtons.addView(
                toolbar.action(
                        "中键",
                        () -> callbacks.sendMouseButton(MouseButtonPacket.BUTTON_MIDDLE),
                        false));
        mouseButtons.addView(
                toolbar.action("滚轮上", () -> callbacks.sendMouseScroll((byte) 1), false));
        mouseButtons.addView(
                toolbar.action("滚轮下", () -> callbacks.sendMouseScroll((byte) -1), false));
        LinearLayout inputHelp = toolbar.controlGroup(input);
        toolbar.addInline(
                inputHelp, "触控与鼠标模式", () -> callbacks.mouseModes(toolbar::refreshQuickState));
        toolbar.addInline(
                inputHelp,
                "手势说明",
                () ->
                        HubStreamPage.note(
                                activity,
                                "单指移动：移动鼠标\n单指点按：左键\n长按后移动：拖动窗口或文件\n双指点按：右键\n双指上下滑动：滚轮\n三指点按：打开屏幕键盘"));
        toolbar.addHint(input, "双指上下滑动滚动页面；长按后移动可拖动；双指点按可使用右键。", 6);
        toolbar.sectionHeading(input, "剪贴板");
        HubToolbarGrid clipboard = toolbar.grid(input, 128, 2, 0);
        clipboard.addView(
                toolbar.action(
                        "发送剪贴板到电脑",
                        () -> {
                            toolbar.collapse();
                            callbacks.sendClipboard();
                        },
                        false));
        clipboard.addView(
                toolbar.action(
                        "获取电脑剪贴板",
                        () -> {
                            toolbar.collapse();
                            callbacks.fetchClipboard();
                        },
                        false));
        return new Input(directTouch, trackpadTouch);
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
        toolbar.sectionHeading(shortcuts, "自定义组合");
        toolbar.addHint(shortcuts, "选中修饰键，再点下方按键；发送后自动释放。", 0);
        HubToolbarGrid modifierGrid = toolbar.grid(shortcuts, 56, 4, 10);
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
        HubToolbarGrid customKeys = toolbar.grid(shortcuts, 56, 4, 8);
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
        toolbar.addWide(shortcuts, toolbar.action("清除修饰键", toolbar::clearModifiers, false), 8);
        return importedShortcuts;
    }

    Display display(LinearLayout settings) {
        TextView sessionDetail = toolbar.text("", 13, MUTED);
        toolbar.addWide(settings, sessionDetail);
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
            toolbar.addSubpage(display, "本机隐私屏", callbacks::showPrivacySettings);
        toolbar.sectionHeading(settings, "性能与声音");
        LinearLayout performance = toolbar.controlGroup(settings);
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
