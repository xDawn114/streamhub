package com.limelight.streamhub;

import android.content.Context;
import android.content.SharedPreferences;

/** Only advisory overlays are muted. Connection failures and diagnostics stay active. */
public final class HubStreamWarnings {
    private final SharedPreferences prefs;
    private boolean muted;
    private int lastMask;
    private long visibleUntil;
    public HubStreamWarnings(Context context) { prefs=context.getSharedPreferences("streamhub_controls",Context.MODE_PRIVATE); }
    public boolean visible(boolean network,boolean load) {
        return networkVisible(network) || loadVisible(load);
    }
    public boolean networkVisible(boolean active) { return !muted && active && prefs.getBoolean("warning_network",true); }
    public boolean loadVisible(boolean active) { return !muted && active && prefs.getBoolean("warning_load",true); }
    public void dismissForSession() { muted=true; }
    public int activeMask(boolean network,boolean load) {
        return (network&&prefs.getBoolean("warning_network",true)?1:0)|(load&&prefs.getBoolean("warning_load",true)?2:0);
    }
    public boolean bannerVisible(int mask,long now) {
        if(mask!=lastMask){lastMask=mask;visibleUntil=now+6000;}
        return !muted&&mask!=0&&now<visibleUntil;
    }
    public long remaining(long now){return Math.max(1,visibleUntil-now);}
    public android.view.View inline(Context source, Runnable changed) {
        Context context = HubStreamUi.context(source);
        android.widget.LinearLayout content = new android.widget.LinearLayout(context);
        content.setOrientation(android.widget.LinearLayout.VERTICAL);
        addToggle(content, "网络拥塞提示", prefs.getBoolean("warning_network", true), value -> {
            prefs.edit().putBoolean("warning_network", value).apply(); changed.run();
        });
        addToggle(content, "解码与渲染负载提示", prefs.getBoolean("warning_load", true), value -> {
            prefs.edit().putBoolean("warning_load", value).apply(); changed.run();
        });
        addToggle(content, "本次不再提示", muted, value -> { muted = value; changed.run(); });
        return content;
    }

    private static void addToggle(android.widget.LinearLayout list, String label, boolean selected,
                                  java.util.function.Consumer<Boolean> changed) {
        HubSwitch toggle = new HubSwitch(list.getContext());
        toggle.setText(label);
        toggle.setTextColor(HubStreamUi.TEXT);
        toggle.setMinimumHeight(HubMotion.dp(list.getContext(), 48));
        toggle.setChecked(selected);
        toggle.setOnCheckedChangeListener((view, value) -> changed.accept(value));
        list.addView(toggle, new android.widget.LinearLayout.LayoutParams(-1, -2));
    }
}
