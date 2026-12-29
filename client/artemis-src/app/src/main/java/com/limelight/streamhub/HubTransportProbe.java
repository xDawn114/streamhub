package com.limelight.streamhub;

import com.limelight.nvstream.http.HostHttpResponseException;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/** Only read-only, authenticated address probes may race. */
public final class HubTransportProbe {
    private HubTransportProbe() { }

    interface TimedProbe<T> { T check(String host, HubConnectBudget path) throws Exception; }

    static final class Failure extends IOException {
        final boolean canFallback;

        Failure(String message, boolean canFallback, List<Exception> causes) {
            super(message);
            this.canFallback = canFallback;
            for (Exception cause : causes) addSuppressed(cause);
        }
    }

    public static <T> HubProbeRace.Match<T> first(List<String> hosts, HubProbeRace.Probe<T> probe,
            BooleanSupplier cancelled, long maximumMs) throws Exception {
        return first(hosts, probe, cancelled, maximumMs, HubRoutes.snapshot()::classify);
    }
    static <T> HubProbeRace.Match<T> first(List<String> hosts, HubProbeRace.Probe<T> probe,
            BooleanSupplier cancelled, long maximumMs, Function<String, String> routeType) throws Exception {
        return first(hosts, (host, path) -> probe.check(host), new HubConnectBudget(maximumMs, cancelled),
                routeType, "", Collections.emptySet(), null);
    }

    static <T> HubProbeRace.Match<T> first(List<String> hosts, TimedProbe<T> probe,
            HubConnectBudget budget, Function<String, String> routeType, String preferred,
            Set<String> switchTimeouts, HubConnectionFeedback feedback) throws Exception {
        return first(hosts, probe, budget, routeType, preferred, switchTimeouts, feedback, false, null);
    }

    static <T> HubProbeRace.Match<T> first(List<String> hosts, TimedProbe<T> probe,
            HubConnectBudget budget, Function<String, String> routeType, String preferred,
            Set<String> switchTimeouts, HubConnectionFeedback feedback,
            boolean warmLanRecovery, HubConnectBudget presenceDirect) throws Exception {
        budget.check();
        List<List<String>> groups = new ArrayList<>();
        Map<String, String> routes = new LinkedHashMap<>();
        for (String host : hosts) routes.put(host, routeType.apply(host));
        for (String type : new String[]{"usb", "lan", "remote"}) {
            List<String> group = new ArrayList<>();
            for (String host : routes.keySet()) if (type.equals(routes.get(host))) group.add(host);
            if (group.isEmpty()) continue;
            if (!"remote".equals(type) && group.remove(preferred)) {
                group.add(0, preferred);
                groups.add(0, group);
            } else groups.add(group);
        }
        if (groups.isEmpty()) {
            String reason = feedback == null ? "当前通道没有可用地址，请检查通道设置和电脑地址。" : feedback.noAddress();
            throw new Failure(reason, true, Collections.emptyList());
        }
        List<Exception> failures = new ArrayList<>();
        List<String> details = new ArrayList<>();
        boolean canFallback = false;
        for (int i = 0; i < groups.size(); i++) {
            List<String> group = groups.get(i);
            String route = routes.get(group.get(0));
            boolean verified = group.get(0).equals(preferred) && !"remote".equals(route);
            HubConnectBudget window = budget;
            if (presenceDirect != null)
                window = "remote".equals(route) ? budget.slice(6000) : presenceDirect;
            long remaining = window.remaining(Long.MAX_VALUE);
            try {
                int paths = groups.size() - i;
                // Leave room for a slow pinned response on direct links and reserve time for fallback.
                long slice = feedback != null && paths == 2 ? remaining * 3 / 5 : remaining / paths;
                HubConnectBudget path = window.slice(Math.max(1, slice));
                if (feedback != null) feedback.probing(route, verified);
                HubProbeRace.Probe<T> check = host -> probe.check(host, path);
                long limit = path.remaining(Long.MAX_VALUE);
                // Avoid a second TCP wait on a live video switch without shortening any address's budget.
                boolean repeat = !verified && group.size() >= 4 && "lan".equals(route)
                        && switchTimeouts.containsAll(group);
                // Only the four capped LAN candidates in a warm recovery may share the first wave.
                boolean four = repeat || (warmLanRecovery && verified && "lan".equals(route)
                        && group.size() == 4 && limit >= 800);
                HubProbeRace.Match<T> result = four || (verified && group.size() > 1)
                        ? HubProbeRace.first(group, check, budget::cancelled, limit, verified ? 200 : 0, four)
                        : HubProbeRace.first(group, check, budget::cancelled, limit);
                path.check();
                return result;
            } catch (CancellationException error) {
                throw error;
            } catch (Exception error) {
                if (budget.cancelled()) throw new CancellationException("已取消连接。");
                failures.add(error);
                Evidence evidence = new Evidence(error);
                String reason = evidence.explanation(route);
                details.add(label(route) + "：" + reason);
                if (feedback != null) feedback.missed(reason);
                // Independent unreachable peers do not clear a trust failure for a session.
                canFallback = evidence.retryable() && !evidence.identity;
                if (feedback != null && !canFallback) break;
            }
        }
        throw new Failure(String.join("\n", details), canFallback, failures);
    }

