package com.limelight.streamhub;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.function.Consumer;

/** Discovery only supplies the address. The short-code form still verifies the computer. */
final class HubNearbyPicker {
    private HubNearbyPicker() {}

    static AlertDialog show(Activity activity, HubLanDiscovery discovery,
            Consumer<HubLanDiscovery.Device> select, Consumer<AlertDialog> dismissed) {
        Handler main = new Handler(Looper.getMainLooper());
        LinearLayout panel = HubUiKit.column(activity);
        int inset = HubUiKit.dp(activity, 24);
        int gap = HubUiKit.dp(activity, 8);
        panel.setPadding(inset, gap, inset, gap);
        TextView status = HubUiKit.label(activity, "", 14, HubTheme.muted(activity), 4);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        panel.addView(status);
        LinearLayout choices = HubUiKit.column(activity);
        panel.addView(choices);
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(panel);
        AlertDialog dialog = HubStreamUi.hubDialog(activity)
                .setTitle("附近电脑").setView(scroll)
                .setNegativeButton("取消", null).setNeutralButton("重新查找", null).create();
        Runnable finish = () -> {
            if (choices.getChildCount() == 0) status.setText(discovery.summary());
            discovery.stop();
        };
        Runnable search = () -> {
            main.removeCallbacks(finish);
            choices.removeAllViews();
            status.setText("正在查找同一网络中的电脑…");
            main.postDelayed(finish, 10000);
            discovery.start((devices, message) -> {
                if (!dialog.isShowing()) return;
                choices.removeAllViews();
                status.setText(devices.isEmpty() ? "正在查找同一网络中的电脑…" : "选择电脑后，输入电脑上显示的短码。");
                for (HubLanDiscovery.Device device : devices) {
                    Button item = new Button(activity);
                    HubButtons.apply(item, false);
                    item.setText(device.name + "\n" + device.address);
                    item.setOnClickListener(v -> {
                        select.accept(device);
                        dialog.dismiss();
                    });
                    LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-1, -2);
                    size.topMargin = gap;
                    choices.addView(item, size);
                }
            });
        };
        dialog.setOnDismissListener(d -> {
            main.removeCallbacks(finish);
            discovery.stop();
            dismissed.accept(dialog);
        });
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> search.run());
        search.run();
        return dialog;
    }
}
