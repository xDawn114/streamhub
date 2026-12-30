package com.limelight.streamhub;

import android.app.Activity;
import android.os.Build;
import android.content.Intent;
import android.util.Base64;
import com.limelight.Game;
import com.limelight.Game.HubStopStage;
import com.limelight.binding.PlatformBinding;
import com.limelight.computers.IdentityManager;
import com.limelight.nvstream.http.ComputerDetails;
import com.limelight.nvstream.http.NvApp;
import com.limelight.nvstream.http.NvHTTP;
import com.limelight.nvstream.http.PairingManager;
import com.limelight.streamhub.HubConnectionFeedback.Step;
import com.limelight.streamhub.networking.EmbeddedVpnService;
import org.json.JSONObject;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import android.os.SystemClock;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/** The product binding authorizes the PC to approve the normal Moonlight certificate handshake. */
public final class HubSessionCoordinator {
    public interface Progress {
        void update(String message);
    }

    public interface RemoteFallback {
        List<String> enableAndGetHosts(HubConnectBudget budget, boolean allowSnapshot)
                throws Exception;
    }

    // Only our two local waits can earn a LAN retry, never a provider error or VPN refusal.
    static final class FallbackTimeout extends IOException {
        private FallbackTimeout(String message) { super(message); }

        static FallbackTimeout status() { return new FallbackTimeout("读取连接账号状态超时，请重试。"); }
        static FallbackTimeout tunnel() { return new FallbackTimeout("异地连接启动超时，请重试。"); }
    }

    public interface ReplacementConfirmation {
        boolean confirm(String computerName) throws Exception;
    }

    private final Activity activity;
    private final HubStore store;
    private final Progress progress;
    private final HubConnectionFeedback feedback;
    private final RemoteFallback remoteFallback;
    private String selectedHost;
    private String selectedRoute;

    public String selectedHost() {
        return selectedHost == null ? "" : selectedHost;
    }

    private volatile boolean cancelled;
    private volatile HubControlClient activeControl;
    private volatile NvHTTP activeHttp;
    private final java.util.Set<HubControlClient> probes =
            java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final String bindingRevision, transportRevision;
    private JSONObject selectedInfo;
    private String jobId = "", leaseId = "", requestId = "";
    private final AtomicBoolean preparing = new AtomicBoolean();

    public void cancel() {
        cancelled = true;
        HubControlClient control = activeControl;
        if (control != null) control.cancel();
        for (HubControlClient probe : probes) probe.cancel();
        NvHTTP http = activeHttp;
        if (http != null) http.cancelProductOperations();
    }

    public boolean isCancelled() {
        return cancelled;
    }

    private void checkCancelled() {
        if (!bindingRevision.equals(store.get("bindingRevision", "")))
            throw new CancellationException("电脑绑定已改变，请重新连接。");
        if (!transportRevision.equals(store.get("transportRevision", "")))
            throw new CancellationException("连接通道已改变，请重新连接。");
        if (cancelled || Thread.currentThread().isInterrupted())
            throw new CancellationException("已取消连接。");
    }

    public HubSessionCoordinator(Activity activity, Progress progress) {
        this(activity, progress, null);
    }

    public HubSessionCoordinator(
            Activity activity, Progress progress, RemoteFallback remoteFallback) {
        this.activity = activity;
        store = new HubStore(activity);
        this.progress = progress;
        feedback = new HubConnectionFeedback(progress::update);
        this.remoteFallback = remoteFallback;
        bindingRevision = store.get("bindingRevision", "");
        transportRevision = store.get("transportRevision", "");
    }

    private static final class ControlMatch {
        final HubControlClient control;
        final JSONObject info;

        ControlMatch(HubControlClient control, JSONObject info) {
            this.control = control;
            this.info = info;
        }
    }

    // Advertised addresses in HubStore are not evidence of a successful connection.
    private static final class RecentFallback {
        final String binding, transport, network, remote;
        final Set<String> attemptedLan, tcpTimeouts;
        final long at = SystemClock.elapsedRealtime();

        RecentFallback(String binding, String transport, Discovery plan, String remote) {
            this.binding = binding;
            this.transport = transport;
            this.network = plan.network;
            this.remote = remote;
            this.attemptedLan = new LinkedHashSet<>(plan.attemptedLan);
            this.tcpTimeouts = new LinkedHashSet<>(plan.limitedTimeouts);
        }
    }

    private static RecentFallback recentFallback; // Guarded by HubStore.class.
    private static HubTransportPolicy.VerifiedDirect recentDirect; // Guarded by HubStore.class.

    private enum Round { SELECT, LEARN_USB, TUNNEL }

    private static final class Discovery {
        final String link, network;
        final Set<String> attemptedLan = java.util.concurrent.ConcurrentHashMap.newKeySet();
        final Set<String> limitedTimeouts = java.util.concurrent.ConcurrentHashMap.newKeySet();
        RecentFallback previous;
        HubConnectBudget presenceDirect;
        Set<String> switchTimeouts = Collections.emptySet();
        boolean warmTunnel, limitPreferredLan;
        String preferred = "";

        Discovery(String link) {
            this.link = link;
            String stamp = HubNetworkStamp.current();
            network = "unknown".equals(stamp) ? "" : stamp;
        }
    }

    private static JSONObject probeLan(HubControlClient control, Discovery plan, String host,
            long remaining) throws Exception {
        boolean recent = plan.previous != null && plan.previous.attemptedLan.contains(host);
        boolean warm = plan.warmTunnel;
        if ((!warm && !recent) || (host.equals(plan.preferred) && !plan.limitPreferredLan))
            return control.probeInfo(remaining);
        // Shorten only TCP establishment. A responding PC still gets its full TLS and read budget.
        long connectMs = warm && recent ? 200 : 500;
        if (warm && recent && plan.previous.tcpTimeouts.contains(host)) connectMs = 160;
        try {
            return control.probeInfo(Math.min(connectMs, remaining), remaining);
        } catch (HubControlClient.ProbeConnectTimeout timeout) {
            plan.limitedTimeouts.add(host);
            throw timeout;
        }
    }

