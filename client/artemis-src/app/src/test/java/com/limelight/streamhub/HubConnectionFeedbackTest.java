package com.limelight.streamhub;

import com.limelight.nvstream.http.HostHttpResponseException;
import com.limelight.streamhub.HubConnectionFeedback.Step;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.HashSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLHandshakeException;
import org.junit.Test;

import static org.junit.Assert.*;

public class HubConnectionFeedbackTest {
    private final List<String> messages = new ArrayList<>();
    private final HubConnectionFeedback feedback = new HubConnectionFeedback(messages::add);
    private static final String PRIVATE = "192.0.2.55 user@example.invalid token=secret";

    @Test public void cleanupFailuresDoNotMistakeReceiptLossForAnotherActiveUser() {
        feedback.selected("remote");
        String timeout = feedback.failure(new SocketTimeoutException(PRIVATE)).getMessage();
        assertTrue(timeout.contains("网络") && timeout.contains("未提交新连接"));
        for (int code : new int[]{409, 503, 504}) {
            String result = feedback.failure(new HubFileRetryPolicy.HttpFailure(code, PRIVATE)).getMessage();
            assertTrue(result.contains("确认"));
            assertFalse(result.contains("其他连接") || result.contains("secret"));
        }
        String denied = feedback.failure(new HubFileRetryPolicy.HttpFailure(403, PRIVATE)).getMessage();
        assertTrue(denied.contains("授权"));
        assertFalse(denied.contains("secret"));
        assertTrue(feedback.hostFailure("原远控会话已结束，请重新连接。", "checking").getMessage().contains("失效"));
    }

    @Test public void codeAndConfirmationFailuresKeepTheirOwnRecoverySteps() {
        String missing = HubConnectionFeedback.bindingReply("请先在电脑端生成六位短码，再通过地址绑定。");
        assertTrue(missing.contains("绑定设备"));
        assertFalse(missing.contains("地址") || missing.contains("过期"));
        String expired = HubConnectionFeedback.bindingReply("短码已失效，请在电脑端重新生成。");
        assertTrue(expired.contains("失效") && expired.contains("重新生成"));
        String ambiguous = HubConnectionFeedback.bindingReply("短码不正确或已失效，请核对电脑显示。");
        assertTrue(ambiguous.contains("不正确或已失效") && ambiguous.contains("核对"));
        String timeout = HubConnectionFeedback.confirmationFailure("expired");
        assertTrue(timeout.contains("确认超时") && timeout.contains("允许绑定"));
        assertFalse(timeout.contains("拒绝"));
        String rejected = HubConnectionFeedback.confirmationFailure("rejected");
        assertTrue(rejected.contains("拒绝"));
        assertFalse(rejected.contains("超时") || rejected.contains("允许绑定"));
        String unknown = HubConnectionFeedback.bindingReply("短码已失效，请在电脑端重新生成。" + PRIVATE)
                + HubConnectionFeedback.confirmationFailure("rejected" + PRIVATE);
        assertFalse(unknown.contains("失效") || unknown.contains("拒绝") || unknown.contains("secret"));
    }

    @Test public void bindingNetworkMissNeverAsksForManualAddressOrClaimsServiceFailure() {
        String miss = HubLocalBinding.connectionError(new SocketTimeoutException(PRIVATE), HubLocalBinding.Step.NEARBY).getMessage();
        assertTrue(miss.contains("已发现电脑") && miss.contains("连接超时") && miss.contains("USB 网络共享"));
        assertTrue(miss.contains("设置 → 网络") && !miss.contains("重新查找"));
        assertFalse(miss.contains("IPv4") || miss.contains("地址") || miss.contains("后台") || miss.contains("secret"));
        for (int code : new int[]{401, 403, 503}) {
            String message = HubLocalBinding.connectionError(new HubFileRetryPolicy.HttpFailure(code, PRIVATE), HubLocalBinding.Step.NEARBY).getMessage();
            assertTrue(message, message.contains(code == 503 ? "后台服务" : "设备权限"));
            assertFalse(message.contains("secret") || message.contains("短码"));
        }
    }

