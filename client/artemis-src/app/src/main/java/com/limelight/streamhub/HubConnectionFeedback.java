package com.limelight.streamhub;

import com.limelight.streamhub.networking.HubNetworkProviderSession;
import com.limelight.nvstream.jni.MoonBridge;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import org.json.JSONObject;

/** One connection attempt. UI and diagnostics use local labels, never response bodies or endpoints. */
final class HubConnectionFeedback {
    static final String CONFIRMATION_TIMEOUT =
            "等待电脑确认超时。请在电脑重新生成短码，校验码一致后点「允许绑定」。";
    private static final String PAUSED = "电脑已暂停接受连接，请在电脑顶栏点「恢复接受连接」。";
    private static final String CLONED = "副屏处于复制模式，请在电脑显示设置中断开虚拟屏后重试。";
    private static final String ACTIVE = "电脑有未结束的串流，请先在原设备断开，再重试。";
    private static final String ENDING = "电脑正在结束上次连接，请稍后重试。";
    private static final String BUSY = "串流引擎仍被占用，未确认有设备正在使用。请稍后重试；若持续占用，在电脑端断开后重连。";

    enum Step {
        PROBE("验证绑定", "请核对已绑定电脑和连接通道。"),
        USB_REFRESH("获取 USB 地址", "请开启 USB 网络共享并在电脑端确认 USB 地址。"),
        USB_RECHECK("重新验证 USB", "请检查数据线和 USB 网络共享。"),
        TUNNEL("建立异地通道", "请打开“账号与连接”，检查登录状态并允许 VPN 连接。"),
        REMOTE("验证异地地址", "请确认两端已加入同一账号网络。"),
        RETRY("刷新异地地址", "请在电脑端开启异地连接后重试。"),
        PREVIOUS("检查上次会话", "未收到上次连接的结束确认。网络恢复后，请在原设备重新连接。"),
        DRAIN("等待电脑释放串流", ENDING),
        OCCUPIED("检查电脑占用", ACTIVE),
        ENGINE_BUSY("检查串流引擎", BUSY),
        SCREEN("读取屏幕参数", "请检查所选分辨率和屏幕方向。"),
        RECOVERY("核对电脑上的原会话", "请在电脑端检查原会话状态，确认后手动连接。"),
        SUBMIT("提交连接请求", "请先在电脑端确认是否已收到请求，再重试。"),
        WAIT("等待电脑准备结果", "请打开电脑端查看连接状态后重试。"),
        QUEUED("等待电脑处理请求", "请等电脑端当前任务完成后重试。"),
        CHECKING("检查电脑会话", "请在电脑端检查顶栏连接状态和「设备权限」。"),
        DISPLAY("配置副屏分辨率和方向", "请检查电脑的虚拟显示驱动和副屏设置。"),
        ENGINE("启动主屏串流", "请在电脑端查看远程桌面状态，检查串流引擎。"),
        CAPTURE("等待画面采集就绪", "请在电脑端确认桌面可用并检查画面采集状态。"),
        NEGOTIATE("确认画面参数", "请检查两端支持的分辨率和刷新率。"),
        MEDIA("核对媒体身份", "请在电脑端检查设备授权和配对记录。"),
        HTTPS("读取串流服务状态", "请在电脑端检查串流服务是否就绪。"),
        PAIR("建立加密配对", "请检查电脑端的配对状态后重试。"),
        APPS("读取串流模式", "请在电脑端检查所选串流组件。"),
        LAUNCH("启动视频连接", "请返回首页重新连接。");

        final String title, action;
        final String id = name().toLowerCase(Locale.ROOT).replace('_', '-');
        Step(String title, String action) { this.title = title; this.action = action; }
    }

    static final class Issue extends IOException {
        private Issue(String message) { super(message); }
    }

    private final Consumer<String> progress;
    private final List<String> misses = new ArrayList<>();
    private String route = "";
    private Step step = Step.PROBE;
    private long lanStarted, lanMissNanos = -1;
    private boolean probingLan;

    HubConnectionFeedback(Consumer<String> progress) { this.progress = progress; }