    private void rememberDirect(String host, String route, String network) {
        recentDirect = null;
        if (("usb".equals(route) || "lan".equals(route)) && !network.isEmpty()
                && network.equals(HubNetworkStamp.current())) {
            recentDirect = new HubTransportPolicy.VerifiedDirect(host, route,
                    store.get("bindingRevision", ""), transportRevision, network, SystemClock.elapsedRealtime());
        }
    }

    private RecentFallback takeRecentFallback(String network, List<String> hosts, String liveHost) {
        synchronized (HubStore.class) {
            checkCancelled();
            RecentFallback last = recentFallback;
            // If both routes fail, the next attempt gets the normal LAN budget again.
            recentFallback = null;
            if (last == null || !last.binding.equals(bindingRevision)
                    || !last.transport.equals(transportRevision) || !last.network.equals(network)
                    || !hosts.contains(last.remote)
                    || (!last.remote.equals(liveHost)
                            && SystemClock.elapsedRealtime() - last.at >= TimeUnit.MINUTES.toMillis(2)))
                return null;
            return last;
        }
    }

    private static boolean winnerCancellation(Exception error) {
        if (!HubProbeRace.cancelledByWinner()) return false;
        if (error instanceof CancellationException || error instanceof InterruptedException) return true;
        // Only an unqualified I/O interruption is ambiguous. Keep specific subtypes
        // (including timeout/refused) and nested transport or identity failures.
        return (error.getClass() == SocketException.class || error.getClass() == InterruptedIOException.class
                || error.getClass() == IOException.class)
                && error.getCause() == null && error.getSuppressed().length == 0;
    }

    static String controlProbeEvent(Exception error, Supplier<String> route) {
        // Resolving the route can take long enough for another probe to win.
        if (winnerCancellation(error))
            return "event=control-probe-cancelled route=" + route.get() + " reason=winner-selected";
        return "event=control-probe-failed route=" + route.get() + " " + HubTransportProbe.diagnostic(error);
    }

    private HubControlClient probeRound(List<String> hosts, HubConnectBudget budget, long maximumMs,
            Discovery plan, Round purpose) throws Exception {
        checkCancelled();
        HubConnectBudget round = budget.slice(maximumMs);
        final String invitation = store.invitation(), expected = store.get("deviceId", "");
        boolean track = purpose == Round.SELECT && !plan.network.isEmpty() && !expected.isEmpty()
                && !bindingRevision.isEmpty() && ("auto".equals(plan.link) || "lan".equals(plan.link));
        java.util.function.Function<String, String> routeType = purpose == Round.TUNNEL
                ? host -> "remote" : HubRoutes::type;
        AtomicBoolean ended = new AtomicBoolean();
        HubControlClient winner = null;
        try {
            HubProbeRace.Match<ControlMatch> match =
                    HubTransportProbe.first(
                            hosts,
                            (host, path) -> {
                                checkCancelled();
                                path.check();
                                HubControlClient control = new HubControlClient(host, invitation);
                                probes.add(control);
                                if (ended.get()) {
                                    probes.remove(control);
                                    control.cancel();
                                    throw new CancellationException("地址检测已结束。");
                                }
                                try {
                                    boolean lan = track && "lan".equals(HubRoutes.type(host));
                                    if (lan) plan.attemptedLan.add(host);
                                    long remaining = path.remaining(6000);
                                    JSONObject info = lan ? probeLan(control, plan, host, remaining)
                                            : control.probeInfo(remaining);
                                    checkCancelled();
                                    if (!expected.isEmpty()
                                            && !expected.equals(info.optString("deviceId")))
                                        throw new HubTransportProbe.WrongComputer();
                                    if (ended.get()) throw new CancellationException("地址检测已结束。");
                                    return new ControlMatch(control, info);
                                } catch (Exception error) {
                                    android.util.Log.i("HubConnection", controlProbeEvent(error, () -> routeType.apply(host)));
                                    probes.remove(control);
                                    control.cancel();
                                    throw error;
                                }
                            },
                            // Only grouping is synchronous. Workers and the winner check the live route.
                            round, purpose == Round.TUNNEL ? routeType : HubRoutes.snapshot()::classify,
                            plan.preferred, plan.switchTimeouts, feedback,
                            track && "lan".equals(plan.link)
                                    && plan.limitPreferredLan && plan.previous == null,
                            plan.presenceDirect);
            synchronized (HubStore.class) {
                checkCancelled();
                round.check();
                if (plan.presenceDirect != null && !plan.network.equals(HubNetworkStamp.current()))
                    throw new CancellationException("网络已切换，请重新检测电脑。");
                if (purpose == Round.LEARN_USB) {
                    // Metadata only: this control must never own a request, lease or media session.
                    store.mergeAddresses(match.value.info.optJSONArray("addresses"), null);
                    return null;
                }
                String route = routeType.apply(match.host);
                if (purpose == Round.SELECT && !"auto".equals(plan.link) && !plan.link.equals(route))
                    throw feedback.issue("连接路径已变化，请检查所选网络后重试。");
                selectedRoute = route;
                selectedHost = match.host;
                selectedInfo = match.value.info;
                activeControl = winner = match.value.control;
                store.mergeAddresses(selectedInfo.optJSONArray("addresses"), selectedHost);
                store.put("lastHost", selectedHost);
                store.put("deviceId", selectedInfo.optString("deviceId", expected));
                store.put(
                        "deviceName",
                        selectedInfo.optString(
                                "deviceName", selectedInfo.optString("name", "我的电脑")));
                store.rememberHostPolicy(selectedInfo);
                rememberDirect(selectedHost, route, plan.network);
                if ("lan".equals(route)) {
                    recentFallback = null;
                } else if (!plan.attemptedLan.isEmpty() && "remote".equals(route)
                        && plan.network.equals(HubNetworkStamp.current())) {
                    recentFallback = new RecentFallback(bindingRevision, transportRevision, plan, selectedHost);
                }
            }
            return winner;
        } finally {
            ended.set(true);
            for (HubControlClient probe : probes) {
                if (probe != winner) probe.cancel();
                probes.remove(probe);
            }
        }
    }

