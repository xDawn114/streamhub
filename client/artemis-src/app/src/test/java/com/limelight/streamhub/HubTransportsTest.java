package com.limelight.streamhub;

import android.content.Context;
import android.content.SharedPreferences;
import com.limelight.streamhub.networking.HubNetworkProviderSession;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CancellationException;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=28, manifest=Config.NONE, application=android.app.Application.class)
public class HubTransportsTest {
    private HubStore store;
    private SharedPreferences preferences;
    private org.mockito.MockedStatic<HubNetworkStamp> network;
    @org.junit.After public void releaseNetwork() { network.close(); }
    private static HubTransports.Settings official() { return new HubTransports.Settings("tailscale", "", ""); }
    private static HubTransports.Settings self() { return new HubTransports.Settings("self-hosted", "https://vpn.example.com:8443", ""); }
    @Before public void prepare() {
        network = mockStatic(HubNetworkStamp.class);
        network.when(() -> HubNetworkStamp.current(any(HubRoutes.class))).thenReturn("offline");
        Context context = RuntimeEnvironment.getApplication();
        preferences = context.getSharedPreferences("streamhub-device", Context.MODE_PRIVATE);
        preferences.edit().clear().putString("hosts", "100.70.1.2,192.168.10.20").putString("invitation", "sealed-test")
            .putString("bindingRevision", "original").putString("cert-pc-remote", "certificate").commit();
        store = new HubStore(context);
    }
    @Test public void meteredAutomaticZeroStillUsesRecentNetworkAdvice() {
        assertFalse(HubTransportPolicy.manualBitrate(preferences, true, "advanced"));
        preferences.edit().putInt("seekbar_metered_bitrate_kbps", 0).commit();
        assertFalse(HubTransportPolicy.manualBitrate(preferences, true, "advanced"));
        preferences.edit().putInt("seekbar_bitrate_kbps", 18000).commit();
        assertFalse(HubTransportPolicy.manualBitrate(preferences, true, "advanced"));
        assertTrue(HubTransportPolicy.manualBitrate(preferences, false, "advanced"));
        assertFalse(HubTransportPolicy.manualBitrate(preferences, false, "smooth"));
    }

    @Test public void meteredLimitAppliesOnlyOnMeteredNetworkEvenWithAPreset() {
        preferences.edit().putInt("seekbar_metered_bitrate_kbps", 6500).commit();
        assertTrue(HubTransportPolicy.manualBitrate(preferences, true, "smooth"));
        assertTrue(HubTransportPolicy.manualBitrate(preferences, true, "advanced"));
        assertFalse(HubTransportPolicy.manualBitrate(preferences, false, "advanced"));
    }