    @Test public void networkErrorsReflectTheActualBindingStep() {
        IOException timeout = new java.io.InterruptedIOException("timeout");
        String manual = HubLocalBinding.connectionError(timeout, HubLocalBinding.Step.MANUAL).getMessage();
        assertTrue(manual.contains("手动方式") && manual.contains("连接超时") && !manual.contains("已发现"));
        IOException route = new IOException(PRIVATE, new java.net.NoRouteToHostException(PRIVATE));
        String pending = HubLocalBinding.connectionError(route, HubLocalBinding.Step.CONFIRMING).getMessage();
        assertTrue(pending.contains("等待确认") && pending.contains("不可达") && !pending.contains("secret"));
        String approved = HubLocalBinding.connectionError(timeout, HubLocalBinding.Step.APPROVED).getMessage();
        assertTrue(approved.contains("已允许") && !approved.contains("已发现"));
        String generic = HubLocalBinding.connectionError(new java.net.ConnectException(PRIVATE), HubLocalBinding.Step.NEARBY).getMessage();
        assertTrue(generic.contains("未能建立连接") && !generic.contains("拒绝") && !generic.contains("secret"));
    }

    @Test public void onlyExplicitHostFailuresCallForDriverRepairOrEngineRecovery() {
        String driver = "未检测到 MTT 虚拟副屏，请先安装或修复显示驱动。";
        String failure = feedback.hostFailure(driver, "display").getMessage();
        assertTrue(failure.contains("安装或修复虚拟显示驱动"));
        assertTrue(failure.contains("安装副屏驱动") && failure.contains("更新 / 修复"));
        String multiple = "发现多块虚拟屏，请先只保留一块副屏。";
        String conflict = feedback.hostFailure(multiple, "display").getMessage();
        assertTrue(conflict.contains("多块 MTT") && !conflict.contains("更新 / 修复"));
        assertFalse(feedback.hostFailure(multiple + PRIVATE, "display").getMessage().contains("多块 MTT"));
        String unknown = feedback.hostFailure(driver + PRIVATE, "display").getMessage();
        assertFalse(unknown.contains("安装") || unknown.contains("secret"));
        String engine = feedback.hostFailure("主屏引擎未在 90 秒内就绪，请在电脑端检查串流状态。", "capture").getMessage();
        assertTrue(engine.contains("串流引擎") && engine.contains("查看原因"));
        assertFalse(engine.contains("驱动"));
        assertTrue(feedback.hostFailure("电脑后台尚未就绪，请在电脑端打开InPalm检查。", "checking")
                .getMessage().contains("后台服务"));
        assertTrue(feedback.hostFailure("此设备未获该功能或会话的授权，请在电脑设置检查。", "checking")
                .getMessage().contains("设备权限"));
    }

    @Test public void cloneLayoutExplainsHowToRecoverWithoutEchoingHostDetails() {
        String guidance = "副屏处于复制模式，请在电脑显示设置中断开虚拟屏后重试。";
        String recovery = feedback.hostFailure(guidance, "display").getMessage();
        assertTrue(recovery.contains("复制模式") && recovery.contains("扩展这些显示器") && recovery.contains("保留更改"));
        assertTrue(feedback.hostFailure("副屏或主屏在切换时发生变化，请检查显示设置后重试。", "display")
                .getMessage().contains("屏幕稳定"));
        assertFalse(feedback.hostFailure(guidance + PRIVATE, "display").getMessage().contains("secret"));
    }

    @Test public void rejectedTopologyExplainsTheDesktopLayoutWithoutChangingQuality() {
        for (String prefix : new String[]{"Windows 未接受单目标副屏拓扑（", "Windows 未能应用单目标副屏拓扑（"}) {
            String response = prefix + "31）" + PRIVATE;
            String message = feedback.hostFailure(response, "display").getMessage();
            assertTrue(message.contains("显示设置") && message.contains("扩展"));
            assertFalse(message.contains(PRIVATE) || HubConnectionFeedback.tabletModeRejected(response));
        }
    }