    private long requireRecoveryTime(HubSessionLease.Reconnect reconnect) throws IOException {
        long remaining = reconnect.recoveryRemainingMs();
        if (remaining == 0) throw feedback.issue("恢复时间已过，未提交连接请求，请重新连接电脑。");
        return remaining;
    }

    private HubControlClient findControl(String route, boolean allowRemoteFallback,
            HubSessionLease.Reconnect reconnect) throws Exception {
        feedback.begin(route);
        long discoveryMs = allowRemoteFallback ? 45000 : 3500;
        boolean recovering = reconnect != null && reconnect.recovering();
        if (recovering)
            discoveryMs = Math.min(discoveryMs, requireRecoveryTime(reconnect));
        HubConnectBudget budget = new HubConnectBudget(discoveryMs, () -> cancelled);
        checkCancelled();
        if (!store.bound() || store.get("deviceId", "").isEmpty())
            throw feedback.issue("未找到完整的电脑绑定，请重新绑定电脑。");
        HubTransports.Settings settings = store.transport();
        boolean account = settings.transport().usesAccount();
        boolean remote = HubTransportPolicy.canStartRemote(route, allowRemoteFallback, account, remoteFallback != null);
        Discovery plan = new Discovery(route);
        List<String> hosts = store.candidates(route);
        if (hosts.isEmpty() && !allowRemoteFallback) {
            List<String> saved = HubRoutes.usableAddresses(store.get("hosts", ""));
            checkCancelled();
            if (!settings.transport().candidates(saved, settings, route).isEmpty())
                throw feedback.issue("已保存的地址已过期或不适用于当前网络。请在「连接地址」中更新电脑地址。");
        }
        if (allowRemoteFallback && ("auto".equals(route) || "lan".equals(route)) && !"manual".equals(settings.provider)) {
            synchronized (HubStore.class) {
                checkCancelled();
                if (recentDirect != null) {
                    plan.preferred = recentDirect.preferred(hosts, bindingRevision, transportRevision,
                            plan.network, SystemClock.elapsedRealtime(), HubRoutes::type);
                    recentDirect = null;
                }
            }
            if (account && ("auto".equals(route) || remote) && !plan.network.isEmpty()) {
                List<String> saved = "lan".equals(route) ? store.candidates("remote") : hosts;
                String liveHost = reconnect == null ? null : reconnect.liveHost(bindingRevision);
                plan.previous = takeRecentFallback(plan.network, saved, liveHost);
                // A live TUN is a latency hint only, never proof of peer identity or reachability.
                plan.warmTunnel = EmbeddedVpnService.isTunnelActive()
                        && saved.stream().anyMatch(HubRoutes::isRemote);
                if (!recovering && plan.warmTunnel && plan.previous != null && plan.previous.remote.equals(liveHost))
                    plan.switchTimeouts = plan.previous.tcpTimeouts;
                // After transport loss the last LAN still gets its head start, not a full TCP timeout.
                plan.limitPreferredLan = recovering && plan.warmTunnel;
            }
        }
        long roundMs = 6000;
        if (!allowRemoteFallback && account && !plan.network.isEmpty()
                && hosts.stream().anyMatch(HubRoutes::isRemote) && EmbeddedVpnService.isTunnelActive()) {
            // Keep the original USB/LAN deadline. A slow direct miss must not starve a live tunnel.
            plan.presenceDirect = budget;
            roundMs += budget.remaining(Long.MAX_VALUE);
            budget = new HubConnectBudget(roundMs, () -> cancelled);
        }
        try {
            return probeRound(hosts, budget, roundMs, plan, Round.SELECT);
        } catch (HubTransportProbe.Failure failure) {
            checkCancelled();
            if (!failure.canFallback) throw failure;
            budget.check();
            if ("usb".equals(route) && !"manual".equals(settings.provider)) {
                List<String> teachers = store.candidates("auto");
                teachers.removeAll(store.candidates("usb"));
                if (teachers.isEmpty()) throw failure;
                feedback.start(Step.USB_REFRESH);
                probeRound(teachers, budget, 3500, plan, Round.LEARN_USB);
                feedback.start(Step.USB_RECHECK);
                return probeRound(store.candidates("usb"), budget, 3500, plan, Round.SELECT);
            }
            if ("auto".equals(route)) {
                HubControlClient direct = retryLimitedLan(budget, plan, null);
                if (direct != null) return direct;
            }
            // With no tunnel fallback, one transient LAN miss would consume the entire recovery.
            if (recovering && "lan".equals(settings.provider) && hosts.size() == 1
                    && "lan".equals(HubRoutes.type(hosts.get(0))) && !plan.network.isEmpty()
                    && !new HubTransportProbe.Evidence(failure).timeout
                    && reconnect.recoveryRemainingMs() > 500) {
                budget.waitForRetry(500);
                checkCancelled();
                requireRecoveryTime(reconnect);
                if (plan.network.equals(HubNetworkStamp.current()) && store.candidates("lan").contains(hosts.get(0)))
                    return probeRound(hosts, budget, 1500, plan, Round.SELECT);
            }
            if (!remote) throw failure;
        }
        plan.preferred = "";
        for (int attempt = 0; ; attempt++) {
            checkCancelled();
            budget.check();
            feedback.start(Step.TUNNEL);
            // Only the first pass can use a saved peer before discovery catches up.
            boolean allowSnapshot = attempt == 0 && !store.candidates("remote").isEmpty();
            List<String> discovered;
            try {
                discovered = remoteFallback.enableAndGetHosts(budget, allowSnapshot);
            } catch (FallbackTimeout timeout) {
                if (attempt == 0 && "lan".equals(route)) {
                    HubControlClient direct = retryLimitedLan(budget, plan, timeout);
                    if (direct != null) return direct;
                }
                throw timeout;
            }
            checkCancelled();
            budget.check();
            feedback.start(Step.REMOTE);
            List<String> candidates = settings.tunnelCandidates(discovered, store.candidates("remote"), allowSnapshot);
            try {
                return probeRound(candidates, budget, 6000, plan, Round.TUNNEL);
            } catch (HubTransportProbe.Failure failure) {
                if (attempt > 0 || !failure.canFallback) throw failure;
                checkCancelled();
                if ("lan".equals(route)) {
                    HubControlClient direct = retryLimitedLan(budget, plan, null);
                    if (direct != null) return direct;
                }
                feedback.start(Step.RETRY);
                budget.waitForRetry(500);
            }
        }
    }