    static String label(String route) {
        return "usb".equals(route) ? "USB 网络" : "remote".equals(route) ? "异地网络"
                : "lan".equals(route) ? "局域网 / Wi-Fi" : "当前通道";
    }
    // Never classify by upstream message text: it can contain credentials and addresses.
    static String explanation(Throwable error) {
        return explanation(error, "lan");
    }

    static String explanation(Throwable error, String route) {
        return new Evidence(error).explanation(route);
    }

    static boolean isTransientFailure(Throwable error) {
        return new Evidence(error).retryable();
    }

    static String diagnostic(Throwable error) {
        Evidence e = new Evidence(error);
        return "tlsHandshake=" + e.handshake + " tlsProtocol=" + e.protocol + " peerUnverified=" + e.peer
                + " certificate=" + e.certificate + " expired=" + e.expired + " notYetValid=" + e.notYetValid
                + " timeout=" + e.timeout + " socket=" + e.socket + " eof=" + e.eof + " denied=" + e.denied
                + " pinMismatch=" + e.pinMismatch + " wrongComputer=" + e.wrongComputer;
    }

    static final class PinMismatch extends java.security.cert.CertificateException {
        PinMismatch() { super("电脑证书与绑定码不一致，请在电脑端重新确认。"); }
    }

    static final class WrongComputer extends javax.net.ssl.SSLPeerUnverifiedException {
        WrongComputer() { super("电脑与当前绑定不符。"); }
    }

    static final class Evidence {
        private boolean handshake, protocol, peer, certificate, expired, notYetValid, socket, eof;
        private boolean pinMismatch, wrongComputer, unreachable, refused;
        boolean identity, denied, network, timeout;
        int status;