    @Test public void upgradeDefaultsToOfficialWithoutWritingPreferences() {
        int count = preferences.getAll().size(); assertEquals("tailscale", store.transport().provider); assertEquals(count, preferences.getAll().size());
    }
    @Test public void allFourProvidersHaveStableIds() {
        assertEquals(4, HubTransports.IDS.length);
        for (String id : HubTransports.IDS) assertEquals(id, HubTransports.get(id).id());
    }
    @Test public void malformedSettingsFailClosed() {
        store.put("transport", "unknown"); assertThrows(IllegalArgumentException.class, () -> store.candidates("auto"));
    }
    @Test public void serverRequiresHttpsRootWithoutCredentialsOrDecorations() {
        for (String url : Arrays.asList("http://vpn.example.com", "https://u:p@vpn.example.com", "https://@vpn.example.com", "https://vpn.example.com/a",
                "https://vpn.example.com/?key=x", "https://vpn.example.com/#fragment", "https://vpn.example.com\\@evil.test", "https://vpn.example.com\n", "https://vpn.example.com:0"))
            assertThrows(url, IllegalArgumentException.class, () -> HubTransports.serverUrl(url));
        assertEquals("https://vpn.example.com", HubTransports.serverUrl("https://VPN.EXAMPLE.COM:443/"));
    }
    @Test public void selfAuthMustMatchExactHttpsOrigin() {
        assertFalse(HubTransports.authorizationUrl(self(), "https://vpn.example.com:8443/register/node").isEmpty());
        for (String url : Arrays.asList("https://vpn.example.com/register/node", "https://login.vpn.example.com:8443/a", "https://vpn.example.com.evil.test:8443/a",
                "https://u@vpn.example.com:8443/a", "http://vpn.example.com:8443/a", "https://login.tailscale.com/a"))
            assertEquals(url, "", HubTransports.authorizationUrl(self(), url));
    }
    @Test public void officialAuthRejectsOtherProvidersAndUnusualPorts() {
        assertFalse(HubTransports.authorizationUrl(official(), "https://login.tailscale.com/a").isEmpty());
        for (String url : Arrays.asList("https://evil.tailscale.com.evil.test/a", "https://tailscale.com:444/a", "https://u@tailscale.com/a", "https://vpn.example.com/a"))
            assertEquals("", HubTransports.authorizationUrl(official(), url));
    }
    @Test public void lanAndManualNeverOfferAnAccount() {
        for (String id : Arrays.asList("lan", "manual")) {
            HubTransports.Settings settings = new HubTransports.Settings(id, "", "192.168.10.30");
            assertFalse(settings.transport().usesAccount()); assertEquals("", HubTransports.authorizationUrl(settings, "https://login.tailscale.com/a"));
        }
    }
    @Test public void lanExcludesSavedRemoteAddressForEveryConsumer() {
        store.saveTransport(new HubTransports.Settings("lan", "", ""));
        assertEquals(Arrays.asList("192.168.10.20"), store.candidates("auto")); assertTrue(store.candidates("remote").isEmpty());
    }
    @Test public void localSeedSurvivesTheCandidateLimitWithoutLastHost() {
        store.put("hosts", "100.70.1.1,100.70.1.2,100.70.1.3,100.70.1.4,100.70.1.5,100.70.1.6,100.70.1.7,100.70.1.8,192.168.10.20");
        List<String> candidates = store.candidates("auto");
        assertEquals(8, candidates.size()); assertEquals("192.168.10.20", candidates.get(0));
    }
    @Test public void autoReservesOneSlotForTheLastEligibleRemoteAfterLocalPriority() {
        String local = "192.168.10.1,192.168.10.2,192.168.10.3,192.168.10.4,"
                + "192.168.10.5,192.168.10.6,192.168.10.7,192.168.10.8";
        store.put("hosts", local + ",100.70.1.1,100.70.1.2");
        store.put("lastHost", "100.70.1.2");
        List<String> expected = new ArrayList<>(Arrays.asList(local.split(",")));
        expected.set(7, "100.70.1.2");
        assertEquals(expected, store.candidates("auto"));
        assertEquals(Arrays.asList(local.split(",")), store.candidates("lan"));
        long expired = System.currentTimeMillis() - java.util.concurrent.TimeUnit.DAYS.toMillis(8);
        preferences.edit().putLong("seen-100.70.1.2", expired).commit();
        expected.set(7, "100.70.1.1");
        assertEquals(expected, store.candidates("auto"));
        preferences.edit().putLong("seen-100.70.1.1", expired).commit();
        assertEquals(Arrays.asList(local.split(",")), store.candidates("auto"));
    }
    @Test public void tunnelCapRetainsTheBoundTargetWithoutBlockingFreshPeers() {
        String target = "100.70.1.2";
        List<String> peers = Arrays.asList("100.70.1.3", "100.70.1.4", "100.70.1.5", "100.70.1.6",
                "100.70.1.7", "100.70.1.8", "100.70.1.9", "100.70.1.10", target);
        List<String> saved = Arrays.asList("192.168.10.20", target);
        for (boolean first : new boolean[]{true, false}) {
            List<String> hosts = official().tunnelCandidates(peers, saved, first);
            assertEquals(8, hosts.size());
            assertEquals(8, new java.util.HashSet<>(hosts).size());
            assertEquals(first ? target : peers.get(0), hosts.get(0));
            assertTrue(hosts.contains(target));
            assertFalse(hosts.contains("192.168.10.20"));
        }
        assertEquals(Arrays.asList(target), self().tunnelCandidates(java.util.Collections.emptyList(), saved, true));
        assertTrue(new HubTransports.Settings("lan", "", "").tunnelCandidates(peers, saved, true).isEmpty());
    }
    private static NetworkInterface usb(String name, String ip, int prefix) throws Exception {
        NetworkInterface nic = mock(NetworkInterface.class);
        InterfaceAddress address = mock(InterfaceAddress.class);
        when(nic.getName()).thenReturn(name);
        when(nic.isUp()).thenReturn(true);
        when(nic.getInterfaceAddresses()).thenReturn(Collections.singletonList(address));
        when(address.getAddress()).thenReturn(InetAddress.getByName(ip));
        when(address.getNetworkPrefixLength()).thenReturn((short) prefix);
        return nic;
    }