    private static String route(String host) {
        return host.startsWith("lan") ? "lan" : host;
    }

    @Test public void recentSuccessNeverAddsAnAddressOrCrossesContexts() {
        HubTransportPolicy.VerifiedDirect hint = new HubTransportPolicy.VerifiedDirect(
                "lan2", "lan", "binding", "transport", "wifi", 100);
        List<String> hosts = Arrays.asList("usb", "lan2");
        assertEquals("lan2", hint.preferred(hosts, "binding", "transport", "wifi", 120099, h -> "lan"));
        assertEquals("", hint.preferred(hosts, "binding", "transport", "wifi", 120100, h -> "lan"));
        assertEquals("", hint.preferred(hosts, "binding", "transport", "wifi", 99, h -> "lan"));
        assertEquals("", hint.preferred(hosts, "other", "transport", "wifi", 101, h -> "lan"));
        assertEquals("", hint.preferred(hosts, "binding", "other", "wifi", 101, h -> "lan"));
        assertEquals("", hint.preferred(hosts, "binding", "transport", "other", 101, h -> "lan"));
        assertEquals("", hint.preferred(hosts, "binding", "transport", "wifi", 101, h -> "usb"));
        assertEquals("", hint.preferred(Collections.singletonList("usb"), "binding", "transport", "wifi", 101, h -> "lan"));
    }

    @Test public void verifiedDirectCanWinAheadOfUsbButMustStillBeProbed() throws Exception {
        List<String> calls = Collections.synchronizedList(new ArrayList<>());
        HubProbeRace.Match<String> match = HubTransportProbe.first(
                Arrays.asList("remote", "usb", "lan1", "lan2", "lan2"), (host, budget) -> {
                    calls.add(host);
                    return "verified";
                }, new HubConnectBudget(3000, () -> false), HubConnectionFeedbackTest::route, "lan2", Collections.emptySet(), feedback);
        assertEquals("lan2", match.host);
        assertEquals(Collections.singletonList("lan2"), calls);
        assertTrue(messages.get(0).contains("最近验证的局域网"));
    }

