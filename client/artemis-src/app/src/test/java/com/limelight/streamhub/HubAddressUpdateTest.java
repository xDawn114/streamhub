package com.limelight.streamhub;

import android.app.Activity;
import com.limelight.streamhub.networking.EmbeddedNetwork;
import com.limelight.streamhub.networking.EmbeddedVpnService;
import android.content.Context;
import android.content.SharedPreferences;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

/** Real pinned HTTPS on loopback; no installed host or physical network is contacted. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE, application = android.app.Application.class)
public class HubAddressUpdateTest {
    private static final HubStore.InvitationCodec CODEC = new HubStore.InvitationCodec() {
        public String seal(String value) { return "sealed:" + value; }
        public String open(String value) { return value.substring(7); }
    };
    private Activity activity;
    private SharedPreferences preferences;
    private HubStore store;

    @Before public void prepare() {
        activity = Robolectric.buildActivity(Activity.class).setup().get();
        preferences = activity.getSharedPreferences("streamhub-device", Context.MODE_PRIVATE);
        preferences.edit().clear().commit();
        activity.getSharedPreferences("streamhub-session-cleanup", Context.MODE_PRIVATE)
                .edit().clear().commit();
        store = new HubStore(activity, CODEC);
    }

    static final class Endpoint implements AutoCloseable {
        final SSLServerSocket listener;
        final String pin;
        final ExecutorService worker = Executors.newSingleThreadExecutor();
        final CountDownLatch requested = new CountDownLatch(1);
        final CountDownLatch respond = new CountDownLatch(1);
        Future<?> serving;

        Endpoint() throws Exception {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            KeyPair key = generator.generateKeyPair();
            X500Name name = new X500Name("CN=Address update loopback");
            long now = System.currentTimeMillis();
            X509Certificate cert = new JcaX509CertificateConverter().getCertificate(
                    new JcaX509v3CertificateBuilder(name, BigInteger.valueOf(now),
                            new Date(now - 60000), new Date(now + 3600000), name, key.getPublic())
                            .build(new JcaContentSignerBuilder("SHA256withRSA").build(key.getPrivate())));
            pin = HubControlClient.hex(MessageDigest.getInstance("SHA-256").digest(cert.getEncoded()));
            KeyStore keys = KeyStore.getInstance(KeyStore.getDefaultType());
            keys.load(null, null);
            keys.setKeyEntry("test", key.getPrivate(), "test".toCharArray(),
                    new java.security.cert.Certificate[] {cert});
            KeyManagerFactory manager = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            manager.init(keys, "test".toCharArray());
            SSLContext tls = SSLContext.getInstance("TLS");
            tls.init(manager.getKeyManagers(), null, null);
            listener = (SSLServerSocket) tls.getServerSocketFactory().createServerSocket(
                    0, 1, java.net.InetAddress.getByName("127.0.0.1"));
            listener.setSoTimeout(6000);
        }

        String invitation(String expectedPin) throws Exception {
            String value = new JSONObject().put("v", 1).put("port", listener.getLocalPort())
                    .put("pin", expectedPin).put("token", "A".repeat(64)).toString();
            return android.util.Base64.encodeToString(value.getBytes(StandardCharsets.UTF_8),
                    android.util.Base64.URL_SAFE | android.util.Base64.NO_WRAP);
        }

        void serve(int status, JSONObject body, boolean held) {
            if (!held) respond.countDown();
            serving = worker.submit(() -> {
                try (SSLSocket socket = (SSLSocket) listener.accept()) {
                    socket.setSoTimeout(6000);
                    BufferedReader input = new BufferedReader(new InputStreamReader(
                            socket.getInputStream(), StandardCharsets.US_ASCII));
                    assertEquals("GET /v1/info HTTP/1.1", input.readLine());
                    String line;
                    while ((line = input.readLine()) != null && !line.isEmpty()) { }
                    requested.countDown();
                    assertTrue(respond.await(5, TimeUnit.SECONDS));
                    byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                    socket.getOutputStream().write(("HTTP/1.1 " + status + " Fixture\r\n"
                            + "Content-Type: application/json\r\nConnection: close\r\n"
                            + "Content-Length: " + bytes.length + "\r\n\r\n")
                            .getBytes(StandardCharsets.US_ASCII));
                    socket.getOutputStream().write(bytes);
                    socket.getOutputStream().flush();
                    return null;
                }
            });
        }

        @Override public void close() throws Exception {
            respond.countDown();
            listener.close();
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(7, TimeUnit.SECONDS));
        }
    }

    private void seed(Endpoint endpoint, String pin) throws Exception {
        store.acceptBinding(endpoint.invitation(pin), "192.168.9.20",
                new JSONObject().put("deviceId", "A").put("deviceName", "Computer A"));
        store.put("cert-A-remote", "original-media-pin");
        store.put("fileDeviceKey", "sealed:file-key");
        store.acceptBinding("other-trust", "192.168.9.30", new JSONObject().put("deviceId", "B"));
        store.selectBinding("A");
        store.saveTransport(new HubTransports.Settings("lan", "", ""));
        preferences.edit().putLong("seen-192.168.9.20",
                System.currentTimeMillis() - TimeUnit.DAYS.toMillis(2)).commit();
        assertTrue(store.candidates("auto").isEmpty());
    }

    private HubSessionCoordinator coordinator() {
        HubSessionCoordinator result = new HubSessionCoordinator(activity, message -> { });
        ReflectionHelpers.setField(result, "store", store);
        return result;
    }

    private JSONObject info(String id) throws Exception {
        return new JSONObject().put("success", true).put("deviceId", id).put("deviceName", "Computer A");
    }

    private static final String LAN = "192.168.9.20", REMOTE = "100.70.1.2";

    private final class ProbeFixture implements AutoCloseable {
        String network = "network-a", peer = "A";
        boolean reachable, failHeartbeat, readTimeout, slowConnect;
        int remoteTimeouts;
        long directMs, remoteMs, requiredRemoteMs;
        Runnable afterRemote = () -> {};
        final java.util.List<String> calls = new java.util.ArrayList<>();
        final org.mockito.MockedStatic<HubNetworkStamp> stamp = mockStatic(HubNetworkStamp.class);
        final org.mockito.MockedStatic<HubProbeRace> race = mockStatic(HubProbeRace.class);
        final org.mockito.MockedConstruction<HubControlClient> clients = mockConstruction(
                HubControlClient.class, (client, context) -> {
                    String host = (String)context.arguments().get(0);
                    when(client.probeInfo()).thenReturn(info("A"));
                    when(client.requestHeartbeat(any())).thenAnswer(call -> {
                        if (failHeartbeat) throw new java.net.SocketTimeoutException();
                        return new JSONObject();
                    });
                    doAnswer(call -> {
                        long ms = call.getArgument(0);
                        if (LAN.equals(host)) directMs = ms;
                        if (REMOTE.equals(host)) {
                            remoteMs = ms;
                            afterRemote.run();
                            if (ms < requiredRemoteMs) throw new java.net.SocketTimeoutException();
                        }
                        return respond(host, "normal");
                    }).when(client).probeInfo(anyLong());
                    doAnswer(call -> {
                        assertEquals(LAN, host);
                        long connectMs = call.getArgument(0);
                        assertTrue(connectMs == 500 || connectMs == 200 || connectMs == 160);
                        assertTrue((long)call.getArgument(1) > 3000);
                        if (connectMs == 160) return respond(host, "tcp-miss");
                        return respond(host, connectMs == 200 ? "recent" : "short");
                    }).when(client).probeInfo(anyLong(), anyLong());
                });

        JSONObject respond(String host, String budget) throws Exception {
            if (LAN.equals(host)) {
                calls.add(budget);
                if (readTimeout) throw new java.net.SocketTimeoutException();
                if (!reachable || (slowConnect && !"normal".equals(budget)))
                    throw new HubControlClient.ProbeConnectTimeout(new java.net.SocketTimeoutException());
                return info("A");
            }
            if (LATE.equals(host)) {
                calls.add("late");
                return info("A");
            }
            assertEquals(REMOTE, host);
            calls.add("remote");
            if (remoteTimeouts > 0) {
                remoteTimeouts--;
                throw new java.net.SocketTimeoutException();
            }
            return info(peer);
        }

        void seedRoutes() throws Exception {
            stamp.when(HubNetworkStamp::current).thenAnswer(call -> network);
            stamp.when(() -> HubNetworkStamp.current(any(HubRoutes.class))).thenAnswer(call -> network);
            store.acceptBinding("test-only", LAN, info("A").put("addresses", new JSONArray().put(REMOTE)));
            // Keep the existing route ordering but execute each single-host group on this mock's thread.
            race.when(() -> HubProbeRace.first(anyList(), any(), any(), anyLong())).thenAnswer(call -> {
                String host = call.<java.util.List<String>>getArgument(0).get(0);
                HubProbeRace.Probe<?> probe = call.getArgument(1);
                return new HubProbeRace.Match<>(host, probe.check(host));
            });
        }

        void expect(String... expected) {
            assertEquals(java.util.Arrays.asList(expected), calls);
            calls.clear();
        }

        @Override public void close() {
            clients.close();
            race.close();
            stamp.close();
        }
    }

    @Test public void warmPresenceCanFinishSlowRemoteWithoutExtendingLan() throws Exception {
        try (ProbeFixture f = new ProbeFixture(); var vpn = mockStatic(EmbeddedVpnService.class)) {
            f.seedRoutes();
            vpn.when(EmbeddedVpnService::isTunnelActive).thenReturn(true);
            f.requiredRemoteMs = 4922;
            assertEquals("A", coordinator().check().getString("deviceId"));
            f.expect("normal", "remote");
            assertTrue(f.directMs > 0 && f.directMs <= 2100);
            assertTrue(f.remoteMs >= 4922 && f.remoteMs <= 6000);
            f.reachable = true;
            coordinator().check();
            f.expect("normal");
        }
    }

    @Test public void backgroundBudgetDoesNotChangeColdManualOrUnknownNetwork() throws Exception {
        try (ProbeFixture f = new ProbeFixture(); var vpn = mockStatic(EmbeddedVpnService.class)) {
            f.seedRoutes();
            coordinator().check();
            f.expect("normal", "remote");
            assertTrue(f.remoteMs > 0 && f.remoteMs <= 3500);
            vpn.when(EmbeddedVpnService::isTunnelActive).thenReturn(true);
            f.network = "unknown";
            coordinator().check();
            assertTrue(f.remoteMs > 0 && f.remoteMs <= 3500);
            f.network = "network-a";
            store.saveTransport(new HubTransports.Settings("manual", "", LAN + "," + REMOTE));
            coordinator().check();
            assertTrue(f.remoteMs > 0 && f.remoteMs <= 3500);
            f.expect("normal", "remote", "normal", "remote");
        }
    }

    @Test public void slowWarmPresenceStillRejectsAnotherComputer() throws Exception {
        try (ProbeFixture f = new ProbeFixture(); var vpn = mockStatic(EmbeddedVpnService.class)) {
            f.seedRoutes();
            vpn.when(EmbeddedVpnService::isTunnelActive).thenReturn(true);
            f.peer = "B";
            assertThrows(IOException.class, () -> coordinator().check());
            f.expect("normal", "remote");
            assertEquals("A", store.get("deviceId", ""));
            assertNotEquals(REMOTE, store.get("lastHost", ""));
        }
    }

    @Test public void latePresenceCannotPublishAnAddressOnAnotherNetwork() throws Exception {
        try (ProbeFixture f = new ProbeFixture(); var vpn = mockStatic(EmbeddedVpnService.class)) {
            f.seedRoutes();
            vpn.when(EmbeddedVpnService::isTunnelActive).thenReturn(true);
            String previous = store.get("lastHost", "");
            f.afterRemote = () -> f.network = "network-b";
            assertThrows(java.util.concurrent.CancellationException.class, () -> coordinator().check());
            f.expect("normal", "remote");
            assertEquals(previous, store.get("lastHost", ""));
        }
    }


    @Test public void activeTunnelCapsOnlyTcpAndStillChecksDirectFirst() throws Exception {
        try (ProbeFixture f = new ProbeFixture(); var vpn = mockStatic(EmbeddedVpnService.class)) {
            vpn.when(EmbeddedVpnService::isTunnelActive).thenReturn(true);
            f.seedRoutes();
            assertEquals(REMOTE, connect("auto"));
            f.expect("short", "remote");
            assertEquals(REMOTE, connect("auto"));
            f.expect("tcp-miss", "remote");
            f.reachable = true;
            assertEquals(LAN, connect("auto"));
            assertEquals(LAN, connect("auto"));
            f.expect("tcp-miss", "normal");
        }
    }

    private HubSessionLease.Reconnect recoveryTicket() {
        HubSessionLease.Reconnect ticket = mock(HubSessionLease.Reconnect.class);
        when(ticket.recovering()).thenReturn(true);
        when(ticket.recoveryRemainingMs()).thenReturn(14000L);
        return ticket;
    }

    @Test public void recoveryCapsPreferredLanTcpOnlyWithWarmEligibleFallback() throws Exception {
        try (ProbeFixture f = new ProbeFixture(); var vpn = mockStatic(EmbeddedVpnService.class)) {
            f.seedRoutes();
            f.reachable = true;
            assertEquals(LAN, connect("auto"));
            assertEquals(LAN, connect(coordinator(), "auto", recoveryTicket()));
            vpn.when(EmbeddedVpnService::isTunnelActive).thenReturn(true);
            assertEquals(LAN, connect(coordinator(), "auto", mock(HubSessionLease.Reconnect.class)));
            assertEquals(LAN, connect(coordinator(), "lan", recoveryTicket()));
            f.expect("normal", "normal", "normal", "normal");
            f.reachable = false;
            HubSessionCoordinator wireless = foreground((budget, snapshot) -> java.util.Collections.emptyList());
            assertEquals(REMOTE, connect(wireless, "lan", recoveryTicket()));
            f.expect("short", "remote");
        }
    }

    @Test public void recoveryKeepsPreferredLanFirstAndRetriesOnlyTcpMisses() throws Exception {
        try (ProbeFixture f = new ProbeFixture(); var vpn = mockStatic(EmbeddedVpnService.class)) {
            f.seedRoutes();
            f.reachable = true;
            assertEquals(LAN, connect("auto"));
            vpn.when(EmbeddedVpnService::isTunnelActive).thenReturn(true);
            assertEquals(LAN, connect(coordinator(), "auto", recoveryTicket()));
            f.expect("normal", "short");
            f.slowConnect = true;
            f.remoteTimeouts = 1;
            assertEquals(LAN, connect(coordinator(), "auto", recoveryTicket()));
            f.expect("short", "remote", "normal");
            f.readTimeout = true;
            f.remoteTimeouts = 1;
            assertThrows(RuntimeException.class, () -> connect(coordinator(), "auto", recoveryTicket()));
            f.expect("short", "remote");
        }
    }

    @Test public void recoveryNeverReplaysPreferredLanAfterWrongRemoteIdentity() throws Exception {
        try (ProbeFixture f = new ProbeFixture(); var vpn = mockStatic(EmbeddedVpnService.class)) {
            f.seedRoutes();
            f.reachable = true;
            assertEquals(LAN, connect("auto"));
            vpn.when(EmbeddedVpnService::isTunnelActive).thenReturn(true);
            f.reachable = false;
            f.peer = "B";
            HubSessionCoordinator checker = coordinator();
            assertThrows(RuntimeException.class, () -> connect(checker, "auto", recoveryTicket()));
            f.expect("normal", "short", "remote");
            assertEquals("", checker.selectedHost());
            assertEquals("A", store.get("deviceId", ""));
            assertEquals(LAN, store.get("lastHost", ""));
        }
    }

    @Test public void recentReadTimeoutDoesNotEarnTheTcpMissBudget() throws Exception {
        try (ProbeFixture f = new ProbeFixture(); var vpn = mockStatic(EmbeddedVpnService.class)) {
            vpn.when(EmbeddedVpnService::isTunnelActive).thenReturn(true);
            f.seedRoutes();
            f.readTimeout = true;
            assertEquals(REMOTE, connect("auto"));
            f.readTimeout = false;
            f.reachable = true;
            assertEquals(LAN, connect("auto"));
            f.expect("short", "remote", "recent");
        }
    }

    @Test public void verifiedFallbackStillRetriesSlowDirectIfRemoteGoesAway() throws Exception {
        try (ProbeFixture f = new ProbeFixture(); var vpn = mockStatic(EmbeddedVpnService.class)) {
            vpn.when(EmbeddedVpnService::isTunnelActive).thenReturn(true);
            f.seedRoutes();
            assertEquals(REMOTE, connect("auto"));
            f.reachable = f.slowConnect = true;
            f.remoteTimeouts = 1;
            assertEquals(LAN, connect("auto"));
            f.expect("short", "remote", "tcp-miss", "remote", "normal");
        }
    }

    @Test public void fullDirectListKeepsTheWarmBudgetAndReachableRemoteInAuto() throws Exception {
        try (ProbeFixture f = new ProbeFixture(); var vpn = mockStatic(EmbeddedVpnService.class)) {
            vpn.when(EmbeddedVpnService::isTunnelActive).thenReturn(true);
            f.seedRoutes();
            store.put("hosts", LAN + ",192.168.9.21,192.168.9.22,192.168.9.23,192.168.9.24,"
                    + "192.168.9.25,192.168.9.26,192.168.9.27," + REMOTE);
            assertEquals(REMOTE, connect("auto"));
            f.expect("short", "remote");
        }
    }

    @Test public void warmWirelessUsesOnlyEligibleSavedRemoteAndRespectsExplicitLan() throws Exception {
        try (ProbeFixture f = new ProbeFixture(); var vpn = mockStatic(EmbeddedVpnService.class)) {
            vpn.when(EmbeddedVpnService::isTunnelActive).thenReturn(true);
            f.seedRoutes();
            HubSessionCoordinator.RemoteFallback fallback = (budget, snapshot) -> java.util.Collections.emptyList();
            assertEquals(REMOTE, connect(foreground(fallback), "lan"));
            assertEquals(REMOTE, connect(foreground(fallback), "lan"));
            f.expect("short", "remote", "tcp-miss", "remote");
            assertThrows(RuntimeException.class, () -> connect("lan"));
            f.expect("normal");
            preferences.edit().putLong("seen-" + REMOTE,
                    System.currentTimeMillis() - TimeUnit.DAYS.toMillis(8)).commit();
            f.reachable = true;
            assertEquals(LAN, connect(foreground(fallback), "lan"));
            f.expect("normal");
        }
    }

    @Test public void wirelessRetriesLimitedLanOnceOnStatusOrTunnelTimeout() throws Exception {
        try (ProbeFixture f = new ProbeFixture(); var vpn = mockStatic(EmbeddedVpnService.class)) {
            vpn.when(EmbeddedVpnService::isTunnelActive).thenReturn(true);
            f.reachable = f.slowConnect = true;
            for (var timeout : new HubSessionCoordinator.FallbackTimeout[] {
                    HubSessionCoordinator.FallbackTimeout.status(), HubSessionCoordinator.FallbackTimeout.tunnel()}) {
                f.seedRoutes();
                HubSessionCoordinator checker = foreground((budget, snapshot) -> { throw timeout; });
                assertEquals(LAN, connect(checker, "lan"));
                f.expect("short", "normal");
            }
        }
    }

    @Test public void wirelessFullRetryFailureRetainsTheTunnelTimeoutAndBothProbes() throws Exception {
        try (ProbeFixture f = new ProbeFixture(); var vpn = mockStatic(EmbeddedVpnService.class)) {
            vpn.when(EmbeddedVpnService::isTunnelActive).thenReturn(true);
            f.seedRoutes();
            HubSessionCoordinator checker = foreground((budget, snapshot) -> {
                throw HubSessionCoordinator.FallbackTimeout.status();
            });
            String message = assertThrows(java.io.IOException.class,
                    () -> checker.prepare("tablet", 0, "lan", false)).getMessage();
            f.expect("short", "normal");
            assertTrue(message.startsWith("局域网 / Wi-Fi · 验证绑定"));
            assertTrue(message.contains("异地网络 · 建立异地通道：读取连接账号状态超时"));
            assertFalse(message.contains(LAN));
        }
    }

    @Test public void wirelessDoesNotReplayOnRefusalReadTimeoutExpiryOrNetworkChange() throws Exception {
        try (ProbeFixture f = new ProbeFixture(); var vpn = mockStatic(EmbeddedVpnService.class)) {
            vpn.when(EmbeddedVpnService::isTunnelActive).thenReturn(true);
            f.seedRoutes();
            f.reachable = f.slowConnect = true;
            for (Exception error : new Exception[] {new java.io.IOException("未允许安全连接"),
                    new HubTransportProbe.WrongComputer(), new HubFileRetryPolicy.HttpFailure(403, "denied"),
                    new java.util.concurrent.CancellationException()}) {
                assertThrows(RuntimeException.class,
                        () -> connect(foreground((budget, snapshot) -> { throw error; }), "lan"));
                f.expect("short");
            }
            f.readTimeout = true;
            assertThrows(RuntimeException.class, () -> connect(foreground((budget, snapshot) -> {
                throw HubSessionCoordinator.FallbackTimeout.tunnel();
            }), "lan"));
            f.expect("short");
            f.readTimeout = false;
            assertThrows(RuntimeException.class, () -> connect(foreground((budget, snapshot) -> {
                ReflectionHelpers.setField(budget, "until", System.nanoTime() - 1);
                throw HubSessionCoordinator.FallbackTimeout.status();
            }), "lan"));
            f.expect("short");
            assertThrows(RuntimeException.class, () -> connect(foreground((budget, snapshot) -> {
                f.network = "network-b";
                throw HubSessionCoordinator.FallbackTimeout.tunnel();
            }), "lan"));
            f.expect("short");
        }
    }

    @Test public void laterTunnelTimeoutCannotRepeatTheFullLanRetry() throws Exception {
        try (ProbeFixture f = new ProbeFixture(); var vpn = mockStatic(EmbeddedVpnService.class)) {
            vpn.when(EmbeddedVpnService::isTunnelActive).thenReturn(true);
            f.seedRoutes();
            f.remoteTimeouts = 1;
            assertThrows(RuntimeException.class, () -> connect(foreground((budget, snapshot) -> {
                if (snapshot) return java.util.Collections.emptyList();
                throw HubSessionCoordinator.FallbackTimeout.status();
            }), "lan"));
            f.expect("short", "remote", "normal");
        }
    }

    @Test public void activeTunnelNeverShortensManualBackgroundOrUnknownNetwork() throws Exception {
        try (ProbeFixture f = new ProbeFixture(); var vpn = mockStatic(EmbeddedVpnService.class)) {
            vpn.when(EmbeddedVpnService::isTunnelActive).thenReturn(true);
            f.seedRoutes();
            coordinator().check();
            f.network = "unknown";
            assertEquals(REMOTE, connect("auto"));
            f.network = "network-a";
            store.saveTransport(new HubTransports.Settings("manual", "", LAN + "," + REMOTE));
            assertEquals(REMOTE, connect("auto"));
            f.expect("normal", "remote", "normal", "remote", "normal", "remote");
        }
    }

    @Test public void activeTunnelFallsBackToFullLanOnlyForTransientLoss() throws Exception {
        try (ProbeFixture f = new ProbeFixture(); var vpn = mockStatic(EmbeddedVpnService.class)) {
            vpn.when(EmbeddedVpnService::isTunnelActive).thenReturn(true);
            f.seedRoutes();
            f.peer = "B";
            assertThrows(RuntimeException.class, () -> connect("auto"));
            f.expect("short", "remote");
            f.peer = "A";
            f.remoteTimeouts = 1;
            assertThrows(RuntimeException.class, () -> connect("auto"));
            f.expect("short", "remote", "normal");
            f.readTimeout = true;
            f.remoteTimeouts = 1;
            assertThrows(RuntimeException.class, () -> connect("auto"));
            f.expect("short", "remote");
            f.readTimeout = false;
            f.reachable = f.slowConnect = true;
            f.remoteTimeouts = 1;
            assertEquals(LAN, connect("auto"));
            f.expect("short", "remote", "normal");
        }
    }

    @Test public void onlyRecentAuthenticatedFallbackShortensTheNextAutoLanConnect() throws Exception {
        try (ProbeFixture f = new ProbeFixture()) {
            f.seedRoutes();
            f.peer = "B";
            assertThrows(java.io.IOException.class, () -> coordinator().check());
            f.peer = "A";
            assertEquals(REMOTE, connect("auto"));
            f.expect("normal", "remote", "normal", "remote");
            coordinator().check();
            f.expect("normal", "remote");
            assertEquals(REMOTE, connect("auto"));
            f.expect("short", "remote");
            f.reachable = true;
            assertEquals(LAN, connect("auto"));
            assertEquals(LAN, connect("auto"));
            f.expect("short", "normal");
        }
    }

    @Test public void recentLanShortTcpTimeoutGetsFullRetryBeforeRemoteFallback() throws Exception {
        try (ProbeFixture f = new ProbeFixture()) {
            f.seedRoutes();
            f.peer = "B";
            assertThrows(java.io.IOException.class, () -> coordinator().check());
            f.peer = "A";
            assertEquals(REMOTE, connect("auto"));
            f.expect("normal", "remote", "normal", "remote");
            coordinator().check();
            f.expect("normal", "remote");
            assertEquals(REMOTE, connect("auto"));
            f.expect("short", "remote");
            f.reachable = true;
            f.slowConnect = true;
            f.remoteTimeouts = 1;
            assertEquals(LAN, connect("auto"));
            f.expect("short", "remote", "normal");
        }
    }
    @Test public void networkTransportBindingAndExpiryInvalidateTheShortConnect() throws Exception {
        try (ProbeFixture f = new ProbeFixture()) {
            f.seedRoutes();
            coordinator().check();
            f.network = "network-b";
            store.mergeAddresses(new JSONArray().put(LAN), REMOTE);
            assertEquals(REMOTE, connect("auto"));
            f.expect("normal", "remote", "normal", "remote");
            store.saveTransport(new HubTransports.Settings("tailscale", "", ""));
            assertEquals(REMOTE, connect("auto"));
            f.expect("normal", "remote");
            store.put("bindingRevision", "changed");
            assertEquals(REMOTE, connect("auto"));
            f.expect("normal", "remote");
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMinutes(3));
            assertEquals(REMOTE, connect("auto"));
            f.expect("normal", "remote");
            f.network = "unknown";
            assertEquals(REMOTE, connect("auto"));
            assertEquals(REMOTE, connect("auto"));
            f.expect("normal", "remote", "normal", "remote");
        }
    }

    private String switchVideo(String host, long heartbeatAgeSeconds) throws Exception {
        return switchVideo(host, heartbeatAgeSeconds, () -> {});
    }

    private String switchVideo(String host, long heartbeatAgeSeconds, Runnable beforeSecondBeat) throws Exception {
        // Drive the heartbeat synchronously so the test clock controls the age of its reply.
        HubSessionLease lease = ReflectionHelpers.callConstructor(HubSessionLease.class,
                ReflectionHelpers.ClassParameter.from(Context.class, activity),
                ReflectionHelpers.ClassParameter.from(String.class, host),
                ReflectionHelpers.ClassParameter.from(String.class, "switch-lease"),
                ReflectionHelpers.ClassParameter.from(String.class, "remote"),
                ReflectionHelpers.ClassParameter.from(String.class, ""),
                ReflectionHelpers.ClassParameter.from(long.class, android.os.SystemClock.elapsedRealtime()));
        ReflectionHelpers.setField(lease, "store", store);
        try {
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMinutes(3));
            ReflectionHelpers.callInstanceMethod(lease, "heartbeat");
            beforeSecondBeat.run();
            ReflectionHelpers.callInstanceMethod(lease, "heartbeat");
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(heartbeatAgeSeconds));
            HubSessionLease.Reconnect next = lease.offerReconnect(lease.startupTrace());
            next.nativeStopped();
            HubSessionCoordinator checker = new HubSessionCoordinator(activity, message -> {
                if (message.startsWith("已选择 ")) throw new java.util.concurrent.CancellationException();
            });
            ReflectionHelpers.setField(checker, "store", store);
            assertThrows(java.util.concurrent.CancellationException.class,
                    () -> checker.prepare("remote", 0, "auto", false, "", next, 1280, 770, 60));
            return checker.selectedHost();
        } finally {
            lease.end();
        }
    }

    @Test public void liveRemoteHeartbeatKeepsShortLanConnectForVideoSwitchOnly() throws Exception {
        try (ProbeFixture f = new ProbeFixture()) {
            f.seedRoutes();
            coordinator().check();
            f.expect("normal", "remote");
            assertEquals(REMOTE, switchVideo(REMOTE, 1));
            f.expect("short", "remote");
            f.reachable = true;
            assertEquals(LAN, switchVideo(REMOTE, 1));
            f.expect("short");
        }
    }

    @Test public void oldHeartbeatOtherDestinationOrChangedNetworkKeepsFullLanConnect() throws Exception {
        try (ProbeFixture f = new ProbeFixture()) {
            f.seedRoutes();
            coordinator().check();
            f.expect("normal", "remote");
            assertEquals(REMOTE, switchVideo(REMOTE, 1, () -> f.failHeartbeat = true));
            f.expect("normal", "remote");
            f.failHeartbeat = false;
            assertEquals(REMOTE, switchVideo(REMOTE, 10));
            f.expect("normal", "remote");
            assertEquals(REMOTE, switchVideo(LAN, 1));
            f.expect("normal", "remote");
            f.network = "network-b";
            store.mergeAddresses(new JSONArray().put(LAN), REMOTE);
            assertEquals(REMOTE, switchVideo(REMOTE, 1));
            f.expect("normal", "remote");
        }
    }

    @Test public void wirelessUsesRecentFallbackAndRenewsItOnlyAfterVerification() throws Exception {
        try (ProbeFixture f = new ProbeFixture()) {
            f.seedRoutes();
            assertEquals(REMOTE, connect("auto"));
            HubSessionCoordinator.RemoteFallback fallback = (budget, allowSnapshot) -> {
                assertTrue(allowSnapshot);
                return java.util.Collections.emptyList();
            };
            assertEquals(REMOTE, connect(foreground(fallback), "lan"));
            assertEquals(REMOTE, connect(foreground(fallback), "lan"));
            f.expect("normal", "remote", "short", "remote", "short", "remote");
            f.peer = "B";
            assertThrows(RuntimeException.class, () -> connect(foreground(fallback), "lan"));
            f.reachable = true;
            assertEquals(LAN, connect(foreground(fallback), "lan"));
            f.expect("short", "remote", "normal");
        }
    }

    @Test public void wirelessKeepsLanPriorityAndFullBudgetWithoutEligibleRemote() throws Exception {
        try (ProbeFixture f = new ProbeFixture()) {
            f.seedRoutes();
            HubSessionCoordinator.RemoteFallback fallback = (budget, allowSnapshot) -> {
                throw new AssertionError("reachable LAN must win");
            };
            assertEquals(REMOTE, connect("auto"));
            f.reachable = true;
            assertEquals(LAN, connect(foreground(fallback), "lan"));
            f.expect("normal", "remote", "short");
            f.reachable = false;
            assertEquals(REMOTE, connect("auto"));
            store.put("hosts", LAN);
            f.reachable = true;
            assertEquals(LAN, connect(foreground(fallback), "lan"));
            f.expect("normal", "remote", "normal");
        }
    }

    @Test public void explicitAndManualRoutesNeverUseTheShortConnect() throws Exception {
        try (ProbeFixture f = new ProbeFixture()) {
            f.seedRoutes();
            coordinator().check();
            f.reachable = true;
            assertEquals(LAN, connect("lan"));
            f.expect("normal", "remote", "normal");
            f.reachable = false;
            coordinator().check();
            f.reachable = true;
            coordinator().updateAddress(LAN);
            f.expect("normal", "remote", "normal");
            store.saveTransport(new HubTransports.Settings("manual", "", LAN + "," + REMOTE));
            f.reachable = false;
            coordinator().check();
            assertEquals(REMOTE, connect("auto"));
            f.expect("normal", "remote", "normal", "remote");
        }
    }

    @Test public void failedRemoteOrMissingCandidateRestoresNormalConnect() throws Exception {
        try (ProbeFixture f = new ProbeFixture()) {
            f.seedRoutes();
            coordinator().check();
            f.peer = "B";
            assertThrows(RuntimeException.class, () -> connect("auto"));
            f.expect("normal", "remote", "short", "remote");
            f.peer = "A";
            assertEquals(REMOTE, connect("auto"));
            store.put("hosts", LAN);
            f.reachable = true;
            assertEquals(LAN, connect("auto"));
            f.expect("normal", "remote", "normal");
        }
    }

    private static final String LATE = "100.70.1.3";

    private EmbeddedNetwork.Status tunnelStatus(String state, boolean peerVisible) throws Exception {
        JSONObject json = new JSONObject().put("BackendState", state)
                .put("TailscaleIPs", new JSONArray().put("100.70.1.1"));
        if (peerVisible) json.put("Peer", new JSONObject().put("pc", new JSONObject()
                .put("Online", true).put("OS", "windows").put("TailscaleIPs", new JSONArray().put(LATE))));
        return ReflectionHelpers.callConstructor(EmbeddedNetwork.Status.class,
                ReflectionHelpers.ClassParameter.from(JSONObject.class, json),
                ReflectionHelpers.ClassParameter.from(HubTransports.Settings.class, store.transport()),
                ReflectionHelpers.ClassParameter.from(String.class, store.get("transportRevision", "")));
    }

    @Test public void coldTunnelTriesSavedPeerAtRunningThenWaitsForLatePeerOnRefresh() throws Exception {
        try (ProbeFixture f = new ProbeFixture(); var vpn = mockStatic(EmbeddedVpnService.class)) {
            f.seedRoutes();
            f.remoteTimeouts = 1;
            HubActivity hub = Robolectric.buildActivity(HubActivity.class).get();
            EmbeddedNetwork network = mock(EmbeddedNetwork.class);
            ReflectionHelpers.setField(hub, "network", network);
            int[] polls = {0};
            doAnswer(call -> {
                int poll = ++polls[0];
                call.<EmbeddedNetwork.Callback>getArgument(0).complete(
                        tunnelStatus(poll == 1 ? "Starting" : "Running", poll >= 4), null);
                return null;
            }).when(network).status(any());
            HubSessionCoordinator checker = foreground((budget, snapshot) -> {
                vpn.when(EmbeddedVpnService::isTunnelActive).thenReturn(true);
                HubActivity.FallbackWait pending = new HubActivity.FallbackWait();
                pending.budget = budget;
                pending.trySavedFirst = snapshot;
                hub.awaitFallbackPeers(pending);
                assertNull(pending.error);
                assertEquals(snapshot ? 2 : 4, polls[0]);
                return pending.hosts;
            });
            assertEquals(LATE, connect(checker, "lan"));
            f.expect("normal", "remote", "late");
        }
    }

    private HubSessionCoordinator foreground(HubSessionCoordinator.RemoteFallback fallback) {
        HubSessionCoordinator checker = new HubSessionCoordinator(activity, message -> { }, fallback);
        ReflectionHelpers.setField(checker, "store", store);
        return checker;
    }

    @Test public void savedTargetLeadsFirstTunnelRoundEvenBehindEightOtherPeers() throws Exception {
        try (ProbeFixture f = new ProbeFixture()) {
            f.seedRoutes();
            HubSessionCoordinator checker = foreground((budget, snapshot) -> {
                assertTrue(snapshot);
                return java.util.Arrays.asList(LATE, "100.70.1.4", "100.70.1.5", "100.70.1.6",
                        "100.70.1.7", "100.70.1.8", "100.70.1.9", "100.70.1.10", REMOTE);
            });
            assertEquals(REMOTE, connect(checker, "lan"));
            f.expect("normal", "remote");
        }
    }

    @Test public void savedAddressCanRunImmediatelyAndRetryStillDiscoversLatePeer() throws Exception {
        try (ProbeFixture f = new ProbeFixture()) {
            f.seedRoutes();
            f.remoteTimeouts = 2;
            java.util.List<Boolean> snapshots = new java.util.ArrayList<>();
            HubSessionCoordinator checker = foreground((budget, allowSnapshot) -> {
                snapshots.add(allowSnapshot);
                return snapshots.size() == 1 ? java.util.Collections.emptyList()
                        : java.util.Collections.singletonList(LATE);
            });
            assertEquals(LATE, connect(checker, "auto"));
            assertEquals(java.util.Arrays.asList(true, false), snapshots);
            f.expect("normal", "remote", "remote", "late");
        }
    }

    @Test public void expiredRemoteAddressRequiresDiscoveryOnFirstFallback() throws Exception {
        try (ProbeFixture f = new ProbeFixture()) {
            f.seedRoutes();
            preferences.edit().putLong("seen-" + REMOTE,
                    System.currentTimeMillis() - TimeUnit.DAYS.toMillis(8)).commit();
            HubSessionCoordinator checker = foreground((budget, allowSnapshot) -> {
                assertFalse(allowSnapshot);
                return java.util.Collections.singletonList(LATE);
            });
            assertEquals(LATE, connect(checker, "auto"));
            f.expect("normal", "late");
        }
    }

    @Test public void snapshotNeverAcceptsAnotherDeviceOrRetriesIdentityFailure() throws Exception {
        try (ProbeFixture f = new ProbeFixture()) {
            f.seedRoutes();
            f.remoteTimeouts = 1;
            f.peer = "B";
            HubSessionCoordinator checker = foreground((budget, allowSnapshot) -> {
                assertTrue(allowSnapshot);
                return java.util.Collections.emptyList();
            });
            assertThrows(RuntimeException.class, () -> connect(checker, "auto"));
            assertEquals("", checker.selectedHost());
            assertEquals("A", store.get("deviceId", ""));
            f.expect("normal", "remote", "remote");
        }
    }

    @Test public void cancellationDuringDiscoveryStopsTheSavedProbe() throws Exception {
        try (ProbeFixture f = new ProbeFixture()) {
            f.seedRoutes();
            f.remoteTimeouts = 1;
            java.util.concurrent.atomic.AtomicReference<HubSessionCoordinator> active =
                    new java.util.concurrent.atomic.AtomicReference<>();
            active.set(foreground((budget, allowSnapshot) -> {
                active.get().cancel();
                return java.util.Collections.singletonList(LATE);
            }));
            assertThrows(java.util.concurrent.CancellationException.class,
                    () -> connect(active.get(), "auto"));
            f.expect("normal", "remote");
        }
    }

    private String connect(String route) {
        return connect(coordinator(), route);
    }

    private String connect(HubSessionCoordinator checker, String route) {
        return connect(checker, route, null);
    }

    private String connect(HubSessionCoordinator checker, String route, HubSessionLease.Reconnect reconnect) {
        ReflectionHelpers.callInstanceMethod(checker, "findControl",
                ReflectionHelpers.ClassParameter.from(String.class, route),
                ReflectionHelpers.ClassParameter.from(boolean.class, true),
                ReflectionHelpers.ClassParameter.from(HubSessionLease.Reconnect.class, reconnect));
        return checker.selectedHost();
    }

    private org.mockito.MockedStatic<HubRoutes> loopbackFixture() {
        // Only tests admit loopback through IPv4 validation; TLS and device checks stay real.
        org.mockito.MockedStatic<HubRoutes> routes = mockStatic(HubRoutes.class, CALLS_REAL_METHODS);
        routes.when(() -> HubRoutes.isUsableIpv4("127.0.0.1")).thenReturn(true);
        return routes;
    }

    @Test public void statusSeparatesStaleAddressesFromUnavailableChannelWithoutProbing() throws Exception {
        try (Endpoint endpoint = new Endpoint()) {
            seed(endpoint, endpoint.pin);
            Map<String, ?> before = new HashMap<>(preferences.getAll());
            IOException stale = assertThrows(IOException.class, () -> coordinator().checkStatus());
            assertTrue(stale.getMessage(), stale.getMessage().contains("已过期或不适用于当前网络"));
            assertFalse(stale.getMessage().contains("192.168"));
            assertEquals(before, preferences.getAll());

            store.put("hosts", "100.70.1.2");
            IOException excluded = assertThrows(IOException.class, () -> coordinator().checkStatus());
            assertTrue(excluded.getMessage(), excluded.getMessage().contains("没有可用地址"));
        }
    }

    @Test public void expiredAddressCanBeUpdatedWithoutRebindingOrTouchingOtherComputer() throws Exception {
        try (Endpoint endpoint = new Endpoint(); var routes = loopbackFixture()) {
            seed(endpoint, endpoint.pin);
            Map<String, ?> before = new HashMap<>(preferences.getAll());
            endpoint.serve(200, info("A"), false);
            HubSessionCoordinator checker = coordinator();
            checker.updateAddress("127.0.0.1");
            endpoint.serving.get(7, TimeUnit.SECONDS);
            assertEquals("127.0.0.1", checker.selectedHost());
            assertEquals("127.0.0.1", store.get("hosts", ""));
            assertEquals("127.0.0.1", store.get("lastHost", ""));
            for (String key : new String[] {"invitation", "bindingRevision", "cert-A-remote",
                    "fileDeviceKey", "savedBindingsV1", "transport", "transportRevision"})
                assertEquals(key, before.get(key), preferences.getAll().get(key));
            assertTrue(preferences.getLong("seen-127.0.0.1", 0) > 0);
            store.selectBinding("B");
            assertEquals("other-trust", store.invitation());
            assertEquals("192.168.9.30", store.get("lastHost", ""));
        }
    }

    @Test public void discoveryWaitsForAuthenticatedResponseAfterPollingDeadline() throws Exception {
        try (Endpoint endpoint = new Endpoint(); var routes = loopbackFixture()) {
            seed(endpoint, endpoint.pin);
            Map<String, ?> before = new HashMap<>(preferences.getAll());
            endpoint.serve(200, info("A"), true);
            ExecutorService responder = Executors.newSingleThreadExecutor();
            try {
                Future<?> response = responder.submit(() -> {
                    assertTrue(endpoint.requested.await(5, TimeUnit.SECONDS));
                    Thread.sleep(3400);
                    endpoint.respond.countDown();
                    return null;
                });
                HubSessionCoordinator checker = coordinator();
                checker.updateAddress("127.0.0.1");
                response.get(7, TimeUnit.SECONDS);
                endpoint.serving.get(7, TimeUnit.SECONDS);
                assertEquals("127.0.0.1", checker.selectedHost());
                for (String key : new String[] {"invitation", "bindingRevision", "cert-A-remote",
                        "fileDeviceKey", "savedBindingsV1", "transportRevision"})
                    assertEquals(key, before.get(key), preferences.getAll().get(key));
            } finally {
                responder.shutdownNow();
                assertTrue(responder.awaitTermination(7, TimeUnit.SECONDS));
            }
        }
    }

    @Test public void onlyTcpTimeoutCanEarnAnotherDirectAttempt() throws Exception {
        try (Endpoint endpoint = new Endpoint()) {
            HubControlClient client = new HubControlClient("127.0.0.1", endpoint.invitation(endpoint.pin));
            okhttp3.OkHttpClient http = ReflectionHelpers.getField(client, "client");
            javax.net.SocketFactory sockets = mock(javax.net.SocketFactory.class);
            java.util.List<Integer> limits = new java.util.ArrayList<>();
            when(sockets.createSocket()).thenAnswer(call -> new java.net.Socket() {
                @Override public void connect(java.net.SocketAddress address, int timeout)
                        throws java.io.IOException {
                    limits.add(timeout);
                    throw new java.net.SocketTimeoutException();
                }
            });
            ReflectionHelpers.setField(client, "client", http.newBuilder().socketFactory(sockets).build());
            for (int cap : new int[]{500, 200, 160})
                assertThrows(HubControlClient.ProbeConnectTimeout.class, () -> client.probeInfo(cap, 4000));
            assertEquals(java.util.Arrays.asList(500, 200, 160), limits);
            ReflectionHelpers.setField(client, "client", http);
            endpoint.serve(200, info("A"), true);
            java.io.IOException error = assertThrows(java.io.IOException.class, () -> client.probeInfo(200, 1000));
            assertEquals(0, endpoint.requested.getCount());
            assertFalse(error instanceof HubControlClient.ProbeConnectTimeout);
        }
    }

    @Test public void tlsHandshakeTimeoutNeverEarnsFastLanRetry() throws Exception {
        try (Endpoint endpoint = new Endpoint()) {
            Future<?> stalledHandshake = endpoint.worker.submit(() -> {
                try (SSLSocket socket = (SSLSocket) endpoint.listener.accept()) {
                    endpoint.requested.countDown();
                    assertTrue(endpoint.respond.await(3, TimeUnit.SECONDS));
                }
                return null;
            });
            HubControlClient client = new HubControlClient("127.0.0.1", endpoint.invitation(endpoint.pin));
            try {
                java.io.IOException error = assertThrows(java.io.IOException.class,
                        () -> client.probeInfo(200, 1000));
                assertTrue(endpoint.requested.await(2, TimeUnit.SECONDS));
                assertFalse(error instanceof HubControlClient.ProbeConnectTimeout);
            } finally {
                endpoint.respond.countDown();
                stalledHandshake.get(3, TimeUnit.SECONDS);
            }
        }
    }
    @Test public void quickConnectStillWaitsForThePinnedResponse() throws Exception {
        try (Endpoint endpoint = new Endpoint()) {
            endpoint.serve(200, info("A"), true);
            HubControlClient client = new HubControlClient("127.0.0.1", endpoint.invitation(endpoint.pin));
            ExecutorService caller = Executors.newSingleThreadExecutor();
            try {
                Future<JSONObject> response = caller.submit(() -> client.probeInfo(200, 4000));
                assertTrue(endpoint.requested.await(3, TimeUnit.SECONDS));
                Thread.sleep(850);
                endpoint.respond.countDown();
                assertEquals("A", response.get(5, TimeUnit.SECONDS).getString("deviceId"));
                endpoint.serving.get(5, TimeUnit.SECONDS);
                assertThrows(java.io.IOException.class, () -> client.probeInfo(0, 4000));
            } finally {
                caller.shutdownNow();
                assertTrue(caller.awaitTermination(7, TimeUnit.SECONDS));
            }
        }
    }

    @Test public void backgroundPollingKeepsItsShortDeadline() throws Exception {
        try (Endpoint endpoint = new Endpoint()) {
            endpoint.serve(200, info("A"), true);
            HubControlClient client = new HubControlClient("127.0.0.1", endpoint.invitation(endpoint.pin));
            long started = System.nanoTime();
            assertThrows(java.io.InterruptedIOException.class, client::probeInfo);
            assertEquals(0, endpoint.requested.getCount());
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 4500);
            client.cancel();
        }
    }

    @Test public void discoveryHonorsTheRemainingCallerBudget() throws Exception {
        try (Endpoint endpoint = new Endpoint()) {
            endpoint.serve(200, info("A"), true);
            HubControlClient client = new HubControlClient("127.0.0.1", endpoint.invitation(endpoint.pin));
            long started = System.nanoTime();
            assertThrows(java.io.InterruptedIOException.class, () -> client.probeInfo(700));
            assertEquals(0, endpoint.requested.getCount());
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 2000);
            assertThrows(java.io.IOException.class, () -> client.probeInfo(0));
            client.cancel();
        }
    }

    @Test public void cancellingAnActiveDiscoveryPreservesBindings() throws Exception {
        try (Endpoint endpoint = new Endpoint(); var routes = loopbackFixture()) {
            seed(endpoint, endpoint.pin);
            Map<String, ?> before = new HashMap<>(preferences.getAll());
            endpoint.serve(200, info("A"), true);
            HubSessionCoordinator checker = coordinator();
            ExecutorService caller = Executors.newSingleThreadExecutor();
            try {
                Future<?> checking = caller.submit(() -> {
                    try (var workerRoutes = loopbackFixture()) {
                        return checker.updateAddress("127.0.0.1");
                    }
                });
                assertTrue(endpoint.requested.await(5, TimeUnit.SECONDS));
                checker.cancel();
                java.util.concurrent.ExecutionException error = assertThrows(
                        java.util.concurrent.ExecutionException.class,
                        () -> checking.get(2, TimeUnit.SECONDS));
                assertTrue(error.getCause() instanceof java.util.concurrent.CancellationException);
                assertEquals(before, preferences.getAll());
            } finally {
                caller.shutdownNow();
                assertTrue(caller.awaitTermination(7, TimeUnit.SECONDS));
            }
        }
    }

    @Test public void certificateMismatchCannotChangeAnyPreference() throws Exception {
        try (Endpoint endpoint = new Endpoint(); var routes = loopbackFixture()) {
            seed(endpoint, "B".repeat(64));
            Map<String, ?> before = new HashMap<>(preferences.getAll());
            endpoint.serve(200, info("A"), false);
            Exception error = assertThrows(Exception.class, () -> coordinator().updateAddress("127.0.0.1"));
            assertTrue(error.getMessage(), error.getMessage().contains("电脑证书与原绑定不一致"));
            assertFalse(HubTransportProbe.isTransientFailure(error));
            assertEquals(before, preferences.getAll());
            assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> endpoint.serving.get(7, TimeUnit.SECONDS));
        }
    }

    @Test public void matchingCertificateWithWrongDeviceIdCannotChangeAnyPreference() throws Exception {
        try (Endpoint endpoint = new Endpoint(); var routes = loopbackFixture()) {
            seed(endpoint, endpoint.pin);
            Map<String, ?> before = new HashMap<>(preferences.getAll());
            endpoint.serve(200, info("B"), false);
            IOException error = assertThrows(IOException.class, () -> coordinator().updateAddress("127.0.0.1"));
            assertTrue(error.getMessage(), error.getMessage().contains("地址指向其他电脑"));
            endpoint.serving.get(7, TimeUnit.SECONDS);
            assertEquals(before, preferences.getAll());
        }
    }

    @Test public void revokedAuthorizationCannotChangeAnyPreference() throws Exception {
        try (Endpoint endpoint = new Endpoint(); var routes = loopbackFixture()) {
            seed(endpoint, endpoint.pin);
            Map<String, ?> before = new HashMap<>(preferences.getAll());
            endpoint.serve(403, new JSONObject().put("success", false), false);
            Exception error = assertThrows(Exception.class, () -> coordinator().updateAddress("127.0.0.1"));
            endpoint.serving.get(7, TimeUnit.SECONDS);
            assertFalse(HubTransportProbe.isTransientFailure(error));
            assertEquals(before, preferences.getAll());
        }
    }

    @Test public void switchingComputerWhileCheckingRejectsTheOldResponse() throws Exception {
        try (Endpoint endpoint = new Endpoint(); var routes = loopbackFixture()) {
            seed(endpoint, endpoint.pin);
            endpoint.serve(200, info("A"), true);
            HubSessionCoordinator checker = coordinator();
            ExecutorService caller = Executors.newSingleThreadExecutor();
            try {
                Future<?> checking = caller.submit(() -> {
                    try (var workerRoutes = loopbackFixture()) {
                        return checker.updateAddress("127.0.0.1");
                    }
                });
                assertTrue(endpoint.requested.await(5, TimeUnit.SECONDS));
                store.selectBinding("B");
                Map<String, ?> selected = new HashMap<>(preferences.getAll());
                endpoint.respond.countDown();
                java.util.concurrent.ExecutionException error = assertThrows(
                        java.util.concurrent.ExecutionException.class, () -> checking.get(7, TimeUnit.SECONDS));
                assertTrue(error.getCause() instanceof java.util.concurrent.CancellationException);
                assertEquals(selected, preferences.getAll());
            } finally {
                caller.shutdownNow();
                assertTrue(caller.awaitTermination(7, TimeUnit.SECONDS));
            }
        }
    }

    @Test public void validationAndCancellationDoNotWriteOrRelaxTransportRules() throws Exception {
        try (Endpoint endpoint = new Endpoint()) {
            seed(endpoint, endpoint.pin);
            Map<String, ?> before = new HashMap<>(preferences.getAll());
            for (String address : new String[] {"https://192.168.1.2", "192.168.1.2:49199",
                    "192.168.01.2", "224.1.1.1", "100.70.1.2", "127.0.0.1"})
                assertThrows(java.io.IOException.class, () -> coordinator().updateAddress(address));
            assertEquals(before, preferences.getAll());
            HubSessionCoordinator checker = coordinator();
            checker.cancel();
            assertThrows(java.util.concurrent.CancellationException.class,
                    () -> checker.updateAddress("127.0.0.1"));
            assertEquals(before, preferences.getAll());
            store.saveTransport(new HubTransports.Settings("manual", "", "192.168.9.30"));
            before = new HashMap<>(preferences.getAll());
            assertThrows(java.io.IOException.class, () -> coordinator().updateAddress("127.0.0.1"));
            assertEquals(before, preferences.getAll());
        }
    }

    @Test public void emptyReportedAddressesStillRememberOnlyTheAuthenticatedEndpoint() throws Exception {
        for (JSONArray addresses : new JSONArray[] {null, new JSONArray(), new JSONArray().put("invalid")}) {
            preferences.edit().clear().putString("hosts", "192.168.9.20")
                    .putLong("seen-192.168.9.20", System.currentTimeMillis() - TimeUnit.DAYS.toMillis(2))
                    .putString("invitation", "unchanged").commit();
            store.mergeAddresses(addresses, "192.168.9.21");
            assertEquals("192.168.9.21", store.get("hosts", ""));
            assertTrue(store.candidates("auto").contains("192.168.9.21"));
            assertEquals("unchanged", store.get("invitation", ""));
        }
    }
}
