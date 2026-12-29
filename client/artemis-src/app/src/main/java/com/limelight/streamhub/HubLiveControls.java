package com.limelight.streamhub;

import android.app.Activity;
import android.view.View;
import android.widget.RadioGroup;
import android.widget.Toast;
import org.json.JSONObject;
import org.json.JSONArray;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Session controls use the existing pin and current lease; all I/O stays off the UI thread. */
public final class HubLiveControls implements AutoCloseable {
    public interface ResolutionChange {
        void apply(int width, int height, int fps);
    }

    private final Activity activity;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private volatile HubControlClient control;
    private volatile boolean busy;
    private volatile boolean closed;

    public HubLiveControls(Activity activity) {
        this.activity = activity;
    }

    private boolean alive() {
        return !activity.isFinishing() && !activity.isDestroyed();
    }

    private static String privacyStatus(JSONObject result) {
        return result.optString("message").replace("远控隐私保护", "InPalm 隐私保护")
                .replace("远控串流出画", "远程桌面显示画面");
    }

    private void privacy(HubStreamPage page, Boolean enabled) {
        if (busy || closed || !alive()) {
            page.message("操作正在进行，请稍后重试。");
            return;
        }
        busy = true;
        worker.execute(
                () -> {
                    HubControlClient client = null;
                    try {
                        HubStore store = new HubStore(activity);
                        client =
                                new HubControlClient(
                                        activity.getIntent()
                                                .getStringExtra(com.limelight.Game.EXTRA_HOST),
                                        store.invitation());
                        control = client;
                        JSONObject info = client.probeInfo();
                        store.rememberHostPolicy(info);
                        JSONObject caps = info.optJSONObject("capabilities");
                        if (caps == null || !caps.optBoolean("remotePrivacy"))
                            throw new java.io.IOException("请更新电脑端后使用 InPalm 隐私保护。");
                        boolean managed = caps.optBoolean("hostManagedPolicy");
                        if (managed && Boolean.TRUE.equals(enabled))
                            throw new java.io.IOException("请在电脑设置中配置 InPalm 隐私保护。");
                        JSONObject body =
                                new JSONObject()
                                        .put("mode", "remote")
                                        .put(
                                                "leaseId",
                                                activity.getIntent().getStringExtra("HubLeaseId"))
                                        .put("clientId", store.clientId());
                        if (enabled != null) body.put("enabled", enabled);
                        JSONObject result = client.request("session/privacy", body);
                        activity.runOnUiThread(
                                () -> {
                                    busy = false;
                                    if (!alive() || !page.active()) return;
                                    if (enabled != null) {
                                        Toast.makeText(
                                                        activity,
                                                        privacyStatus(result),
                                                        Toast.LENGTH_LONG)
                                                .show();
                                        showPrivacy(page);
                                    } else {
                                        boolean current =
                                                result.optBoolean(managed ? "active" : "enabled");
                                        page.clear();
                                        String status = managed ? privacyStatus(result) : "";
                                        page.message(status.isEmpty()
                                                ? current ? "当前已开启" : "当前已关闭"
                                                : status);
                                        String detail =
                                                managed
                                                        ? "InPalm 隐私保护由电脑管理。本次可临时恢复电脑画面，下次连接仍遵循电脑设置。"
                                                        : "开启后会尝试遮挡电脑桌面，手机或平板可继续操作。";
                                        page.message(detail + "\n\n无法遮挡 Windows 锁屏。在电脑物理键盘按 Ctrl+Alt+F12 可恢复画面。");
                                        if (!managed || current) {
                                            String action =
                                                    managed
                                                            ? "本次恢复屏幕"
                                                            : current ? "关闭 InPalm 隐私保护" : "开启 InPalm 隐私保护";
                                            page.action(
                                                    action,
                                                    () ->
                                                            page.confirm(
                                                                    action + "？",
                                                                    detail,
                                                                    action,
                                                                    true,
                                                                    () ->
                                                                            privacy(
                                                                                    page,
                                                                                    !managed
                                                                                            && !current)));
                                        }
                                    }
                                });
                    } catch (Exception error) {
                        activity.runOnUiThread(
                                () -> {
                                    busy = false;
                                    if (alive() && page.active()) {
                                        page.clear();
                                        page.message("未完成：" + error.getMessage());
                                        page.action("重试查询", () -> showPrivacy(page));
                                    }
                                });
                    } finally {
                        if (client != null) client.cancel();
                        control = null;
                    }
                });
    }