    @Test public void usbChangesBetweenOperationsButNotDuringSelectionOrMerge() throws Exception {
        List<NetworkInterface> attached = Arrays.asList(usb("rndis0", "192.168.1.1", 25),
                usb("NCM1", "192.168.1.129", 25), usb("usb0", "172.16.1.1", 0));
        store.put("hosts", "10.0.0.1,192.168.1.3,192.168.1.131,100.64.0.1");
        try (org.mockito.MockedStatic<NetworkInterface> links = mockStatic(NetworkInterface.class)) {
            links.when(NetworkInterface::getNetworkInterfaces)
                    .thenReturn(Collections.enumeration(attached))
                    .thenReturn(Collections.enumeration(attached))
                    .thenReturn(Collections.emptyEnumeration());
            assertEquals(Arrays.asList("192.168.1.3", "192.168.1.131", "10.0.0.1", "100.64.0.1"),
                    store.candidates("auto"));
            store.mergeAddresses(new org.json.JSONArray().put("192.168.1.4"), null);
            assertEquals("192.168.1.4,10.0.0.1,192.168.1.131,100.64.0.1", store.get("hosts", ""));
            assertTrue(store.candidates("usb").isEmpty());
            links.verify(NetworkInterface::getNetworkInterfaces, times(3));
        }
    }