    // Both paths missed. Give only the shortened LAN probes one normal chance before
    // starting or refreshing a tunnel. Never repeat preparation or retry a trust failure.
    private HubControlClient retryLimitedLan(HubConnectBudget budget, Discovery plan,
            FallbackTimeout tunnelTimeout) throws Exception {
        if (plan.limitedTimeouts.isEmpty()) return null;
        checkCancelled();
        budget.check();
        List<String> candidates = store.candidates("lan");
        candidates.retainAll(plan.limitedTimeouts);
        if (candidates.isEmpty()) return null;
        Discovery retry = new Discovery(plan.link);
        if (!plan.network.equals(retry.network)) return null;
        if (tunnelTimeout != null) feedback.missed(tunnelTimeout.getMessage());
        feedback.start(Step.PROBE);
        try {
            return probeRound(candidates, budget, 6000, retry, Round.SELECT);
        } catch (HubTransportProbe.Failure failure) {
            if (tunnelTimeout != null || !failure.canFallback) throw failure;
            return null;
        }
    }

    public JSONObject check() throws Exception {
        try {
            findControl("auto", false, null);
        } catch (CancellationException error) {
            throw error;
        } catch (Exception error) {
            throw feedback.failure(error);
        }
        return selectedInfo;
    }

    void retryDeferredEnd() throws Exception {
        HubSessionLease.retryDeferredEnd(activity, activeControl, selectedInfo, this::checkCancelled);
    }

    public JSONObject updateAddress(String address) throws Exception {
        checkCancelled();
        if (!store.bound() || store.get("deviceId", "").isEmpty())
            throw new IOException("请先绑定电脑。");
        String host = address.trim();
        if (!HubRoutes.isUsableIpv4(host))
            throw new IOException("请输入电脑的 IPv4 地址，不含端口或网址。");
        HubTransports.Settings settings = store.transport();
        List<String> candidates = settings.transport().candidates(
                java.util.Collections.singletonList(host), settings, "auto");
        if (!candidates.contains(host))
            throw new IOException("地址不属于当前通道，请先检查连接设置。");
        // An explicit address bypasses freshness, never the saved certificate or device identity.
        feedback.begin(HubRoutes.type(host));
        try {
            probeRound(Collections.singletonList(host), new HubConnectBudget(6000, () -> cancelled),
                    6000, new Discovery("auto"), Round.SELECT);
        } catch (CancellationException error) {
            throw error;
        } catch (Exception error) {
            throw feedback.failure(error);
        }
        return selectedInfo;
    }

    public String checkStatus() throws Exception {
        return HubConnectionFeedback.computerStatus(check(), HubReceiverService.isEnabled(activity));
    }

    /** Validation uses proposed trust in memory; failed attempts never replace saved trust. */
    public void bind(String addresses, String proposedInvitation) throws Exception {
        bind(addresses, proposedInvitation, null);
    }

    public void bind(String addresses, String proposedInvitation,
                     ReplacementConfirmation confirmation) throws Exception {
        checkCancelled();
        String network = HubNetworkStamp.current();
        String trust = proposedInvitation.isEmpty() ? store.invitation() : proposedInvitation;
        AtomicBoolean ended = new AtomicBoolean();
        try {
            HubProbeRace.Match<JSONObject> match =
                    HubTransportProbe.first(
                            store.transport()
                                    .transport()
                                    .candidates(
                                            HubRoutes.usableAddresses(addresses),
                                            store.transport(),
                                            "auto"),
                            host -> {
                                HubControlClient client = new HubControlClient(host, trust);
                                probes.add(client);
                                try {
                                    if (ended.get()) throw new CancellationException();
                                    return client.probeInfo();
                                } finally {
                                    client.cancel();
                                    probes.remove(client);
                                }
                            },
                            () -> cancelled,
                            6000);
            String replacement = store.replacementName(match.value.optString("deviceId"), trust);
            if (replacement != null && (confirmation == null || !confirmation.confirm(replacement)))
                throw new CancellationException("已取消替换，原绑定已保留。");
            synchronized (HubStore.class) {
                checkCancelled();
                if (!bindingRevision.equals(store.get("bindingRevision", "")))
                    throw new CancellationException("绑定已改变，请重试。");
                if (proposedInvitation.isEmpty()
                        && !store.get("deviceId", "").equals(match.value.optString("deviceId")))
                    throw new IOException("电脑身份与原绑定不一致，原绑定已保留。");
                store.acceptBinding(trust, match.host, match.value, () -> cancelled);
                rememberDirect(match.host, HubRoutes.type(match.host), network);
            }
        } finally {
            ended.set(true);
            for (HubControlClient probe : probes) {
                probe.cancel();
                probes.remove(probe);
            }
        }
    }

    private String certKey(String mode) {
        return "cert-" + store.get("deviceId", "computer") + "-" + mode;
    }

    private X509Certificate certificate(String mode) throws Exception {
        String der = store.get(certKey(mode), "");
        return der.isEmpty()
                ? null
                : (X509Certificate)
                        CertificateFactory.getInstance("X.509")
                                .generateCertificate(
                                        new ByteArrayInputStream(
                                                Base64.decode(der, Base64.NO_WRAP)));
    }