        Evidence(Throwable error) {
            ArrayDeque<Throwable> pending = new ArrayDeque<>();
            Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
            pending.add(error);
            while (!pending.isEmpty() && visited.size() < 64) {
                Throwable cause = pending.removeFirst();
                boolean tls = false, transport = false;
                while (cause != null && visited.size() < 64 && visited.add(cause)) {
                    handshake |= cause instanceof javax.net.ssl.SSLHandshakeException;
                    protocol |= cause instanceof javax.net.ssl.SSLProtocolException;
                    peer |= cause instanceof javax.net.ssl.SSLPeerUnverifiedException;
                    wrongComputer |= cause instanceof WrongComputer;
                    pinMismatch |= cause instanceof PinMismatch;
                    certificate |= cause instanceof java.security.cert.CertificateException;
                    expired |= cause instanceof java.security.cert.CertificateExpiredException;
                    notYetValid |= cause instanceof java.security.cert.CertificateNotYetValidException;
                    tls |= cause instanceof javax.net.ssl.SSLException || cause instanceof java.security.cert.CertificateException;
                    timeout |= cause instanceof java.io.InterruptedIOException || cause instanceof java.util.concurrent.TimeoutException;
                    socket |= cause instanceof java.net.SocketException;
                    eof |= cause instanceof java.io.EOFException;
                    unreachable |= cause instanceof java.net.NoRouteToHostException || cause instanceof java.net.UnknownHostException;
                    refused |= cause instanceof java.net.ConnectException;
                    transport |= cause instanceof java.io.InterruptedIOException || cause instanceof java.net.SocketException
                            || cause instanceof java.net.UnknownHostException || cause instanceof java.io.EOFException
                            || cause instanceof java.util.concurrent.TimeoutException;
                    if (cause instanceof HubFileRetryPolicy.HttpFailure)
                        recordStatus(((HubFileRetryPolicy.HttpFailure) cause).status);
                    if (cause instanceof HostHttpResponseException)
                        recordStatus(((HostHttpResponseException) cause).getErrorCode());
                    for (Throwable suppressed : cause.getSuppressed()) pending.addLast(suppressed);
                    cause = cause.getCause();
                }
                // A TLS failure can wrap a socket error; only separate branches are mixed.
                identity |= tls;
                network |= !tls && transport;
            }
        }

        private void recordStatus(int code) {
            if (denied) return;
            status = code;
            denied = code == 401 || code == 403;
        }

        boolean retryable() { return !denied && status == 0 && network; }

        String explanation(String route) {
            if (status == 401) return "电脑已响应，设备授权未通过。请在电脑端核对「设备权限」，已撤销则重新绑定。";
            if (denied) return "电脑已响应，当前操作未获授权。请在电脑端检查「设备权限」。";
            if (pinMismatch) return "电脑证书与原绑定不一致，请核对所选电脑和地址，并在电脑端确认绑定。";
            if (wrongComputer) return "电脑身份校验未通过，地址指向其他电脑；请核对所选电脑并更新地址。";
            if (expired || notYetValid) return "电脑证书不在有效期内，请校准两端日期和时间后核对绑定。";
            if (identity && !certificate && !peer) {
                if (network) return "部分地址未能建立安全连接，其他地址无法连接。请检查网络和电脑地址后重试身份校验。";
                if (timeout) return "建立安全连接超时，未完成电脑身份校验。请检查网络后重试。";
                return "安全连接中断，未完成电脑身份校验。请核对电脑地址和两端版本后重试。";
            }
            if (identity && network) return "检测到电脑身份校验失败和网络连接失败，请核对绑定和网络后重试。";
            if (identity) return "电脑身份校验未通过，请在电脑端核对绑定，不能跳过证书校验。";
            if (status == 409) return "电脑正在处理其他连接，请在电脑端确认上次会话已结束后重试。";
            if (status == 429) return "电脑限制了请求频率，请稍后重试。";
            if (status == 503) return "电脑返回 HTTP 503，请打开电脑端 InPalm 检查后台服务状态。";
            if (status >= 400 && status <= 599) return "电脑返回 HTTP " + status + "，请检查电脑端运行状态和两端版本。";
            if (!network) return "未能完成验证，请查看连接诊断；尚不能判断网络或授权原因。";
            String reason = timeout ? "等待电脑响应超时" : unreachable ? "当前网络无法到达电脑"
                    : refused ? "电脑暂未响应，连接未建立" : "电脑连接中途断开";
            return reason + ("remote".equals(route)
                    ? "；请在电脑“设置 → 网络”开启异地连接，并确认两端处于同一账号网络。"
                    : "usb".equals(route) ? "；请保持 USB 网络共享开启，并检查电脑的 USB IPv4。"
                    : "；请连接同一局域网，并检查电脑地址和网络访问设置。");
        }
    }
}