    @Test public void stalePreferredPeerDoesNotBlockTheOtherAddresses() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        HubProbeRace.Match<String> match = HubTransportProbe.first(Arrays.asList("lan1", "lan2"), (host, budget) -> {
            if (host.equals("lan2")) {
                attempts.incrementAndGet();
                Thread.sleep(5000);
            }
            return "ok";
        }, new HubConnectBudget(2000, () -> false), h -> "lan", "lan2", Collections.emptySet(), feedback);
        assertEquals("lan1", match.host);
        assertEquals(1, attempts.get());
    }

    @Test public void switchingAfterFourTcpTimeoutsStillLetsTheLastDirectAddressWin() throws Exception {
        List<String> lan = Arrays.asList("lan1", "lan2", "lan3", "lan4");
        CountDownLatch started = new CountDownLatch(lan.size());
        CountDownLatch release = new CountDownLatch(1);
        List<String> hosts = new ArrayList<>(lan);
        hosts.add("remote");
        try {
            HubProbeRace.Match<String> match = HubTransportProbe.first(hosts, (host, path) -> {
                if ("remote".equals(host)) return "fallback";
                started.countDown();
                if ("lan4".equals(host) && started.await(1, TimeUnit.SECONDS)) return "direct";
                release.await(3, TimeUnit.SECONDS);
                throw new SocketTimeoutException();
            }, new HubConnectBudget(3000, () -> false), HubConnectionFeedbackTest::route,
                    "", new HashSet<>(lan), feedback);
            assertEquals("lan4", match.host);
            assertEquals("direct", match.value);
        } finally {
            release.countDown();
        }
    }

    @Test public void repeatedTimeoutsCannotOverrideDenialOrAdmitANewAddress() {
        List<String> known = Arrays.asList("lan1", "lan2", "lan3", "lan4");
        for (boolean changed : new boolean[]{false, true}) {
            List<String> hosts = new ArrayList<>(known);
            if (changed) hosts.set(3, "lanNew");
            hosts.add("remote");
            CountDownLatch started = new CountDownLatch(changed ? 3 : 4);
            AtomicBoolean unexpected = new AtomicBoolean();
            HubTransportProbe.Failure failure = assertThrows(HubTransportProbe.Failure.class,
                    () -> HubTransportProbe.first(hosts, (host, path) -> {
                        if (!known.contains(host)) unexpected.set(true);
                        started.countDown();
                        if ("lan1".equals(host) && started.await(1, TimeUnit.SECONDS))
                            throw new HubFileRetryPolicy.HttpFailure(403, PRIVATE);
                        Thread.sleep(150);
                        throw new SocketTimeoutException();
                    }, new HubConnectBudget(3000, () -> false), HubConnectionFeedbackTest::route,
                            "", new HashSet<>(known), feedback));
            assertFalse(failure.canFallback);
            assertFalse(unexpected.get());
        }
    }

    @Test public void denialOrUntrustedPeerStopsSessionDiscoveryEvenBesideTimeout() {
        for (Exception error : Arrays.asList(new HubFileRetryPolicy.HttpFailure(401, PRIVATE),
                new HubFileRetryPolicy.HttpFailure(403, PRIVATE), new SSLHandshakeException(PRIVATE),
                new HubTransportProbe.WrongComputer())) {
            AtomicBoolean remote = new AtomicBoolean();
            HubTransportProbe.Failure failure = assertThrows(HubTransportProbe.Failure.class,
                    () -> HubTransportProbe.first(Arrays.asList("lan1", "lan2", "remote"), (host, path) -> {
                        if ("lan1".equals(host)) throw error;
                        if ("remote".equals(host)) remote.set(true);
                        throw new SocketTimeoutException(PRIVATE);
                    }, new HubConnectBudget(2000, () -> false), HubConnectionFeedbackTest::route, "", Collections.emptySet(), feedback));
            assertFalse(failure.canFallback);
            assertFalse(remote.get());
            IOException user = feedback.failure(failure);
            assertTrue(user.getMessage().contains(error instanceof HubFileRetryPolicy.HttpFailure ? "授权" : "身份"));
            assertFalse(user.getMessage().contains("secret"));
            assertNull(user.getCause());
            assertEquals(0, user.getSuppressed().length);
            feedback.begin("auto");
        }
    }

    @Test public void progressUsesRealRouteAndRetainsEarlierFailureWhenTunnelIsDenied() {
        feedback.begin("auto");
        HubTransportProbe.Failure failure = assertThrows(HubTransportProbe.Failure.class,
                () -> HubTransportProbe.first(Arrays.asList("lan", "usb"), (host, path) -> {
                    throw new ConnectException(PRIVATE);
                }, new HubConnectBudget(2000, () -> false), h -> h, "", Collections.emptySet(), feedback));
        assertTrue(failure.canFallback);
        assertTrue(messages.get(0).contains("USB"));
        assertTrue(messages.get(1).contains("局域网"));
        feedback.start(Step.TUNNEL);
        String result = feedback.failure(new IOException("请在“账号与连接”登录账号，再连接电脑。")).getMessage();
        assertTrue(result.startsWith("异地网络 · 建立异地通道"));
        assertTrue(result.contains("完成登录"));
        assertTrue(result.contains("USB 网络 · 验证绑定"));
        assertTrue(result.contains("局域网 / Wi-Fi · 验证绑定"));
        assertFalse(result.contains("192.0.2"));
        assertFalse(result.contains("secret"));
    }

    @Test public void mismatchedServiceRegionPointsToSettingsWithoutEchoingServerDetails() {
        feedback.begin("lan");
        feedback.start(Step.TUNNEL);
        String mismatch = "内置连接暂不可用：内置连接的服务区与设置不一致，请重新应用通道设置。";
        String message = feedback.failure(new IOException(mismatch)).getMessage();
        assertTrue(message.contains("重新应用通道设置"));
        assertFalse(message.contains("登录"));
        String unknown = feedback.failure(new IOException(mismatch + PRIVATE)).getMessage();
        assertFalse(unknown.contains("重新应用通道设置"));
        assertFalse(unknown.contains("secret"));
    }

    @Test public void cancellationAndDeadlinePreventMoreWork() throws Exception {
        AtomicBoolean cancelled = new AtomicBoolean();
        HubConnectBudget budget = new HubConnectBudget(3000, cancelled::get);
        HubConnectBudget child = budget.slice(10000);
        assertTrue(child.remaining(10000) <= 3000);
        AtomicInteger calls = new AtomicInteger();
        assertThrows(CancellationException.class, () -> HubTransportProbe.first(Arrays.asList("lan", "remote"),
                (host, path) -> { calls.incrementAndGet(); cancelled.set(true); return "late"; },
                child, h -> h, "", Collections.emptySet(), feedback));
        assertEquals(1, calls.get());
        assertThrows(CancellationException.class, () -> budget.waitForRetry(500));
        assertThrows(SocketTimeoutException.class, () -> new HubConnectBudget(0, () -> false).slice(5000));
        assertThrows(SocketTimeoutException.class, () -> new HubConnectBudget(25, () -> false).waitForRetry(500));
    }

    @Test public void shortDirectDeadlineLeavesTimeForNextPath() throws Exception {
        HubProbeRace.Match<String> result = HubTransportProbe.first(Arrays.asList("lan", "remote"),
                (host, path) -> {
                    if (host.equals("lan")) Thread.sleep(5000);
                    path.check();
                    return "verified";
                }, new HubConnectBudget(800, () -> false), h -> h, "", Collections.emptySet(), feedback);
        assertEquals("remote", result.host);
        assertTrue(feedback.lanWaitMs() > 0);
        feedback.selected("remote");
        feedback.start(Step.SUBMIT);
        String resultText = feedback.failure(new SocketTimeoutException(PRIVATE)).getMessage();
        assertTrue(resultText.startsWith("异地网络 · 提交连接请求"));
        assertTrue(resultText.contains("未重复提交"));
        assertTrue(resultText.contains("局域网 / Wi-Fi · 验证绑定：等待电脑响应超时"));
    }

    @Test public void recoveryFeedbackIdentifiesTheLeaseCheckRatherThanTheScreen() {
        feedback.selected("lan");
        feedback.start(Step.SCREEN);
        feedback.start(Step.RECOVERY);
        String error = feedback.failure(new SocketTimeoutException(PRIVATE)).getMessage();
        assertEquals("failed-lan-recovery", feedback.failurePhase());
        assertTrue(error.contains("核对电脑上的原会话"));
        assertTrue(error.contains("手动连接"));
        assertFalse(error.contains("屏幕"));
        assertFalse(error.contains("secret"));
    }

    @Test public void onlyAllowlistedStagesAndActionsAppearInFeedback() {
        feedback.selected("usb");
        feedback.hostProgress("display", 3840);
        feedback.hostProgress("cleanup", 20);
        String result = feedback.hostFailure(PRIVATE, PRIVATE).getMessage();
        assertTrue(result.contains("配置副屏"));
        assertTrue(result.contains("显示驱动"));
        assertEquals("failed-usb-display", feedback.failurePhase());
        feedback.start(Step.PAIR);
        String denied = feedback.failure(new HostHttpResponseException(403, PRIVATE)).getMessage();
        assertTrue(denied.contains("授权"));
        assertFalse((messages.toString() + result + denied).contains("secret"));
        assertFalse(feedback.failure(new IOException(PRIVATE)).getMessage().contains("192.0.2"));
    }
}