    public Intent prepare(String mode, int orientation, String link, boolean autoRotation)
            throws Exception {
        return prepare(mode, orientation, link, autoRotation, "");
    }

    public Intent prepare(
            String mode, int orientation, String link, boolean autoRotation, String pcRequestId)
            throws Exception {
        return prepare(mode, orientation, link, autoRotation, pcRequestId, null, 0, 0, 0);
    }

    public Intent prepare(
            String mode,
            int orientation,
            String link,
            boolean autoRotation,
            String pcRequestId,
            HubSessionLease.Reconnect reconnect,
            int targetWidth,
            int targetHeight,
            int targetFps)
            throws Exception {
        if (!preparing.compareAndSet(false, true))
            throw new IOException("此次连接已提交，请等待结果或返回首页重新连接。");
        requestId = pcRequestId == null ? "" : pcRequestId;
        boolean delivered = false;
        boolean discovering = false;
        boolean submitted = false;
        final long started = SystemClock.elapsedRealtime();
        try {
            HubSessionDiagnostics.begin(activity, mode);
            checkCancelled();
            if (!"remote".equals(mode) && !"tablet".equals(mode)) throw new IOException("连接模式无效。");
            if (Game.isHubConnectionStopping()) awaitPreviousStop(started);
            progress.update("正在检查已绑定的电脑…");
            discovering = true;
            HubControlClient control = findControl(link, true, reconnect);
            logPhase(started, "address-probe-complete");
            HubSessionDiagnostics.route(activity, selectedRoute, feedback.lanWaitMs());
            feedback.selected(selectedRoute);
            boolean reusingLease = reconnect != null;
            if (!reusingLease
                    && HubSessionLease.retryPending(
                            activity, control, selectedInfo, this::checkCancelled)) {
                selectedInfo = control.request("info", null);
                if (!store.get("deviceId", "").equals(selectedInfo.optString("deviceId")))
                    throw new HubTransportProbe.WrongComputer();
            }
            // BUSY is not proof that this APK owns the backend. Never use the
            // unscoped media cancel endpoint to recover an aggregate busy flag.
            boolean recovering = reusingLease && reconnect.recovering();
            if ((!reusingLease || recovering) && selectedInfo.optBoolean("connectionsPaused"))
                throw feedback.issue("电脑已暂停接收连接，请在电脑端恢复接收后重试。");
            if (!reusingLease) {
                if ("remote".equals(mode)) awaitRemoteDrain(control);
                feedback.requireAvailable(selectedInfo.optJSONObject(mode));
            }
            feedback.start(Step.SCREEN);
            checkCancelled();
            // During sensor rotation the old video session has already stopped, but
            // its host lease is intentionally kept alive. Reusing that lease lets
            // HostRuntime hot-reconfigure the virtual display without detaching the
            // driver or restarting Sunshine.
            leaseId = reusingLease ? reconnect.leaseId() : UUID.randomUUID().toString();
            if (!leaseId.matches("[A-Za-z0-9_-]{8,128}")) throw feedback.issue("旋转会话标识无效，请重新连接。");
            String resolvedRoute = selectedRoute;
            // Coalesce rotations that happened while the old native stream stopped
            // or while discovery ran; prepare the current display, not an old event.
            if (reusingLease && autoRotation)
                orientation = HubDisplayCapabilities.currentOrientation(activity);
            boolean tablet = "tablet".equals(mode);
            // A rate change belongs to the one explicit user action, never to rotation or recovery.
            int wirelessCap = tablet && reusingLease && !recovering && HubTransportPolicy.wireless(resolvedRoute)
                    ? reconnect.wirelessCap() : 0;
            JSONObject prepare =
                    (tablet ? HubDisplayCapabilities.describeTablet(activity, orientation, resolvedRoute, wirelessCap)
                            : HubDisplayCapabilities.describe(activity, orientation, "usb"))
                            .put("mode", mode)
                            .put("orientation", orientation)
                            .put("codecs", HubDisplayCapabilities.codecs())
                            .put("clientId", store.clientId())
                            .put("leaseId", leaseId);
            JSONObject probeCapabilities = selectedInfo.optJSONObject("capabilities");
            if (probeCapabilities != null && probeCapabilities.optBoolean("selectiveEncoderProbe"))
                prepare.put(
                        "encoderProbe",
                        HubEncoderProbe.forSession(activity, "remote".equals(mode), resolvedRoute));
            if (targetWidth > 0 || targetHeight > 0 || targetFps > 0) {
                if (!reusingLease
                        || !HubStreamResolution.valid(targetWidth, targetHeight, targetFps))
                    throw feedback.issue("当前分辨率调整参数无效，请重新连接。");
                JSONObject capabilities = selectedInfo.optJSONObject("capabilities");
                if (capabilities == null || !capabilities.optBoolean("streamResolution"))
                    throw feedback.issue("电脑端需要更新后才能在串流中调整分辨率。");
                if ("tablet".equals(mode)
                        && ((orientation == 90 || orientation == 270)
                                != (targetHeight > targetWidth))) {
                    int swap = targetWidth;
                    targetWidth = targetHeight;
                    targetHeight = swap;
                }
                prepare.put("width", targetWidth)
                        .put("height", targetHeight)
                        .put("refreshRate", tablet ? Math.min(targetFps, prepare.getInt("refreshRate")) : targetFps);
                if ("remote".equals(mode)) prepare.put("streamSizeOverride", true);
            }
            if (tablet && reusingLease && wirelessCap == 0) {
                int previousFps = reconnect.tabletFps();
                if (previousFps > 0)
                    prepare.put("refreshRate", Math.min(previousFps, prepare.getInt("refreshRate")));
            }
            if (!requestId.isEmpty()) prepare.put("requestId", requestId);
            if (recovering) {
                checkCancelled();
                feedback.start(Step.RECOVERY);
                if (!reconnect.confirmRecovery(control)) {
                    requireRecoveryTime(reconnect);
                    throw feedback.issue("原会话已失效，请重新连接电脑。");
                }
            }
            feedback.start(Step.SUBMIT);
            checkCancelled();
            if (recovering) requireRecoveryTime(reconnect);
            // Beyond this point a missing reply may already own a lease. Never rediscover or resubmit.
            submitted = true;
            JSONObject created = control.request("prepare-jobs", prepare);
            jobId = created.getString("jobId");
            logPhase(started, "prepare-job-created");
            feedback.start(Step.WAIT);
            JSONObject ready = null;
            String lastJobStage = "";
            int pendingPolls = 0;
            int stageVersion = -1;
            while (SystemClock.elapsedRealtime() - started < 240000) {
                checkCancelled();
                JSONObject job = stageVersion < 0 ? control.request("jobs/" + jobId, null)
                        : control.awaitJobChange(jobId, stageVersion);
                checkCancelled();
                String state = job.optString("state");
                JSONObject durations = job.optJSONObject("stageDurationsMs");
                if (durations != null) saveJobStages(durations);
                String stage = job.optString("stage");
                if (HubConnectionFeedback.hostStep(stage) == Step.WAIT && !"cleanup".equals(stage)) stage = "";
                if (!stage.isEmpty() && !stage.equals(lastJobStage)) {
                    lastJobStage = stage;
                    android.util.Log.i(
                            "HubConnection",
                            "host-stage="
                                    + stage
                                    + " clientElapsedMs="
                                    + (SystemClock.elapsedRealtime() - started)
                                    + " stageElapsedMs="
                                    + job.optLong("stageElapsedMs", -1));
                }
                if ("succeeded".equals(state)) {
                    ready = job.getJSONObject("result");
                    HubSessionDiagnostics.hostReadyStages(activity, ready.optJSONObject("hostStagesMs"));
                    break;
                }
                if ("failed".equals(state)) {
                    String failedStage = lastHostStage(stage, durations);
                    String message = job.optString("message");
                    if (tablet && "display".equals(failedStage) && store.hasTabletOverride()
                            && HubConnectionFeedback.tabletModeRejected(message))
                        store.saveTabletSize(bindingRevision, "auto");
                    throw feedback.hostFailure(message, failedStage);
                }
                if ("cancelled".equals(state))
                    throw new CancellationException(feedback.issue("电脑已取消准备或等待超时，请检查电脑端状态后重试。").getMessage());
                feedback.hostProgress(stage, job.optLong("stageElapsedMs", -1));
                stageVersion = job.optInt("stageVersion", -1);
                if (stageVersion >= 0) continue;
                long remaining = 240000 - (SystemClock.elapsedRealtime() - started);
                if (remaining > 0) Thread.sleep(Math.min(remaining, HubJobPollPolicy.delayAfterPending(++pendingPolls)));
            }
            if (ready == null) throw feedback.issue("准备连接超时，请检查电脑状态后重试。");
            logPhase(started, "host-ready");
            checkCancelled();
            feedback.start(Step.MEDIA);
            HubSessionLease preparedLease = reusingLease
                    ? reconnect.resume(selectedHost, started)
                    : HubSessionLease.start(activity, selectedHost, leaseId, mode, requestId, started);
            if (preparedLease != null) preparedLease.rememberCapabilities(selectedInfo);
            int port = ready.optInt("httpPort", "tablet".equals(mode) ? 49089 : 48989);
            int httpsPort = ready.optInt("httpsPort", port - 5);
            String uniqueId = new IdentityManager(activity).getUniqueId();
            com.limelight.nvstream.http.LimelightCryptoProvider crypto =
                    PlatformBinding.getCryptoProvider(activity);
            X509Certificate recovered =
                    HubMediaIdentity.recover(
                            body -> control.request("media-identity", body),
                            mode,
                            crypto.getClientCertificate());
            if (recovered != null) {
                saveMediaCertificate(mode, recovered);
                logPhase(started, "media-identity-confirmed");
            }
            feedback.start(Step.HTTPS);
            NvHTTP http =
                    new NvHTTP(
                            new ComputerDetails.AddressTuple(selectedHost, port),
                            httpsPort,
                            uniqueId,
                            certificate(mode),
                            crypto);
            activeHttp = http;
            http.boundProductOperations();
            String serverInfo = http.getServerInfo(true);
            ComputerDetails details = http.getComputerDetails(serverInfo);
            logPhase(started, "https-ready");
            if (details.pairState != PairingManager.PairState.PAIRED || certificate(mode) == null) {
                feedback.start(Step.PAIR);
                final String pin = PairingManager.generatePinString();
                final String pairingInfo = serverInfo;
                FutureTask<PairingManager.PairState> pairing =
                        new FutureTask<>(
                                () -> http.getPairingManager().pair(pairingInfo, pin, null));
                Thread pairThread = new Thread(pairing, "StreamHub-Pair");
                pairThread.setDaemon(true);
                pairThread.start();
                Exception approvalError = null;
                for (int attempt = 0; attempt < 6 && !pairing.isDone(); attempt++) {
                    checkCancelled();
                    Thread.sleep(400);
                    try {
                        control.request(
                                "pair",
                                new JSONObject()
                                        .put("mode", mode)
                                        .put("pin", pin)
                                        .put("name", "InPalm · " + Build.MODEL));
                        approvalError = null;
                        break;
                    } catch (Exception e) {
                        approvalError = e;
                        HubTransportProbe.Evidence evidence = new HubTransportProbe.Evidence(e);
                        if (evidence.denied || evidence.identity) break;
                    }
                }
                try {
                    if (approvalError != null)
                        throw new IOException("电脑未能确认配对，请重试。", approvalError);
                    if (pairing.get(50, TimeUnit.SECONDS) != PairingManager.PairState.PAIRED)
                        throw feedback.issue("加密配对未完成，请检查电脑端的配对状态后重试。");
                } catch (Exception e) {
                    http.cancelProductOperations();
                    pairing.cancel(true);
                    throw e;
                }
                X509Certificate paired = http.getPairingManager().getPairedCert();
                if (paired == null) throw feedback.issue("配对没有返回电脑证书，请在电脑端检查配对记录。");
                saveMediaCertificate(mode, paired);
                serverInfo = http.getServerInfo(true);
                details = http.getComputerDetails(serverInfo);
                logPhase(started, "pairing-complete");
            } else {
                logPhase(started, "pairing-existing");
            }
            feedback.start(Step.APPS);
            List<NvApp> apps = http.getAppList("remote".equals(resolvedRoute));
            NvApp selected = null;
            logPhase(started, "app-list-complete");
            checkCancelled();
            for (NvApp app : apps) {
                String name = app.getAppName();
                boolean matches =
                        "tablet".equals(mode)
                                ? ("平板副屏".equals(name)
                                        || "Tablet Second Screen".equalsIgnoreCase(name))
                                : ("远程桌面".equals(name)
                                        || "远程主屏".equals(name)
                                        || "Desktop".equalsIgnoreCase(name));
                if (matches) {
                    selected = app;
                    break;
                }
            }
            if (selected == null) throw feedback.issue("电脑没有提供所选模式，请修复电脑端组件。");
            feedback.start(Step.LAUNCH);
            Intent intent = new Intent(activity, Game.class);
            intent.putExtra(Game.EXTRA_HOST, selectedHost);
            intent.putExtra(Game.EXTRA_PORT, port);
            intent.putExtra(Game.EXTRA_HTTPS_PORT, details.httpsPort);
            intent.putExtra(Game.EXTRA_APP_NAME, selected.getAppName());
            intent.putExtra(Game.EXTRA_APP_UUID, selected.getAppUUID());
            intent.putExtra(Game.EXTRA_APP_ID, selected.getAppId());
            intent.putExtra(Game.EXTRA_APP_HDR, selected.isHdrSupported());
            intent.putExtra(Game.EXTRA_UNIQUEID, uniqueId);
            intent.putExtra(Game.EXTRA_PC_UUID, details.uuid);
            intent.putExtra(Game.EXTRA_PC_NAME, store.get("deviceName", "我的电脑"));
            intent.putExtra(Game.EXTRA_SERVER_CERT, certificate(mode).getEncoded());
            intent.putExtra(Game.EXTRA_STREAMHUB_MODE, mode);
            intent.putExtra("HubManaged", true);
            intent.putExtra("HubAutoRotate", autoRotation);
            intent.putExtra("HubOrientation", orientation);
            intent.putExtra("HubLink", link);
            // Keep the actual route selected by auto discovery across activity
            // recreation (including a sensor rotation reconnect).  The requested
            // route may be "auto", but the streaming profile must know whether it
            // is USB, LAN/Wi-Fi, or a remote tunnel.
            intent.putExtra("HubRouteType", resolvedRoute);
            intent.putExtra("HubPreparedWidth", ready.optInt("width", 0));
            intent.putExtra("HubPreparedHeight", ready.optInt("height", 0));
            intent.putExtra("HubPreparedFps", ready.optInt("fps", 0));
            if (tablet) {
                intent.putExtra("HubTabletRequestedFps", prepare.getInt("refreshRate"));
                if (HubTransportPolicy.wireless(resolvedRoute))
                    intent.putExtra("HubTabletFpsLimit", wirelessCap != 0 ? wirelessCap :
                            prepare.getInt("refreshRate") > 60 ? 90 : 60);
            }
            intent.putExtra("HubPreparedDegraded", ready.optBoolean("degraded", false));
            intent.putExtra(
                    "HubSupportedDisplayModes",
                    ready.optJSONArray("supportedModes") == null
                            ? "[]"
                            : ready.getJSONArray("supportedModes").toString());
            intent.putExtra(
                    "HubNativeWidth", ready.optInt("nativeWidth", ready.optInt("width", 0)));
            intent.putExtra(
                    "HubNativeHeight", ready.optInt("nativeHeight", ready.optInt("height", 0)));
            intent.putExtra("HubCustomResolution", targetWidth > 0);
            JSONObject capabilities = selectedInfo.optJSONObject("capabilities");
            intent.putExtra(
                    "HubSupportsResolution",
                    capabilities != null && capabilities.optBoolean("streamResolution"));
            intent.putExtra("HubLeaseId", leaseId);
            intent.putExtra("HubClientId", store.clientId());
            intent.putExtra("HubRequestId", requestId);
            intent.putExtra("HubConnectionStartedAt", started);
            store.put("lastMode", mode);
            store.put("lastLink", link);
            checkCancelled();
            android.util.Log.i(
                    "HubConnection",
                    "prepare-ready mode="
                            + mode
                            + " elapsedMs="
                            + (SystemClock.elapsedRealtime() - started));
            logPhase(started, "intent-delivered");
            progress.update("电脑已就绪，正在建立视频连接…");
            if (tablet && preparedLease != null) {
                preparedLease.prepareTabletMode(prepare, ready, targetWidth > 0, wirelessCap);
                if (!reusingLease && ready.optInt("width") > 0 && ready.optInt("height") > 0
                        && !HubStreamResolution.matchesPanel(ready.optInt("width"), ready.optInt("height"),
                                prepare.optInt("width"), prepare.optInt("height")))
                    intent.putExtra("HubTabletAspectMismatch", true);
            }
            delivered = true;
            return intent;
        } catch (Exception error) {
            if (cancelled) throw new CancellationException("已取消连接，电脑显示正在还原。");
            if (!discovering || error instanceof CancellationException) throw error;
            if (error instanceof InterruptedException) throw new CancellationException("已取消连接。");
            checkCancelled();
            logPhase(started, feedback.failurePhase());
            throw feedback.failure(error);
        } finally {
            activeHttp = null;
            if (!delivered) {
                Thread.interrupted();
                if (activeControl != null && !jobId.isEmpty())
                    try {
                        activeControl.request("jobs/" + jobId + "/cancel", new JSONObject());
                    } catch (Exception ignored) {
                    }
                if (reconnect != null) reconnect.abandon();
                else if (submitted)
                    HubSessionLease.endPrepared(activity, selectedHost, leaseId, mode, requestId);
                if (activeControl != null && !requestId.isEmpty())
                    try {
                        activeControl.request(
                                "requests/" + requestId + "/respond",
                                new JSONObject()
                                        .put("clientId", store.clientId())
                                        .put("action", "failed")
                                        .put("message", cancelled ? "平板已取消连接" : "平板连接未完成"));
                    } catch (Exception ignored) {
                    }
            }
        }
    }