    public void showLockSettings(HubStreamPage page) {
        page.add(
                HubLoginSettings.view(
                        activity,
                        true,
                        () ->
                                page.confirm(
                                        "立即锁定电脑？",
                                        "电脑将进入 Windows 锁屏；可以从本菜单打开键盘或设置自动填写密码。",
                                        "锁屏",
                                        true,
                                        () -> desktop("lock", null, null)),
                        page));
        if ("legacy".equals(new HubStore(activity).hostPolicyMode()))
            page.action(
                    "应用退出设置",
                    () -> {
                        if ("legacy".equals(new HubStore(activity).hostPolicyMode()))
                            desktop(
                                    "configure",
                                    activity.getSharedPreferences(
                                                    "streamhub_controls",
                                                    android.content.Context.MODE_PRIVATE)
                                            .getBoolean("lock_on_exit", false),
                                    null);
                    });
    }

    private void desktop(String action, Boolean enabled, Runnable saved) {
        if (busy || closed || !alive()) return;
        busy = true;
        worker.execute(
                () -> {
                    HubControlClient client = null;
                    try {
                        HubStore store = new HubStore(activity);
                        client =
                                new HubControlClient(
                                        activity.getIntent()
                                                .getStringExtra(com.limelight.Game.EXTRA_HOST),
                                        store.invitation());
                        control = client;
                        JSONObject info = client.probeInfo();
                        store.rememberHostPolicy(info);
                        JSONObject caps = info.optJSONObject("capabilities");
                        if (caps == null || !caps.optBoolean("remoteDesktopLock"))
                            throw new java.io.IOException("请更新电脑端后使用锁屏功能。");
                        if (caps.optBoolean("hostManagedPolicy") && "configure".equals(action))
                            throw new java.io.IOException("退出锁屏策略由电脑设置统一管理。");
                        JSONObject body =
                                new JSONObject()
                                        .put(
                                                "leaseId",
                                                activity.getIntent().getStringExtra("HubLeaseId"))
                                        .put("clientId", store.clientId())
                                        .put("action", action);
                        if (enabled != null) body.put("enabled", enabled);
                        JSONObject result = client.request("session/desktop", body);
                        activity.runOnUiThread(
                                () -> {
                                    if (alive()) {
                                        if (saved != null) saved.run();
                                        Toast.makeText(
                                                        activity,
                                                        result.optString("message"),
                                                        Toast.LENGTH_LONG)
                                                .show();
                                    }
                                });
                    } catch (Exception error) {
                        activity.runOnUiThread(
                                () -> {
                                    if (alive())
                                        Toast.makeText(
                                                        activity,
                                                        "未完成：" + error.getMessage(),
                                                        Toast.LENGTH_LONG)
                                                .show();
                                });
                    } finally {
                        if (client != null) client.cancel();
                        control = null;
                        busy = false;
                    }
                });
    }

    public void showPrivacy(HubStreamPage page) {
        page.clear();
        page.message("正在读取 InPalm 隐私保护状态…");
        privacy(page, null);
    }