    static String bindingReply(String response) {
        switch (response) {
            case "请先在电脑端生成六位短码，再通过地址绑定。":
                return "当前没有可用短码，请在电脑端「绑定设备」生成新短码。";
            case "短码已失效，请在电脑端重新生成。":
                return "短码已失效，请在电脑端「绑定设备」重新生成。";
            case "短码不正确或已失效，请核对电脑显示。":
                return "短码不正确或已失效，请核对电脑上当前的 6 位短码。";
            case "电脑正在确认另一台设备，请先处理或重新生成短码。":
                return "请先在电脑上处理另一台设备的绑定请求。";
            case "设备确认无效，请重新绑定。":
            case "设备确认已结束或过期，请重新生成短码。":
                return "本次确认已失效，请在电脑重新生成短码。";
            case "短码绑定仅用于同一局域网，请使用电脑端设备绑定码。":
                return "短码绑定需要同一局域网，请连接同一网络或开启 USB 网络共享。";
            case "操作过于频繁，请稍后重试。":
                return "操作过于频繁，请稍后重试。";
            default:
                return "绑定未完成，请在电脑端「绑定设备」查看状态。";
        }
    }

    static String confirmationFailure(String state) {
        if ("expired".equals(state)) return CONFIRMATION_TIMEOUT;
        if ("rejected".equals(state)) return "电脑已拒绝绑定。如需重试，请在电脑重新生成短码。";
        return "未收到有效的确认结果，请在电脑端「绑定设备」查看状态。";
    }

    static String computerStatus(JSONObject info, boolean receiverEnabled) {
        if (Boolean.TRUE.equals(info.opt("connectionsPaused"))) return PAUSED;
        JSONObject remote = info.optJSONObject("remote"), tablet = info.optJSONObject("tablet");
        Step blocking = blocker(remote);
        if (blocking == null) blocking = blocker(tablet);
        if (blocking != null) return blocking.action;
        if (tablet != null && Boolean.TRUE.equals(tablet.opt("tabletDisplayCloned")))
            return "副屏处于复制模式。先点「用作副屏」，仍失败再到电脑的「显示设置」切换为「扩展」。";
        if (tablet != null && Boolean.TRUE.equals(tablet.opt("desktopCleanupPending")))
            return "电脑正在回收副屏，请稍后重试。";
        // The tablet engine starts on demand. An idle tablet is not evidence of a driver failure.
        if (remote != null && Boolean.FALSE.equals(remote.opt("healthy")))
            return "电脑在线，远控串流引擎尚未就绪。请查看电脑端顶栏状态。";
        String status = remote != null && Boolean.TRUE.equals(remote.opt("healthy"))
                ? "电脑在线，远程桌面已就绪。" : "电脑在线。";
        JSONObject capabilities = info.optJSONObject("capabilities");
        if (!receiverEnabled && capabilities != null && Boolean.TRUE.equals(capabilities.opt("receiverRequests")))
            return status + "\n如需从电脑发起副屏，请在本机「设置 → 副屏」开启「接收电脑副屏请求」。";
        return status;
    }

    private static Step blocker(JSONObject engine) {
        if (engine == null) return null;
        if (engine.optBoolean("backendReleasePending")) return Step.DRAIN;
        if (engine.optBoolean("streaming")) return Step.OCCUPIED;
        return engine.optBoolean("backendBusy") ? Step.ENGINE_BUSY : null;
    }

    void requireAvailable(JSONObject engine) throws Issue {
        Step blocking = blocker(engine);
        if (blocking == null) return;
        step = blocking;
        throw issue(step.action);
    }

    void begin(String link) {
        misses.clear();
        probingLan = false;
        lanMissNanos = -1;
        route = link;
        step = Step.PROBE;
    }

    void start(Step next) {
        step = next;
        if (next == Step.TUNNEL || next == Step.RETRY) route = "remote";
        if (next == Step.USB_REFRESH || next == Step.USB_RECHECK) route = "usb";
        progress.accept("正在" + next.title + "…");
    }

    void probing(String path, boolean verified) {
        route = path;
        probingLan = step == Step.PROBE && "lan".equals(path);
        if (probingLan) lanStarted = System.nanoTime();
        String action = step == Step.USB_REFRESH ? "获取 USB 地址" : "验证已绑定电脑";
        String prefix = misses.isEmpty() ? "正在通过" : "正在改用";
        progress.accept(prefix + (verified ? "最近验证的" : "") + HubTransportProbe.label(path) + action + "…");
    }

    void selected(String path) {
        route = path;
        step = Step.PREVIOUS;
        progress.accept("已选择 " + HubTransportProbe.label(path) + "，正在检查会话状态…");
    }

    static Step hostStep(String stage) {
        switch (stage) {
            case "queued": return Step.QUEUED;
            case "checking": return Step.CHECKING;
            case "display": return Step.DISPLAY;
            case "engine": return Step.ENGINE;
            case "capture": return Step.CAPTURE;
            case "negotiate": return Step.NEGOTIATE;
            default: return Step.WAIT;
        }
    }