    // A short job may have reached cleanup before the first poll. The host's stages run in order.
    private static final String[] HOST_STAGES = {"queued", "checking", "display", "engine", "capture", "negotiate"};

    private static String lastHostStage(String stage, JSONObject durations) {
        if (HubConnectionFeedback.hostStep(stage) != Step.WAIT || durations == null) return stage;
        for (int i = HOST_STAGES.length - 1; i >= 0; i--)
            if (durations.has(HOST_STAGES[i])) return HOST_STAGES[i];
        return "";
    }

    private void saveJobStages(JSONObject input) throws org.json.JSONException {
        JSONObject safe = new JSONObject();
        for (String key : HOST_STAGES) if (input.has(key)) safe.put(key, input.optLong(key, -1));
        for (String key : new String[]{"cleanup", "failed", "cancelled", "ready"})
            if (input.has(key)) safe.put(key, input.optLong(key, -1));
        HubSessionDiagnostics.hostStages(activity, safe);
    }

    private void awaitRemoteDrain(HubControlClient control) throws Exception {
        JSONObject remote = selectedInfo.optJSONObject("remote");
        if (remote == null || !Boolean.FALSE.equals(remote.opt("streaming"))
                || !(remote.optBoolean("backendReleasePending") || remote.optBoolean("backendBusy"))) return;
        // Status alone cannot authorize a cancel. Only poll the verified PC until
        // it positively reports idle, or fail without submitting a second job.
        feedback.start(Step.DRAIN);
        HubConnectBudget budget = new HubConnectBudget(6000, () -> cancelled);
        try {
            HubSessionDrain.awaitIdle(() -> {
                checkCancelled();
                JSONObject fresh = control.probeInfo(budget.remaining(3000));
                checkCancelled();
                if (!store.get("deviceId", "").equals(fresh.optString("deviceId")))
                    throw new HubTransportProbe.WrongComputer();
                if (fresh.optBoolean("connectionsPaused"))
                    throw feedback.issue("电脑已暂停接收连接，请在电脑端恢复接收后重试。");
                JSONObject current = fresh.optJSONObject("remote");
                if (current == null || !Boolean.TRUE.equals(current.opt("healthy"))
                        || !(current.opt("streaming") instanceof Boolean)
                        || !(current.opt("backendBusy") instanceof Boolean)
                        || !(current.opt("backendReleasePending") instanceof Boolean))
                    throw feedback.issue("电脑在线，但无法确认串流引擎已就绪，请检查电脑端状态后重试。");
                selectedInfo = fresh;
                if (current.optBoolean("streaming")) feedback.requireAvailable(current);
                return !current.optBoolean("backendReleasePending") && !current.optBoolean("backendBusy");
            }, budget::waitForRetry);
        } catch (HubSessionDrain.StillBusy busy) {
            feedback.requireAvailable(selectedInfo.optJSONObject("remote"));
        }
    }