    @Test public void manualUsesOnlyExplicitAddressesEvenAfterDiscovery() throws Exception {
        store.saveTransport(new HubTransports.Settings("manual", "", "192.168.10.30,100.71.1.2,192.168.10.30"));
        store.mergeAddresses(new org.json.JSONArray().put("192.168.10.99").put("100.75.1.2"), "192.168.10.99");
        assertEquals(Arrays.asList("192.168.10.30", "100.71.1.2"), store.candidates("auto"));
        assertEquals(Arrays.asList("100.71.1.2"), store.candidates("remote"));
    }
    @Test public void manualCannotSilentlyDiscardInvalidInput() {
        for (String value : Arrays.asList("", ",,,", "192.168.1.2,evil.test", "192.168.1.2:49199", "127.0.0.1", "192.168.01.2", "224.1.1.1"))
            assertThrows(IllegalArgumentException.class, () -> new HubTransports.Settings("manual", "", value));
    }
    @Test public void savingProviderKeepsBindingCertificatesAndChangesOnlyTransportRevision() {
        store.saveTransport(self()); String first = store.get("transportRevision", "");
        store.saveTransport(new HubTransports.Settings("lan", "", ""));
        assertNotEquals(first, store.get("transportRevision", "")); assertEquals("original", store.get("bindingRevision", ""));
        assertEquals("sealed-test", store.get("invitation", "")); assertEquals("certificate", store.get("cert-pc-remote", ""));
    }
    @Test public void providerSwitchInvalidatesOldFileClientBeforeDiscovery() {
        HubFileClient old = new HubFileClient(RuntimeEnvironment.getApplication());
        store.saveTransport(new HubTransports.Settings("lan", "", ""));
        assertThrows(CancellationException.class, old::check);
    }
    @Test public void localProbeFinishesBeforeRemoteIsAttempted() throws Exception {
        List<String> calls = java.util.Collections.synchronizedList(new ArrayList<>());
        HubProbeRace.Match<String> match = HubTransportProbe.first(Arrays.asList("100.70.1.2", "192.168.10.20"), host -> {
            calls.add(host); return "ok";
        }, () -> false, 1000);
        assertEquals("192.168.10.20", match.host); assertEquals(Arrays.asList("192.168.10.20"), calls);
    }
    @Test public void routeFailuresFallBackWithoutLosingTrustErrors() {
        IOException error = assertThrows(IOException.class, () -> HubTransportProbe.first(Arrays.asList("192.168.10.20", "100.70.1.2"), host -> {
            if (host.startsWith("192")) throw new javax.net.ssl.SSLException("bad trust");
            throw new java.net.ConnectException("offline");
        }, () -> false, 1000));
        assertEquals(2, error.getSuppressed().length);
        assertFalse(HubFileRetryPolicy.shouldRetry(new HubFileRetryPolicy.DiscoveryFailure(error), 0, true));
    }
    @Test public void cancellationDoesNotTryFallback() {
        assertThrows(CancellationException.class, () -> HubTransportProbe.first(Arrays.asList("192.168.10.20", "100.70.1.2"), host -> "unused", () -> true, 1000));
    }
    @Test public void mixedIdentityAndNetworkFailureReportsBothAndAllowsProbeRetry() {
        IOException error = assertThrows(IOException.class, () -> HubTransportProbe.first(
                Arrays.asList("100.70.1.1", "100.70.1.2"), host -> {
                    if (host.endsWith("1")) throw new javax.net.ssl.SSLPeerUnverifiedException("mismatch");
                    throw new java.net.ConnectException("offline");
                }, () -> false, 1000));
        assertTrue(error.getMessage().contains("身份校验失败和网络连接失败"));
        assertTrue(HubTransportProbe.isTransientFailure(error));
        assertFalse(HubFileRetryPolicy.shouldRetry(new HubFileRetryPolicy.DiscoveryFailure(error), 0, true));
    }
    @Test public void identityFailureAloneStillRequiresUserAction() {
        IOException error = assertThrows(IOException.class, () -> HubTransportProbe.first(
                Arrays.asList("100.70.1.1", "100.70.1.2"), host -> {
                    throw new javax.net.ssl.SSLPeerUnverifiedException("mismatch");
                }, () -> false, 1000));
        assertTrue(error.getMessage().contains("身份校验未通过"));
        assertFalse(HubTransportProbe.isTransientFailure(error));
    }
    @Test public void socketCauseInsideIdentityFailureDoesNotCreateMixedCandidates() {
        javax.net.ssl.SSLPeerUnverifiedException error = new javax.net.ssl.SSLPeerUnverifiedException("mismatch");
        error.initCause(new java.net.SocketException("connection closed"));
        assertFalse(HubTransportProbe.isTransientFailure(new IOException("wrapped", error)));
        assertTrue(HubTransportProbe.explanation(error).contains("身份校验未通过"));
    }
    @Test public void timeoutCauseInsideIdentityFailureDoesNotCreateMixedCandidates() {
        javax.net.ssl.SSLHandshakeException error = new javax.net.ssl.SSLHandshakeException("handshake");
        error.initCause(new java.net.SocketTimeoutException("timeout"));
        assertFalse(HubTransportProbe.isTransientFailure(new IOException("wrapped", error)));
        String reason = HubTransportProbe.explanation(error);
        assertTrue(reason.contains("建立安全连接超时"));
        assertFalse(reason.contains("绑定"));
        assertFalse(reason.contains("身份校验未通过"));
    }
    @Test public void handshakeAbortCannotClaimCertificateMismatchOrRetry() {
        javax.net.ssl.SSLHandshakeException aborted = new javax.net.ssl.SSLHandshakeException("secret");
        aborted.initCause(new java.io.EOFException("private"));
        assertFalse(HubTransportProbe.isTransientFailure(aborted));
        assertTrue(HubTransportProbe.explanation(aborted).contains("未完成电脑身份校验"));
        assertFalse(HubTransportProbe.diagnostic(aborted).contains("pinMismatch=true"));
        IOException group = new IOException("secret");
        group.addSuppressed(aborted);
        group.addSuppressed(new HubTransportProbe.PinMismatch());
        assertTrue(HubTransportProbe.diagnostic(group).contains("pinMismatch=true"));
        assertTrue(HubTransportProbe.explanation(group).contains("电脑证书与原绑定不一致"));
        assertFalse(HubTransportProbe.explanation(group).contains("secret"));
        assertFalse(HubTransportProbe.isTransientFailure(group));
    }
    @Test public void unfinishedCandidatePreservesTimeoutBesideIdentityFailure() {
        IOException error = assertThrows(IOException.class, () -> HubTransportProbe.first(
                Arrays.asList("100.70.1.1", "100.70.1.2"), host -> {
                    if (host.endsWith("1")) throw new javax.net.ssl.SSLPeerUnverifiedException("mismatch");
                    Thread.sleep(2000);
                    return "late";
                }, () -> false, 500));
        assertTrue(HubTransportProbe.diagnostic(error).contains("timeout=true"));
        assertTrue(HubTransportProbe.isTransientFailure(error));
    }
    @Test public void authorizationFailureDoesNotBecomeTransientWhenAnotherHostIsOffline() {
        IOException error = assertThrows(IOException.class, () -> HubTransportProbe.first(
                Arrays.asList("100.70.1.1", "100.70.1.2"), host -> {
                    if (host.endsWith("1")) throw new HubFileRetryPolicy.HttpFailure(403, "denied");
                    throw new java.net.ConnectException("offline");
                }, () -> false, 1000));
        assertFalse(HubTransportProbe.isTransientFailure(error));
    }
    @Test public void probeDiagnosticNeverIncludesNestedMessages() {
        IOException error = new IOException("synthetic-secret user@example.invalid C:\\Users\\private");
        error.addSuppressed(new javax.net.ssl.SSLHandshakeException("synthetic-secret certificate body"));
        String diagnostic = HubTransportProbe.diagnostic(error);
        assertTrue(diagnostic.contains("tlsHandshake=true"));
        assertTrue(diagnostic.contains("certificate=false"));
        assertFalse(diagnostic.contains("synthetic-secret"));
        assertFalse(diagnostic.contains("private"));
        assertFalse(diagnostic.contains("@"));
    }
    @Test public void probeDiagnosticSeparatesCertificateAndTransportEvidence() {
        javax.net.ssl.SSLHandshakeException error = new javax.net.ssl.SSLHandshakeException("redacted");
        error.initCause(new java.security.cert.CertificateExpiredException("redacted"));
        String diagnostic = HubTransportProbe.diagnostic(error);
        assertTrue(diagnostic.contains("certificate=true"));
        assertTrue(diagnostic.contains("expired=true"));
        assertTrue(diagnostic.contains("socket=false"));
        assertTrue(HubTransportProbe.diagnostic(new java.net.SocketTimeoutException("redacted")).contains("timeout=true"));
    }
    @Test public void probeDiagnosticBoundsCyclicGraphsWithoutChangingClassification() {
        IOException first = new IOException("redacted"), second = new IOException("redacted");
        first.initCause(second); second.initCause(first);
        first.addSuppressed(new java.io.EOFException("redacted"));
        assertTrue(HubTransportProbe.diagnostic(first).contains("eof=true"));
        assertTrue(HubTransportProbe.isTransientFailure(first));
        assertTrue(HubTransportProbe.diagnostic(new javax.net.ssl.SSLPeerUnverifiedException("redacted")).contains("peerUnverified=true"));
    }
    @Test public void usbThenLanThenRemoteOrderIsStrict() throws Exception {
        List<String> calls = java.util.Collections.synchronizedList(new ArrayList<>());
        HubProbeRace.Match<String> match = HubTransportProbe.first(Arrays.asList("100.70.1.2", "192.168.10.20", "192.168.42.20"), host -> {
            calls.add(host);
            if (!host.startsWith("100.")) throw new java.net.ConnectException("unreachable");
            return "ok";
        }, () -> false, 1500, host -> host.startsWith("100.") ? "remote" : host.startsWith("192.168.42.") ? "usb" : "lan");
        assertEquals("100.70.1.2", match.host); assertEquals(Arrays.asList("192.168.42.20", "192.168.10.20", "100.70.1.2"), calls);
    }
    @Test public void corruptPreferenceTypeDoesNotDefaultToOfficial() {
        preferences.edit().putInt("transport", 7).commit();
        assertThrows(IllegalArgumentException.class, () -> store.transport());
    }