    void hostProgress(String stage, long elapsedMs) {
        boolean cleanup = "cleanup".equals(stage);
        Step current = hostStep(stage);
        if (current != Step.WAIT) step = current;
        String elapsed = elapsedMs < 0 || elapsedMs > 240000 ? "" : " · 本阶段 " + elapsedMs / 1000 + " 秒";
        progress.accept((cleanup ? "电脑正在回收本次连接" : "正在" + step.title) + "…" + elapsed);
    }

    static boolean tabletModeRejected(String response) {
        return response.startsWith("显示驱动未接受副屏分辨率和方向（")
                || response.startsWith("副屏显示模式切换未完成（")
                || response.equals("Windows 返回的副屏模式与协商结果不一致，连接已停止，请重试。")
                || response.equals("副屏原生模式与请求不一致，连接已停止。");
    }

    Issue hostFailure(String response, String lastStage) {
        Step last = hostStep(lastStage);
        if (last != Step.WAIT) step = last;
        if (tabletModeRejected(response)) return issue("电脑未能应用副屏尺寸，请重新连接并使用自动中档。");
        if (response.startsWith("Windows 未接受单目标副屏拓扑（") || response.startsWith("Windows 未能应用单目标副屏拓扑（"))
            return issue("Windows 未能切换副屏布局。右键电脑桌面 → 显示设置，确认实体屏是主屏，虚拟屏使用「扩展」。");
        switch (response) {
            case "原远控会话已结束，请重新连接。":
            case "会话已取消，请重新连接。":
                return issue("原会话已失效，请返回首页重新连接。");
            case "正在确认上次远控会话已结束，请重试结束请求后再连接。":
            case "上次远控会话正在回收，请先确认结束。":
                return issue(ENDING);
            case "串流尚未结束，未更改编码设置，请稍后重新连接。":
                return issue(BUSY);
            case "已有设备正在连接或串流，请先结束当前会话。":
                return issue("已有设备正在连接或串流，请先在原设备取消连接或断开。");
            case "电脑正在串流，请先断开当前会话再切换模式。":
            case "副屏正在使用，请先断开当前会话。":
                return issue("电脑已有串流，请在电脑端断开当前会话后重试。");
            case "电脑已暂停接受连接，请在电脑顶栏恢复后重试。":
                return issue(PAUSED);
            case "副屏引擎未在 90 秒内就绪，请在电脑端检查显示驱动。":
                return issue("副屏串流引擎启动超时，请在电脑端检查虚拟显示驱动。");
            case "主屏引擎未在 90 秒内就绪，请在电脑端检查串流状态。":
                return issue("主屏串流引擎启动超时，请在电脑端点「查看原因」。");
            case "电脑后台尚未就绪，请在电脑端打开InPalm检查。":
                return issue("电脑后台服务尚未就绪，请打开电脑端 InPalm 检查服务状态。");
            case CLONED:
                return issue("副屏处于复制模式。右键电脑桌面 → 显示设置，选中虚拟屏所在的复制组，改为「扩展这些显示器」并保留更改，再重试。");
            case "副屏或主屏在切换时发生变化，请检查显示设置后重试。":
            case "显示设备在操作期间发生变化，请刷新后重试。":
            case "操作后实体主屏或原活动显示器的完整模式发生变化，请检查系统显示设置。":
            case "操作后原活动显示路径发生变化，请检查显示设置。":
            case "虚拟副屏尚未切换到独立显示源，请稍后重试。":
                return issue("电脑的显示布局正在变化。等屏幕稳定后再点「用作副屏」。");
            case "未检测到 MTT 虚拟副屏，请先安装或修复显示驱动。":
                return issue("电脑未检测到虚拟副屏。请打开新版电脑端安装包，勾选「安装副屏驱动」，点「更新 / 修复」，按提示安装或修复虚拟显示驱动。");
            case "发现多块虚拟屏，请先只保留一块副屏。":
                return issue("电脑检测到多块 MTT 虚拟屏。请在虚拟显示驱动设置中只保留一块，勿禁用实体显卡。");
            case "虚拟显示驱动未提供可用显示模式，请修复安装。":
            case "虚拟显示驱动未提供可用于串流的副屏模式，请检查显示驱动设置。":
                return issue("副屏没有可用的显示模式，请在电脑端检查虚拟显示驱动设置。");
            case "副屏显示助手未能完成配置，请确认电脑已登录、实体屏已打开，且虚拟屏处于扩展布局。":
                return issue("请登录电脑、打开实体屏，并将虚拟屏设为扩展显示。");
            case "副屏未返回实际显示模式，请重试。":
                return issue("电脑没有返回副屏显示模式，请在电脑端检查虚拟显示驱动。");
            case "此设备未获该功能或会话的授权，请在电脑设置检查。":
                return issue("当前操作未获授权，请在电脑端「设备权限」核对本机权限。");
            default:
                return issue("电脑准备失败。" + step.action);
        }
    }