    public void showResolution(
            HubStreamPage page,
            int width,
            int height,
            int fps,
            int nativeWidth,
            int nativeHeight,
            String supportedModes,
            ResolutionChange callback) {
        List<int[]> available = new ArrayList<>();
        if (supportedModes != null)
            try {
                JSONArray modes = new JSONArray(supportedModes);
                for (int i = 0; i < Math.min(128, modes.length()); i++) {
                    JSONObject mode = modes.optJSONObject(i);
                    if (mode != null)
                        available.add(
                                new int[] {
                                    mode.optInt("width"),
                                    mode.optInt("height"),
                                    mode.optInt("refreshRate")
                                });
                }
            } catch (Exception ignored) {
            }
        List<int[]> choices =
                supportedModes == null
                        ? HubStreamResolution.choices(nativeWidth, nativeHeight)
                        : HubStreamResolution.supportedChoices(available);
        boolean wireless = supportedModes != null
                && HubTransportPolicy.wireless(activity.getIntent().getStringExtra("HubRouteType"));
        if (choices.isEmpty()) {
            page.message("电脑未提供可切换的副屏模式，请更新电脑端后重新连接。");
            if (!wireless) return;
        }
        int currentCap = wireless ? activity.getIntent().getIntExtra("HubTabletFpsLimit", 60) : fps;
        int[] limit = {currentCap};
        page.message("当前 " + width + " × " + height + " · 请求 " + fps + " FPS");
        if (wireless) {
            page.message("无线副屏帧率上限");
            RadioGroup rates = HubStreamPage.choiceList(page.getContext(), new String[]{"60 FPS", "90 FPS"},
                    currentCap == 90 ? 1 : 0, index -> limit[0] = index == 1 ? 90 : 60);
            rates.setOrientation(RadioGroup.HORIZONTAL);
            for (int i = 0; i < rates.getChildCount(); i++)
                rates.getChildAt(i).setLayoutParams(new RadioGroup.LayoutParams(0, -2, 1f));
            page.add(rates);
        }
        // Prioritize actual driver modes for this panel; other aspect ratios stay available.
        if (supportedModes != null)
            choices.sort(java.util.Comparator.comparingInt((int[] size) -> size[0] == width && size[1] == height
                    ? 0 : HubStreamResolution.matchesPanel(size[0], size[1], nativeWidth, nativeHeight) ? 1
                    : HubStreamResolution.nearPanel(size[0], size[1], nativeWidth, nativeHeight) ? 2 : 3)
                    .thenComparingDouble(size -> Math.abs(Math.log(((double)size[0] * nativeHeight)
                            / ((double)size[1] * nativeWidth))))
                    .thenComparingInt(size -> Math.abs(Math.max(size[0], size[1]) - 1920)));
        String[] labels = new String[choices.size()];
        final int[] selected = {-1};
        boolean anyMatch = false;
        int primaryCount = 0;
        for (int i = 0; i < choices.size(); i++) {
            int[] size = choices.get(i);
            boolean current = size[0] == width && size[1] == height;
            boolean matches = supportedModes != null
                    && HubStreamResolution.matchesPanel(size[0], size[1], nativeWidth, nativeHeight);
            boolean near = supportedModes != null
                    && HubStreamResolution.nearPanel(size[0], size[1], nativeWidth, nativeHeight);
            anyMatch |= near;
            if (current || near) primaryCount++;
            labels[i] = size[0] + " × " + size[1] + (current ? " · 当前" : "")
                    + (matches ? " · 匹配" : near ? " · 接近" : "");
            if (current) selected[0] = i;
        }
        if (supportedModes != null && !choices.isEmpty() && !anyMatch)
            page.message("电脑没有提供匹配本机比例的尺寸，画面边缘会留黑。");
        RadioGroup sizes = HubStreamPage.choiceList(page.getContext(), labels, selected[0], which -> selected[0] = which);
        page.add(sizes);
        int visible = Math.max(3, primaryCount);
        if (supportedModes != null && labels.length > visible) {
            for (int i = visible; i < labels.length; i++) sizes.getChildAt(i).setVisibility(View.GONE);
            page.action("其他分辨率", button -> {
                for (int i = visible; i < labels.length; i++) sizes.getChildAt(i).setVisibility(View.VISIBLE);
                button.setVisibility(View.GONE);
            });
        }
        page.action(
                "立即应用",
                () -> {
                    int[] size = selected[0] < 0 ? new int[]{width, height} : choices.get(selected[0]);
                    if (size[0] == width && size[1] == height && limit[0] == currentCap) return;
                    int newLimit = limit[0];
                    page.confirm(
                            wireless ? "应用副屏设置？" : "应用新分辨率？",
                            size[0] + " × " + size[1] + (wireless
                                    ? " · 上限 " + newLimit + " FPS\n出画后记住设置，实际帧率见诊断。"
                                    : supportedModes == null
                                    ? "\n画面会短暂中断并自动恢复；原有电脑绑定和连接通道保留。"
                                    : "\n画面会短暂中断。新尺寸出画后记住，下次连接这台电脑时使用。"),
                            "应用并重连",
                            false,
                            () -> callback.apply(size[0], size[1], newLimit));
                });
    }

    @Override
    public void close() {
        closed = true;
        HubControlClient client = control;
        if (client != null) client.cancel();
        worker.shutdownNow();
    }
}