    private static final class Fake implements HubNetworkProviderSession.Api {
        String control = "", savedAccount = "", backendState = "Running";
        boolean loggedIn, loggedOut; final List<String> mutations = new ArrayList<>();
        public JSONObject call(String method, String endpoint, String body) throws Exception {
            if (method.equals("GET") && endpoint.equals("prefs")) return new JSONObject().put("ControlURL", control)
                .put("LoggedOut", loggedOut).put("Config", new JSONObject()
                    .put("PrivateNodeKey", "synthetic-private-key")
                    .put("UserProfile", new JSONObject().put("LoginName", savedAccount)));
            if (method.equals("GET") && endpoint.equals("status")) return new JSONObject().put("BackendState", backendState)
                .put("TailscaleIPs", new org.json.JSONArray(loggedIn ? "[\"100.70.1.2\"]" : "[]"))
                .put("Self", new JSONObject().put("UserID", loggedIn ? "123" : "0"));
            mutations.add(method + " " + endpoint);
            if (method.equals("POST") && endpoint.equals("start")) { assertEquals("{}", body); return new JSONObject(); }
            JSONObject patch = new JSONObject(body);
            assertTrue(patch.getBoolean("WantRunningSet")); assertFalse(patch.getBoolean("WantRunning"));
            if (patch.optBoolean("ControlURLSet")) control = patch.getString("ControlURL");
            assertFalse(patch.has("AuthKey")); assertFalse(patch.has("LoggedOutSet")); return new JSONObject();
        }
    }
    @Test public void changingServerWhileLoggedInDoesNotMutateOrLogout() {
        Fake api = new Fake(); api.loggedIn = true;
        assertThrows(IllegalStateException.class, () -> new HubNetworkProviderSession(api).configure(self())); assertTrue(api.mutations.isEmpty());
    }
    @Test public void loggedOutApplyUsesOnlyMaskedControlUrlAndPause() throws Exception {
        Fake api = new Fake(); HubNetworkProviderSession session = new HubNetworkProviderSession(api); session.configure(self());
        assertEquals(self().controlUrl(), api.control); assertEquals(Arrays.asList("PATCH prefs", "POST start"), api.mutations); session.requireCurrent(self());
    }
    @Test public void officialServerAliasRetainsExistingIdentity() throws Exception {
        Fake api = new Fake(); api.control = "https://login.tailscale.com"; api.loggedIn = true;
        new HubNetworkProviderSession(api).configure(official());
        assertEquals(Arrays.asList("PATCH prefs", "POST start"), api.mutations); assertEquals("https://login.tailscale.com", api.control);
    }
    @Test public void mismatchedPersistedServerCannotExposeStatusOrConnect() {
        Fake api = new Fake(); api.control = "https://other.example.com";
        assertThrows(IllegalStateException.class, () -> new HubNetworkProviderSession(api).status(self())); assertTrue(api.mutations.isEmpty());
    }
    @Test public void pausingLocallyRetainsTheLoggedInServer() throws Exception {
        Fake api = new Fake(); api.loggedIn = true; api.control = self().controlUrl();
        HubNetworkProviderSession session = new HubNetworkProviderSession(api); session.configure(new HubTransports.Settings("lan", "", ""));
        assertEquals(self().controlUrl(), api.control); session.configure(self()); assertTrue(api.loggedIn);
    }
    @Test public void pausedAccountWithoutLiveAddressesSurvivesLocalRoundTrip() throws Exception {
        Fake api = new Fake(); api.savedAccount = "saved@example.invalid"; api.backendState = "Stopped";
        HubNetworkProviderSession session = new HubNetworkProviderSession(api);
        session.configure(new HubTransports.Settings("lan", "", ""));
        session.configure(official());
        JSONObject result = session.status(official());
        assertEquals(api.savedAccount, result.getJSONObject("SavedAccount").getString("LoginName"));
        assertFalse(result.toString().contains("synthetic-private-key"));
        assertFalse(result.has("Config"));
        assertEquals(Arrays.asList("PATCH prefs", "PATCH prefs", "POST start"), api.mutations);
    }
    @Test public void explicitlyLoggedOutAccountIsNotRestored() throws Exception {
        Fake api = new Fake(); api.savedAccount = "saved@example.invalid"; api.loggedOut = true;
        assertFalse(new HubNetworkProviderSession(api).status(official()).has("SavedAccount"));
        assertTrue(api.mutations.isEmpty());
    }
    @Test public void savedAccountCannotCrossControlServerBoundary() {
        Fake api = new Fake(); api.savedAccount = "saved@example.invalid"; api.control = self().controlUrl();
        assertThrows(IllegalStateException.class, () -> new HubNetworkProviderSession(api).status(official()));
        assertTrue(api.mutations.isEmpty());
    }
}