    private static String pathId(String route) {
        return "usb".equals(route) || "lan".equals(route) || "remote".equals(route) ? route : "auto";
    }

    String failurePhase() {
        return "failed-" + pathId(route) + "-" + step.id;
    }

    static String sessionHint(JSONObject record) {
        JSONObject phases = record.optJSONObject("phases");
        if (phases != null && phases.optLong("previous-stop-timeout", -1) >= 0)
            return stopTimeout(phases.optLong("previous-stop-remote", -1) >= 0
                    || phases.optLong("previous-stop-tablet", -1) >= 0, phases.optLong("previous-stop-quit", -1) >= 0);
        String failure = failureHint(phases);
        if (failure != null) return failure;

        // A first frame is a milestone, not proof that the session ended normally.
        JSONObject end = record.optJSONObject("termination");
        String trace = record.optString("traceId", "");
        if (end == null || trace.isEmpty() || !trace.equals(end.optString("traceId"))
                || !(end.opt("code") instanceof Number) || end.optInt("code") == 0) return null;
        int code = end.optInt("code");
        if (code == MoonBridge.ML_ERROR_PROTECTED_CONTENT)
            return "电脑报告了受保护的内容，请关闭受保护的播放窗口后重试。";
        JSONObject media = record.optJSONObject("mediaEventsMs");
        if (code == MoonBridge.ML_ERROR_FRAME_CONVERSION)
            return "电脑端视频编码失败，请降低分辨率或关闭 HDR 后重试。";
        if (media != null && media.optLong("decoder-config-failed", -1) >= 0) {
            if (end.optInt("heartbeatFailures") > 0)
                return "解码器启动失败，连接检查也未通过。请先检查网络，再降低分辨率重试。";
            return "解码器启动失败。请降低分辨率或切换解码方式后重试。";
        }
        if (end.optInt("heartbeatFailures") > 0)
            return "中断前电脑未正常回应连接检查。请确认两端联网，网络恢复后重新连接。";
        if (code == MoonBridge.ML_ERROR_NO_VIDEO_TRAFFIC)
            return "已连上电脑，但没有收到视频数据。请检查两端网络和电脑端网络访问设置。";
        if (code == MoonBridge.ML_ERROR_NO_VIDEO_FRAME)
            return "没有收到完整视频帧。请切换稳定网络，或降低画质后重试。";
        if (phases != null && phases.optLong("first-frame", -1) >= 0) {
            if (HubSessionLease.transportInterrupted(code)) {
                boolean remote = "remote".equals(end.optString("route"));
                long age = end.optLong("heartbeatAgeMs", -1);
                return (age >= 0 && age < 3000 ? "中断前电脑仍有回应，" : "")
                        + (remote ? "异地串流中断。请确认移动数据或 Wi-Fi 可用，再重连。"
                                  : "串流中断。请检查连接通道后重试。");
            }
            return "画面显示后串流中断。请检查电脑端串流状态后重试。";
        }
        if (media != null && media.optLong("first-video-packet", -1) >= 0)
            return "已收到视频，但首帧未显示。请检查电脑端串流状态后重试。";
        return "首帧显示前串流中断。请先检查连接，再重试。";
    }

    static String stopTimeout(boolean waitingForHost, boolean quittingTablet) {
        if (waitingForHost) return "上次串流还在等待电脑确认结束，请在网络恢复后重连。";
        if (quittingTablet) return "上次串流的副屏视频尚未关闭，请稍后重试。";
        return "本机还在停止上次串流，请稍后重试。若持续卡住，请重新打开 InPalm。";
    }

    static String failureHint(JSONObject phases) {
        if (phases == null || phases.optLong("first-frame", -1) >= 0) return null;
        // Phases are elapsed times. JSONObject iteration order does not indicate the last failure.
        long latest = -1;
        String lastKey = null;
        Step lastStage = null;
        String lastPath = null;
        for (java.util.Iterator<String> it = phases.keys(); it.hasNext(); ) {
            String key = it.next();
            if (!key.startsWith("failed-")) continue;
            long time = phases.optLong(key, -1);
            if (time < 0 || time < latest || (time == latest && key.compareTo(lastKey) >= 0)) continue;
            String[] parts = key.split("-", 3);
            if (parts.length != 3) continue;
            String path = parts[1];
            if (!path.equals(pathId(path))) continue;
            for (Step stage : Step.values()) {
                if (!stage.id.equals(parts[2])) continue;
                latest = time;
                lastKey = key;
                lastStage = stage;
                lastPath = path;
                break;
            }
        }
        return lastStage == null ? null
                : HubTransportProbe.label(lastPath) + " · " + lastStage.title + "\n" + lastStage.action;
    }