    private void awaitPreviousStop(long started) throws InterruptedException, IOException {
        progress.update("正在等待上次连接结束…");
        long waitStart = System.nanoTime();
        HubStopStage previous = HubStopStage.NATIVE;
        while (!Game.awaitHubConnectionStop(100)) {
            checkCancelled();
            HubStopStage stage = Game.hubStopStage();
            if (stage != previous) {
                previous = stage;
                if (stage == HubStopStage.TABLET_QUIT) {
                    logPhase(started, "previous-stop-quit");
                    progress.update("正在关闭上次副屏视频…");
                } else if (stage == HubStopStage.TABLET_END) {
                    logPhase(started, "previous-stop-tablet");
                    progress.update("正在等电脑确认上次副屏已结束…");
                } else if (stage == HubStopStage.REMOTE_END) {
                    logPhase(started, "previous-stop-remote");
                    progress.update("正在等电脑确认上次远控已结束…");
                }
            }
            // Only session/end has this retry budget. Native stop and media quit share the original deadline.
            boolean leaseEnd = stage == HubStopStage.REMOTE_END || stage == HubStopStage.TABLET_END;
            long budgetMs = 5000L + (leaseEnd
                    ? HubSessionLease.END_ATTEMPTS * HubControlClient.SESSION_END_TIMEOUT_MS : 0);
            if (System.nanoTime() - waitStart >= TimeUnit.MILLISECONDS.toNanos(budgetMs)
                    && Game.isHubConnectionStopping()) {
                logPhase(started, "previous-stop-timeout");
                throw new IOException(HubConnectionFeedback.stopTimeout(leaseEnd, stage == HubStopStage.TABLET_QUIT));
            }
        }
        checkCancelled();
        logPhase(started, "previous-stop-complete");
    }

    private void logPhase(long started, String phase) {
        HubSessionDiagnostics.phase(activity, phase, SystemClock.elapsedRealtime() - started);
        android.util.Log.i(
                "HubConnection",
                "phase=" + phase + " elapsedMs=" + (SystemClock.elapsedRealtime() - started));
    }

    private void saveMediaCertificate(String mode, X509Certificate certificate) throws Exception {
        synchronized (HubStore.class) {
            checkCancelled();
            if (!bindingRevision.equals(store.get("bindingRevision", "")))
                throw new CancellationException("电脑绑定已改变，请重新连接。");
            store.put(
                    certKey(mode), Base64.encodeToString(certificate.getEncoded(), Base64.NO_WRAP));
        }
    }
}