    private String line(String reason) {
        return HubTransportProbe.label(route) + " · " + step.title + "：" + reason;
    }

    void missed(String safeReason) {
        if (probingLan) {
            lanMissNanos = Math.max(0, lanMissNanos) + (System.nanoTime() - lanStarted);
            probingLan = false;
        }
        misses.add(line(safeReason));
    }

    long lanWaitMs() {
        return lanMissNanos < 0 ? -1 : java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(lanMissNanos);
    }

    String noAddress() {
        String reason = "usb".equals(route) ? "未找到 USB 地址，请开启 USB 网络共享并检查数据线。"
                : "remote".equals(route) ? "未找到异地地址，请在电脑端开启异地连接并确认账号网络。"
                : "没有可用地址，请核对通道设置并更新电脑地址。";
        missed(reason);
        return reason;
    }

    Issue issue(String safeReason) {
        String previous = misses.isEmpty() ? "" : "\n此前尝试：\n" + String.join("\n", misses);
        return new Issue(line(safeReason) + previous);
    }

    Issue failure(Exception error) {
        if (error instanceof Issue) return (Issue) error;
        if (error instanceof HubTransportProbe.Failure && !misses.isEmpty()) return issueFromLastProbe();
        HubTransportProbe.Evidence evidence = new HubTransportProbe.Evidence(error);
        if (step == Step.RECOVERY && evidence.status == 409 && !evidence.identity)
            return issue("电脑未确认原会话仍有效，已停止自动恢复。请返回首页手动连接。");
        if ((step == Step.PREVIOUS || step == Step.DRAIN) && !evidence.identity && !evidence.denied) {
            if (evidence.status == 409) return issue("电脑尚未确认上次会话已释放，请稍后在原设备重试。");
            if (evidence.status == 503 || evidence.status == 504)
                return issue("电脑已响应，但未确认串流引擎已关闭。请稍后重试；仍失败时在电脑端断开。");
            if (evidence.network)
                return issue("核对上次连接时网络中断或超时。请等网络恢复后重连，未提交新连接。");
            if (evidence.status == 0 && "上次连接尚未结束，请稍后重试。".equals(error.getMessage()))
                return issue("本机仍有连接正在运行或退出，请等它结束后重试。");
            if (evidence.status == 0 && "电脑未确认本次会话已结束，请重试。".equals(error.getMessage()))
                return issue("电脑返回的结束确认与上次连接不符，请检查两端版本后重试。");
        }
        if (evidence.denied || evidence.identity || evidence.status >= 400)
            return issue(evidence.explanation(route));
        if (step == Step.TUNNEL) {
            // HubActivity supplies untyped IOExceptions. Match only known local messages.
            if (("内置连接暂不可用：" + HubNetworkProviderSession.REGION_MISMATCH).equals(error.getMessage()))
                return issue(HubNetworkProviderSession.REGION_MISMATCH);
            if ("请在“账号与连接”登录账号，再连接电脑。".equals(error.getMessage()))
                return issue("账号尚未登录，请在“账号与连接”完成登录。");
            if ("未允许安全连接；本地热点无法直连时，请到“连接”页面完成异地网络授权。".equals(error.getMessage()))
                return issue("尚未允许 VPN 连接，请在“账号与连接”完成授权。");
            if ("读取连接账号状态超时，请重试。".equals(error.getMessage()))
                return issue("读取账号状态超时，请在“账号与连接”刷新登录状态后重试。");
            if ("异地连接启动超时，请重试。".equals(error.getMessage()))
                return issue("异地连接启动超时，请在“账号与连接”检查 VPN 状态后重试。");
        }
        if (step == Step.SUBMIT && evidence.network) return issue("未收到提交确认，未重复提交。" + step.action);
        if (evidence.timeout) return issue("等待超时。" + step.action);
        if (evidence.network) return issue(evidence.explanation(route));
        return issue("未完成。" + step.action);
    }

    private Issue issueFromLastProbe() {
        int last = misses.size() - 1;
        return new Issue(misses.get(last) + (last == 0 ? "" : "\n此前尝试：\n" + String.join("\n", misses.subList(0, last))));
    }
}
