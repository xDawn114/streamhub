package com.limelight.streamhub;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import android.content.Context;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.MockedConstruction;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLog;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE, application = android.app.Application.class)
public class HubSessionLeaseRouteTest {
    private Context context;
    private HubStore store;
    private Field workerField;
    private Method heartbeat;

    @Before public void prepare() throws Exception {
        context = RuntimeEnvironment.getApplication();
        context.getSharedPreferences("streamhub-session-cleanup", Context.MODE_PRIVATE).edit().clear().commit();
        context.getSharedPreferences("streamhub-device", Context.MODE_PRIVATE).edit().clear()
                .putString("deviceId", "route-device").putString("clientId", "route-client")
                .putString("bindingRevision", "route-revision")
                .putString("invitation", "invalid-test-trust").commit();
        workerField = HubSessionLease.class.getDeclaredField("worker");
        workerField.setAccessible(true);
        heartbeat = HubSessionLease.class.getDeclaredMethod("heartbeat");
        heartbeat.setAccessible(true);
        store = mock(HubStore.class);
        when(store.get(eq("deviceId"), anyString())).thenReturn("route-device");
        when(store.get(eq("bindingRevision"), anyString())).thenReturn("route-revision");
        when(store.clientId()).thenReturn("route-client");
        when(store.invitation()).thenReturn("test-invitation");
    }

    private HubSessionLease startLease() throws Exception {
        return startLease("");
    }

    private HubSessionLease startLease(String requestId) throws Exception {
        return startLease("remote", requestId);
    }

    private HubSessionLease startLease(String mode, String requestId) throws Exception {
        HubSessionLease lease = HubSessionLease.start(context, "192.168.1.10", "route-lease", mode, requestId, 100);
        ScheduledExecutorService worker = (ScheduledExecutorService) workerField.get(lease);
        worker.shutdownNow();
        assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
        Field storeField = HubSessionLease.class.getDeclaredField("store");
        storeField.setAccessible(true);
        storeField.set(lease, store);
        return lease;
    }

    @Test public void sameLeaseSwitchesHeartbeatRouteWithoutAddingWorker() throws Exception {
        HubSessionLease lease = startLease();
        ScheduledExecutorService worker = (ScheduledExecutorService) workerField.get(lease);
        List<String> destinations = new ArrayList<>();
        try (MockedConstruction<HubControlClient> clients = mockConstruction(HubControlClient.class,
                (mock, construction) -> {
                    destinations.add((String) construction.arguments().get(0));
                    when(mock.probeInfo()).thenReturn(new JSONObject());
                    when(mock.requestHeartbeat(any())).thenReturn(new JSONObject());
                    when(mock.requestSessionEnd(any(), eq(false))).thenReturn(new JSONObject());
                })) {
            try {
                heartbeat.invoke(lease);
                assertEquals("192.168.1.10", destinations.get(0));
                HubSessionLease reused = HubSessionLease.start(context, "100.64.1.10", "route-lease", "remote", "", 200);
                assertSame(lease, reused);
                assertSame(worker, workerField.get(reused));
                heartbeat.invoke(reused);
                assertEquals(2, destinations.size());
                assertEquals("100.64.1.10", destinations.get(1));
                verify(clients.constructed().get(0), times(1)).requestHeartbeat(any());
                verify(clients.constructed().get(1), times(1)).requestHeartbeat(any());

                HubSessionLease.start(context, "100.64.1.10", "route-lease", "remote", "", 300);
                heartbeat.invoke(lease);
                assertEquals(2, destinations.size());
                verify(clients.constructed().get(1), times(2)).requestHeartbeat(any());

                HubSessionLease.start(context, "192.168.1.10", "route-lease", "remote", "", 400);
                heartbeat.invoke(lease);
                assertEquals(3, destinations.size());
                assertEquals("192.168.1.10", destinations.get(2));
                verify(clients.constructed().get(2)).requestHeartbeat(any());

                HubSessionLease.start(context, "100.64.1.10", "route-lease", "remote", "", 500);
                lease.end();
                assertEquals("100.64.1.10", destinations.get(3));
                verify(clients.constructed().get(3)).requestSessionEnd(argThat(body ->
                        body.optString("leaseId").equals("route-lease") &&
                        body.optString("clientId").equals("route-client")), eq(false));
            } finally {
                lease.end();
            }
        }
    }

    @Test public void routeChangedDuringProbeIsNotMistakenForTheProbedRoute() throws Exception {
        HubSessionLease lease = startLease();
        List<String> destinations = new ArrayList<>();
        try (MockedConstruction<HubControlClient> clients = mockConstruction(HubControlClient.class,
                (mock, construction) -> {
                    destinations.add((String) construction.arguments().get(0));
                    when(mock.probeInfo()).thenAnswer(invocation -> {
                        if (destinations.size() == 1)
                            HubSessionLease.start(context, "100.64.1.10", "route-lease", "remote", "", 200);
                        return new JSONObject();
                    });
                    when(mock.requestHeartbeat(any())).thenReturn(new JSONObject());
                })) {
            try {
                heartbeat.invoke(lease);
                heartbeat.invoke(lease);
                assertEquals(2, destinations.size());
                assertEquals("192.168.1.10", destinations.get(0));
                assertEquals("100.64.1.10", destinations.get(1));
                verify(clients.constructed().get(0), times(1)).requestHeartbeat(any());
                verify(clients.constructed().get(1), times(1)).requestHeartbeat(any());
            } finally {
                lease.end();
            }
        }
    }

    @Test public void changedBindingCannotReceiveHeartbeatOrCleanupOnTheNewRoute() throws Exception {
        HubSessionLease lease = startLease();
        try (MockedConstruction<HubControlClient> clients = mockConstruction(HubControlClient.class,
                (mock, construction) -> {
                    when(mock.probeInfo()).thenReturn(new JSONObject());
                    when(mock.requestHeartbeat(any())).thenReturn(new JSONObject());
                })) {
            try {
                heartbeat.invoke(lease);
                when(store.get(eq("bindingRevision"), anyString())).thenReturn("replacement-revision");
                HubSessionLease.start(context, "100.64.1.10", "route-lease", "remote", "", 200);
                heartbeat.invoke(lease);
                assertEquals(1, clients.constructed().size());
                verify(clients.constructed().get(0), times(1)).requestHeartbeat(any());
                lease.end();
                assertEquals(1, clients.constructed().size());
                verify(clients.constructed().get(0), never()).requestSessionEnd(any());
            } finally {
                lease.end();
            }
        }
    }

    @Test public void probeFailureIsIdentifiedWithoutLoggingSensitiveExceptionText() throws Exception {
        assertFailureStage("client-probe");
    }

    @Test public void heartbeatFailureIsIdentifiedWithoutLoggingSensitiveExceptionText() throws Exception {
        assertFailureStage("heartbeat");
    }

    @Test public void desktopConfigurationFailureIsIdentifiedWithoutLoggingSensitiveExceptionText() throws Exception {
        assertFailureStage("desktop-configure");
    }

    private List<String> warnings() {
        List<String> messages = new ArrayList<>();
        for (ShadowLog.LogItem item : ShadowLog.getLogsForTag("HubConnection")) {
            if (item.type == android.util.Log.WARN) messages.add(item.msg);
        }
        return messages;
    }

    private List<String> events(String prefix) {
        List<String> result = new ArrayList<>();
        for (ShadowLog.LogItem item : ShadowLog.getLogsForTag("HubConnection")) {
            if (item.msg.startsWith(prefix)) result.add(item.msg);
        }
        return result;
    }

    @Test public void stopEntryIsScopedToTheVideoAndExplicitExitIsIndependent() throws Exception {
        HubSessionLease lease = startLease();
        when(store.get(eq("bindingRevision"), anyString())).thenReturn("replacement-revision");
        try {
            ShadowLog.clear();
            HubStartupTrace previous = lease.startupTrace();
            lease.stopRequested(previous, HubSessionLease.StopSource.ROTATION);
            lease.beginConnection(150);
            lease.stopRequested(lease.startupTrace(), HubSessionLease.StopSource.RESOLUTION);
            lease.beginConnection(200);
            lease.stopRequested(previous, HubSessionLease.StopSource.DESTROY);
            lease.stopRequested(lease.startupTrace(), HubSessionLease.StopSource.NATIVE_GRACEFUL);
            lease.beginConnection(300);
            lease.stopRequested(lease.startupTrace(), HubSessionLease.StopSource.NATIVE_ERROR);
            lease.beginConnection(400);
            lease.userExit();
            lease.stopRequested(lease.startupTrace(), HubSessionLease.StopSource.FINISHING);
            lease.end();
            lease.stopRequested(lease.startupTrace(), HubSessionLease.StopSource.STOP);
            assertEquals(java.util.Arrays.asList(
                    "stream-stop source=rotation userExit=false",
                    "stream-stop source=resolution userExit=false",
                    "stream-stop source=native-graceful userExit=false",
                    "stream-stop source=native-error userExit=false",
                    "stream-stop source=finishing userExit=true"), events("stream-stop "));
        } finally {
            lease.end();
        }
    }

    @Test public void onlyFirstSuccessAfterEachMissRunReportsRecovery() throws Exception {
        HubSessionLease lease = startLease();
        try (MockedConstruction<HubControlClient> clients = mockConstruction(HubControlClient.class,
                (mock, construction) -> {
                    when(mock.probeInfo()).thenReturn(new JSONObject());
                    when(mock.requestHeartbeat(any())).thenReturn(new JSONObject())
                            .thenThrow(new java.io.InterruptedIOException("not-for-logs"))
                            .thenThrow(new java.net.SocketTimeoutException())
                            .thenReturn(new JSONObject(), new JSONObject())
                            .thenThrow(new java.net.SocketTimeoutException())
                            .thenReturn(new JSONObject());
                })) {
            try {
                heartbeat.invoke(lease);
                ShadowLog.clear();
                for (int i = 0; i < 7; i++) heartbeat.invoke(lease);
                List<String> recovered = events("heartbeat-recovered ");
                assertEquals(2, recovered.size());
                assertTrue(recovered.get(0).matches("heartbeat-recovered failures=2 elapsedMs=[0-9]+"));
                assertTrue(recovered.get(1).matches("heartbeat-recovered failures=1 elapsedMs=[0-9]+"));
                assertEquals(2, warnings().size());
            } finally {
                lease.end();
            }
        }
    }

    @Test public void desktopFailureDoesNotCountAsMissedHeartbeatAtTermination() throws Exception {
        HubSessionDiagnostics.begin(context, "remote", "lan");
        HubSessionLease lease = startLease();
        try (MockedConstruction<HubControlClient> clients = mockConstruction(HubControlClient.class,
                (mock, construction) -> {
                    when(mock.probeInfo()).thenReturn(new JSONObject().put("capabilities",
                            new JSONObject().put("remoteDesktopLock", true)));
                    when(mock.requestHeartbeat(any())).thenReturn(new JSONObject());
                    when(mock.request(eq("session/desktop"), any())).thenThrow(new java.io.IOException());
                })) {
            try {
                lease.connected();
                ShadowLog.clear();
                for (int i = 0; i < 11; i++) heartbeat.invoke(lease);
                lease.terminated(lease.startupTrace(), -1);
                JSONObject termination = new JSONObject(HubSessionDiagnostics.read(context)).getJSONObject("termination");
                assertEquals(0, termination.getInt("heartbeatFailures"));
                assertEquals(2, warnings().size());
                assertTrue(warnings().get(0).startsWith("desktop-configure failures=1 "));
                assertTrue(warnings().get(1).startsWith("desktop-configure failures=10 "));
                HubControlClient client = clients.constructed().get(0);
                when(client.requestHeartbeat(any())).thenThrow(new java.net.SocketTimeoutException());
                heartbeat.invoke(lease);
                assertTrue(warnings().get(2).startsWith("heartbeat failures=1 stage=heartbeat "));
                verify(client, times(11)).request(eq("session/desktop"), any());
            } finally {
                lease.end();
            }
        }
    }

    @Test public void legacyDesktopFailuresStillAllowOneConnectedReport() throws Exception {
        HubSessionLease lease = startLease("request-1");
        try (MockedConstruction<HubControlClient> clients = mockConstruction(HubControlClient.class,
                (mock, construction) -> {
                    when(mock.probeInfo()).thenReturn(new JSONObject().put("capabilities",
                            new JSONObject().put("remoteDesktopLock", true)));
                    when(mock.requestHeartbeat(any())).thenReturn(new JSONObject());
                    when(mock.request(eq("session/desktop"), any())).thenThrow(new java.io.IOException());
                    when(mock.requestLease(eq("requests/request-1/respond"), any())).thenReturn(
                            new JSONObject().put("request", new JSONObject().put("state", "connected")));
                })) {
            try {
                Field reporterField = HubSessionLease.class.getDeclaredField("reporter");
                reporterField.setAccessible(true);
                java.util.concurrent.ExecutorService reporter =
                        (java.util.concurrent.ExecutorService) reporterField.get(lease);
                lease.connected();
                for (int i = 0; i < 3; i++) {
                    heartbeat.invoke(lease);
                    // Wait for the queued report to finish before testing the next retry.
                    reporter.submit(() -> {}).get(5, TimeUnit.SECONDS);
                }
                HubControlClient client = clients.constructed().get(0);
                verify(client, times(3)).request(eq("session/desktop"), any());
                verify(client).requestLease(eq("requests/request-1/respond"),
                        argThat(body -> "connected".equals(body.optString("action"))));
            } finally {
                lease.end();
            }
        }
    }

    @Test public void firstRequestTimeoutAfterProbeRecoveryIsLoggedWithoutLosingTotal() throws Exception {
        HubSessionLease lease = startLease();
        try (MockedConstruction<HubControlClient> clients = mockConstruction(HubControlClient.class,
                (mock, construction) -> {
                    if (construction.getCount() == 2) when(mock.probeInfo()).thenThrow(new java.io.IOException());
                    else when(mock.probeInfo()).thenReturn(new JSONObject());
                    if (construction.getCount() == 1) when(mock.requestHeartbeat(any())).thenReturn(new JSONObject());
                    else when(mock.requestHeartbeat(any())).thenThrow(new java.net.SocketTimeoutException());
                })) {
            try {
                heartbeat.invoke(lease);
                HubSessionLease.start(context, "100.64.1.10", "route-lease", "remote", "", 200);
                ShadowLog.clear();
                for (int i = 0; i < 10; i++) heartbeat.invoke(lease);
                assertEquals(3, clients.constructed().size());
                assertEquals(warnings().toString(), 3, warnings().size());
                assertTrue(warnings().get(0).startsWith("heartbeat failures=1 stage=client-probe "));
                assertTrue(warnings().get(1).startsWith("heartbeat failures=2 stage=heartbeat "));
                assertTrue(warnings().get(2).startsWith("heartbeat failures=10 stage=heartbeat "));
            } finally {
                lease.end();
            }
        }
    }

    private JSONObject remoteInfo() throws Exception {
        return new JSONObject().put("deviceId", "route-device")
                .put("capabilities", new JSONObject().put("remoteBackendRelease", true));
    }

    private void checkTabletEnd(int misses, boolean userExit, boolean bounded) throws Exception {
        HubSessionLease lease = startLease("tablet", "");
        try (MockedConstruction<HubControlClient> clients = mockConstruction(HubControlClient.class,
                (client, construction) -> {
                    when(client.probeInfo()).thenReturn(new JSONObject());
                    when(client.requestHeartbeat(any())).thenThrow(new SocketTimeoutException());
                    when(client.requestSessionEnd(any(), anyBoolean())).thenThrow(new SocketTimeoutException());
                })) {
            for (int i = 0; i < misses; i++) heartbeat.invoke(lease);
            if (userExit) lease.userExit();
            lease.endAfterStream();
            verify(clients.constructed().get(1), times(2)).requestSessionEnd(argThat(body ->
                    "tablet".equals(body.optString("mode")) && "route-lease".equals(body.optString("leaseId"))
                            && !body.has("endBackend")), eq(bounded));
            assertFalse(HubSessionLease.bindingChangeBlocked(context));
        } finally {
            lease.end();
        }
    }

    @Test public void tabletBoundsBothHandshakesAfterRepeatedTimeouts() throws Exception {
        checkTabletEnd(2, false, true);
    }

    @Test public void tabletKeepsNormalEndAfterOneMiss() throws Exception {
        checkTabletEnd(1, false, false);
    }

    @Test public void tabletKeepsNormalEndOnUserExit() throws Exception {
        checkTabletEnd(2, true, false);
    }

    private void disconnectAfterTimeouts(int failures, Exception endFailure, boolean userExit,
            boolean switchRoute, boolean recover, int attempts) throws Exception {
        HubSessionLease lease = startLease();
        JSONObject info = remoteInfo();
        ArrayList<String> hosts = new ArrayList<>();
        try (MockedConstruction<HubControlClient> clients = mockConstruction(HubControlClient.class,
                (client, construction) -> {
                    hosts.add((String) construction.arguments().get(0));
                    when(client.probeInfo()).thenReturn(info);
                    when(client.requestHeartbeat(any())).thenReturn(new JSONObject())
                            .thenThrow(new SocketTimeoutException());
                    when(client.requestSessionEnd(any(), anyBoolean())).thenThrow(endFailure);
                })) {
            try {
                heartbeat.invoke(lease);
                for (int i = 0; i < failures; i++) heartbeat.invoke(lease);
                if (recover) {
                    doReturn(new JSONObject()).when(clients.constructed().get(0)).requestHeartbeat(any());
                    heartbeat.invoke(lease);
                }
                if (switchRoute) assertSame(lease, HubSessionLease.start(context, "100.64.1.10",
                        "route-lease", "remote", "", 200));
                if (userExit) lease.userExit();
                lease.endAfterStream();
                assertEquals(2, hosts.size());
                assertEquals(switchRoute ? "100.64.1.10" : "192.168.1.10", hosts.get(1));
                verify(clients.constructed().get(1), times(attempts)).requestSessionEnd(argThat(body ->
                        "route-lease".equals(body.optString("leaseId")) && body.optBoolean("endBackend")),
                        eq(failures >= 2 && !switchRoute && !recover && !userExit));
                assertTrue(HubSessionLease.bindingChangeBlocked(context));
            } finally {
                lease.end();
            }
        }
    }

    @Test public void onlyConsecutiveTimeoutsLimitAutomaticRemoteLaunchOnThisRoute() throws Exception {
        HubSessionLease lease = startLease();
        HubStartupTrace video = lease.startupTrace();
        try (MockedConstruction<HubControlClient> clients = mockConstruction(HubControlClient.class,
                (client, construction) -> {
                    when(client.probeInfo()).thenReturn(new JSONObject());
                    when(client.requestHeartbeat(any())).thenThrow(new InterruptedIOException("timeout"))
                            .thenThrow(new SocketTimeoutException()).thenReturn(new JSONObject());
                })) {
            assertEquals(40000, lease.startupBitrateKbps(video, "remote", false, 40000));
            heartbeat.invoke(lease);
            assertEquals(40000, lease.startupBitrateKbps(video, "remote", false, 40000));
            heartbeat.invoke(lease);
            assertEquals(6000, lease.startupBitrateKbps(video, "remote", false, 40000));
            assertEquals(4000, lease.startupBitrateKbps(video, "remote", false, 4000));
            assertEquals(1, events("event=stalled-launch requestedKbps=40000 limitKbps=6000").size());
            assertEquals(40000, lease.startupBitrateKbps(video, "remote", true, 40000));
            for (String route : new String[]{"lan", "usb", "auto"})
                assertEquals(40000, lease.startupBitrateKbps(video, route, false, 40000));
            heartbeat.invoke(lease);
            assertEquals(40000, lease.startupBitrateKbps(video, "remote", false, 40000));
        } finally { lease.end(); }
    }

    @Test public void startupTimeoutsNeverAffectAnotherDestinationOrWirelessDisplay() throws Exception {
        for (String mode : new String[]{"remote", "tablet"}) {
            HubSessionLease lease = startLease(mode, "");
            HubStartupTrace old = lease.startupTrace();
            try (MockedConstruction<HubControlClient> clients = mockConstruction(HubControlClient.class,
                    (client, construction) -> {
                        when(client.probeInfo()).thenReturn(new JSONObject());
                        when(client.requestHeartbeat(any())).thenThrow(new SocketTimeoutException());
                    })) {
                heartbeat.invoke(lease);
                heartbeat.invoke(lease);
                assertEquals("tablet".equals(mode) ? 40000 : 6000, lease.startupBitrateKbps(old, "remote", false, 40000));
                assertSame(lease, HubSessionLease.start(context, "100.64.1.10", "route-lease", mode, "", 200));
                assertEquals(40000, lease.startupBitrateKbps(lease.startupTrace(), "remote", false, 40000));
                heartbeat.invoke(lease);
                heartbeat.invoke(lease);
                assertEquals(40000, lease.startupBitrateKbps(old, "remote", false, 40000));
            } finally { lease.end(); }
        }
    }

    private JSONObject idleBusyHost() throws Exception {
        return remoteInfo().put("remote", new JSONObject().put("healthy", true)
                .put("backendBusy", true).put("streaming", false).put("backendReleasePending", false));
    }

    @Test public void verifiedIdlePresenceCompletesOnlyTheDeferredInternalEndOnce() throws Exception {
        disconnectAfterTimeouts(3, new SocketTimeoutException(), false, false, false, 1);
        HubControlClient control = mock(HubControlClient.class);
        JSONObject info = idleBusyHost();
        when(control.requestSessionEnd(any())).thenReturn(new JSONObject());
        HubSessionLease.retryDeferredEnd(context, control, info, () -> {});
        HubSessionLease.retryDeferredEnd(context, control, info, () -> {});
        verify(control).requestSessionEnd(argThat(body -> body.optBoolean("endBackend")
                && "route-client".equals(body.optString("clientId")) && "internal".equals(body.optString("exitReason"))
                && "route-lease".equals(body.optString("leaseId"))));
        assertFalse(HubSessionLease.bindingChangeBlocked(context));
    }

    @Test public void presenceCannotCloseAnotherLeaseOrActOnUnverifiedIdle() throws Exception {
        disconnectAfterTimeouts(3, new SocketTimeoutException(), false, false, false, 1);
        HubControlClient control = mock(HubControlClient.class);
        for (String flag : new String[]{"streaming", "backendReleasePending", "healthy", "backendBusy"}) {
            JSONObject info = idleBusyHost();
            JSONObject remote = info.getJSONObject("remote");
            remote.put(flag, !remote.getBoolean(flag));
            HubSessionLease.retryDeferredEnd(context, control, info, () -> {});
        }
        HubSessionLease.retryDeferredEnd(context, control, remoteInfo(), () -> {});
        HubSessionLease.retryDeferredEnd(context, control, idleBusyHost().put("deviceId", "another"), () -> {});
        HubSessionLease.retryDeferredEnd(context, control, idleBusyHost().put("connectionsPaused", true), () -> {});
        HubSessionLease.retryDeferredEnd(context, control, idleBusyHost().put("capabilities", new JSONObject()), () -> {});
        android.content.SharedPreferences prefs = context.getSharedPreferences("streamhub-session-cleanup", Context.MODE_PRIVATE);
        String original = prefs.getString("pendingRemoteEnd", "");
        for (String field : new String[]{"leaseId", "clientId", "deviceId", "bindingRevision", "exitReason"}) {
            String changed = new JSONObject(original).put(field, "exitReason".equals(field) ? "user" : "other-id").toString();
            prefs.edit().putString("pendingRemoteEnd", changed).commit();
            HubSessionLease.retryDeferredEnd(context, control, idleBusyHost(), () -> {});
            assertEquals(changed, prefs.getString("pendingRemoteEnd", ""));
        }
        verifyNoInteractions(control);
    }

    @Test public void deferredEndWaitsForIdleAndHonorsDiscoveryCancellation() throws Exception {
        disconnectAfterTimeouts(3, new SocketTimeoutException(), false, false, false, 1);
        HubControlClient control = mock(HubControlClient.class);
        JSONObject info = idleBusyHost();
        HubSessionLease active = startLease("tablet", "");
        try {
            HubSessionLease.retryDeferredEnd(context, control, info, () -> {});
        } finally { active.end(); }
        assertThrows(java.util.concurrent.CancellationException.class, () ->
                HubSessionLease.retryDeferredEnd(context, control, info, () -> {
                    throw new java.util.concurrent.CancellationException();
                }));
        verifyNoInteractions(control);
        assertTrue(HubSessionLease.bindingChangeBlocked(context));
        HubSessionLease.retryDeferredEnd(context, control, info, () -> {});
        verify(control).requestSessionEnd(any());
        assertEquals(1, events("event=remote-end-receipt source=presence").size());
    }

    @Test public void acknowledgedButBusyReleaseRetriesOnlyTheOriginalReceipt() throws Exception {
        disconnectAfterTimeouts(3, new SocketTimeoutException(), false, false, false, 1);
        HubControlClient control = mock(HubControlClient.class);
        when(control.requestSessionEnd(any())).thenThrow(new HubFileRetryPolicy.HttpFailure(
                409, "串流应用关闭已确认，但电脑仍未确认空闲，请重试结束请求。")).thenReturn(new JSONObject());
        assertTrue(HubSessionLease.retryPending(context, control, idleBusyHost(), () -> {}));
        verify(control, times(2)).requestSessionEnd(argThat(body -> body.optBoolean("endBackend")
                && "route-client".equals(body.optString("clientId")) && "internal".equals(body.optString("exitReason"))
                && "route-lease".equals(body.optString("leaseId"))));
        assertFalse(HubSessionLease.bindingChangeBlocked(context));
    }

    @Test public void unconfirmedCloseNeverCausesBlindRetryOrRetiresTheRecord() throws Exception {
        disconnectAfterTimeouts(3, new SocketTimeoutException(), false, false, false, 1);
        HubControlClient control = mock(HubControlClient.class);
        when(control.requestSessionEnd(any())).thenThrow(new HubFileRetryPolicy.HttpFailure(409, "unknown"));
        assertThrows(IOException.class, () -> HubSessionLease.retryPending(context, control, idleBusyHost(), () -> {}));
        verify(control).requestSessionEnd(any());
        assertTrue(HubSessionLease.bindingChangeBlocked(context));
        assertTrue(HubSessionLease.retryPending(context, mock(HubControlClient.class), remoteInfo(), () -> {}));
    }

    @Test public void failedPresenceEndKeepsDurableRecordWithoutAnAutomaticRetryLoop() throws Exception {
        disconnectAfterTimeouts(3, new SocketTimeoutException(), false, false, false, 1);
        HubControlClient control = mock(HubControlClient.class);
        when(control.requestSessionEnd(any())).thenThrow(new IOException("reply lost"));
        assertThrows(IOException.class, () -> HubSessionLease.retryDeferredEnd(context, control, idleBusyHost(), () -> {}));
        HubSessionLease.retryDeferredEnd(context, control, idleBusyHost(), () -> {});
        verify(control).requestSessionEnd(any());
        assertTrue(HubSessionLease.bindingChangeBlocked(context));
        assertTrue(HubSessionLease.retryPending(context, mock(HubControlClient.class), remoteInfo(), () -> {}));
    }

    @Test public void presenceNeverRepeatsUserExitOrStartsOnATransientMiss() throws Exception {
        HubControlClient control = mock(HubControlClient.class);
        disconnectAfterTimeouts(2, new SocketTimeoutException(), true, false, false, 2);
        HubSessionLease.retryDeferredEnd(context, control, idleBusyHost(), () -> {});
        assertTrue(HubSessionLease.retryPending(context, mock(HubControlClient.class), remoteInfo(), () -> {}));
        disconnectAfterTimeouts(1, new SocketTimeoutException(), false, false, false, 2);
        HubSessionLease.retryDeferredEnd(context, control, idleBusyHost(), () -> {});
        verifyNoInteractions(control);
    }

    @Test public void silentRouteDefersSecondEndToNewRouteWithExactReceipt() throws Exception {
        disconnectAfterTimeouts(3, new SocketTimeoutException(), false, false, false, 1);
        JSONObject info = remoteInfo();
        try (MockedConstruction<HubControlClient> clients = mockConstruction(HubControlClient.class,
                (client, construction) -> {
                    assertEquals("100.64.1.10", construction.arguments().get(0));
                    when(client.requestSessionEnd(any())).thenAnswer(call -> {
                        JSONObject body = call.getArgument(0);
                        assertEquals("internal", body.getString("exitReason"));
                        assertTrue(body.getBoolean("endBackend"));
                        JSONObject answer = new JSONObject().put("backendRelease", new JSONObject()
                                .put("clientId", "route-client").put("leaseId", "route-lease")
                                .put("completed", true));
                        HubSessionEndQueue.confirmReceipt(body, answer);
                        return answer;
                    });
                })) {
            HubControlClient next = new HubControlClient("100.64.1.10", "test-invitation");
            assertTrue(HubSessionLease.retryPending(context, next, info, () -> {}));
            assertFalse(HubSessionLease.bindingChangeBlocked(context));
            assertFalse(HubSessionLease.retryPending(context, next, info, () -> {}));
            verify(next).requestSessionEnd(any());
        }
    }

    @Test public void silentRouteAlsoDefersAfterWholeCallTimeout() throws Exception {
        disconnectAfterTimeouts(2, new InterruptedIOException("timeout"), false, false, false, 1);
    }

    @Test public void singleMissDoesNotSuppressImmediateRetry() throws Exception {
        disconnectAfterTimeouts(1, new SocketTimeoutException(), false, false, false, 2);
    }

    @Test public void interruptedHeartbeatBreaksTimeoutStreak() throws Exception {
        HubSessionLease lease = startLease();
        JSONObject info = remoteInfo();
        try (MockedConstruction<HubControlClient> clients = mockConstruction(HubControlClient.class,
                (client, construction) -> {
                    when(client.probeInfo()).thenReturn(info);
                    when(client.requestHeartbeat(any())).thenThrow(new SocketTimeoutException())
                            .thenThrow(new InterruptedIOException("timeout"))
                            .thenThrow(new InterruptedIOException("interrupted"))
                            .thenThrow(new SocketTimeoutException());
                    when(client.requestSessionEnd(any(), anyBoolean())).thenThrow(new SocketTimeoutException());
                })) {
            try {
                for (int i = 0; i < 4; i++) heartbeat.invoke(lease);
                lease.endAfterStream();
                verify(clients.constructed().get(1), times(2)).requestSessionEnd(any(), eq(false));
                assertTrue(HubSessionLease.bindingChangeBlocked(context));
            } finally {
                lease.end();
            }
        }
    }

    @Test public void recoveredHeartbeatRestoresImmediateRetry() throws Exception {
        disconnectAfterTimeouts(3, new SocketTimeoutException(), false, false, true, 2);
    }

    @Test public void previousRouteTimeoutsDoNotSuppressNewAddressRetry() throws Exception {
        disconnectAfterTimeouts(3, new SocketTimeoutException(), false, true, false, 2);
    }

    @Test public void invalidReceiptOnSilentRouteStillGetsImmediateRetry() throws Exception {
        disconnectAfterTimeouts(3, new IOException("invalid receipt"), false, false, false, 2);
    }

    @Test public void explicitExitKeepsImmediateRetryEvenAfterHeartbeatTimeouts() throws Exception {
        disconnectAfterTimeouts(3, new SocketTimeoutException(), true, false, false, 2);
    }

    @Test public void processLossRetriesOnlyThePreparedRemoteLease() throws Exception {
        HubSessionLease lease = startLease();
        JSONObject info = remoteInfo();
        HubControlClient retry = mock(HubControlClient.class);
        try {
            lease.rememberCapabilities(info);
            lease.connected();
            try {
                HubSessionLease.retryPending(context, retry, info, () -> {});
            } catch (IOException expected) { /* A live stream may block discovery. */ }
            verifyNoInteractions(retry);
            // Process death drops the registry and never calls endAfterStream().
            Field registry = HubSessionLease.class.getDeclaredField("leases");
            registry.setAccessible(true);
            assertSame(lease, ((java.util.Map<?, ?>) registry.get(null)).remove("route-lease"));
            assertTrue("lost remote lease after process death", HubSessionLease.bindingChangeBlocked(context));
            assertTrue(HubSessionLease.retryPending(context, retry, info, () -> {}));
            verify(retry).requestSessionEnd(argThat(body -> "route-lease".equals(body.optString("leaseId"))
                    && "route-client".equals(body.optString("clientId")) && body.optBoolean("endBackend")
                    && "internal".equals(body.optString("exitReason"))));
            assertFalse(HubSessionLease.retryPending(context, retry, info, () -> {}));
            assertFalse(HubSessionLease.bindingChangeBlocked(context));
        } finally {
            lease.end();
        }
    }

    @Test public void unusedPreparationLeavesNoRecoveryRequest() throws Exception {
        JSONObject info = remoteInfo();
        HubSessionLease lease = startLease();
        lease.rememberCapabilities(info);
        lease.end();
        HubControlClient retry = mock(HubControlClient.class);
        assertFalse(HubSessionLease.retryPending(context, retry, info, () -> {}));
        verifyNoInteractions(retry);
        assertFalse(HubSessionLease.bindingChangeBlocked(context));
    }

    private JSONObject leaveRemoteEndPending() throws Exception {
        JSONObject info = new JSONObject().put("deviceId", "route-device")
                .put("capabilities", new JSONObject().put("remoteBackendRelease", true));
        try (MockedConstruction<HubControlClient> clients = mockConstruction(HubControlClient.class,
                (client, construction) -> when(client.requestSessionEnd(any(), eq(false)))
                        .thenThrow(new java.net.SocketTimeoutException()))) {
            HubSessionLease lease = startLease();
            lease.rememberCapabilities(info);
            lease.userExit();
            lease.endAfterStream();
            assertEquals(1, clients.constructed().size());
            verify(clients.constructed().get(0), times(2)).requestSessionEnd(argThat(body ->
                    "route-lease".equals(body.optString("leaseId")) && body.optBoolean("endBackend")), eq(false));
        }
        assertFalse(HubSessionLease.active());
        assertTrue(HubSessionLease.bindingChangeBlocked(context));
        return info;
    }

    @Test public void lostEndRepliesKeepExactLeaseUntilMatchingRetryReceipt() throws Exception {
        JSONObject info = leaveRemoteEndPending();
        HubControlClient retry = mock(HubControlClient.class);
        JSONObject receipt = new JSONObject().put("clientId", "route-client")
                .put("leaseId", "another-lease").put("completed", true);
        when(retry.requestSessionEnd(any())).thenAnswer(call -> {
            JSONObject body = call.getArgument(0);
            assertEquals("route-lease", body.getString("leaseId"));
            assertEquals("route-client", body.getString("clientId"));
            assertEquals("user", body.getString("exitReason"));
            assertTrue(body.getBoolean("endBackend"));
            JSONObject answer = new JSONObject().put("backendRelease", receipt);
            HubSessionEndQueue.confirmReceipt(body, answer);
            return answer;
        });
        try {
            HubSessionLease.retryPending(context, retry, info, () -> {});
            fail("wrong lease confirmed");
        } catch (java.io.IOException expected) {
            assertTrue(HubSessionLease.bindingChangeBlocked(context));
        }
        receipt.put("leaseId", "route-lease");
        assertTrue(HubSessionLease.retryPending(context, retry, info, () -> {}));
        assertFalse(HubSessionLease.bindingChangeBlocked(context));
        assertFalse(HubSessionLease.retryPending(context, retry, info, () -> {}));
        verify(retry, times(2)).requestSessionEnd(any());
    }

    @Test public void lateCancellationDoesNotDiscardAnUnconfirmedEnd() throws Exception {
        JSONObject info = leaveRemoteEndPending();
        HubSessionLease.endPrepared(context, "127.0.0.1", "route-lease", "remote", "");
        HubControlClient retry = mock(HubControlClient.class);
        assertTrue(HubSessionLease.retryPending(context, retry, info, () -> {}));
        verify(retry).requestSessionEnd(argThat(body -> "route-lease".equals(body.optString("leaseId"))));
    }

    @Test public void replacementBindingNeverReceivesDeferredEnd() throws Exception {
        JSONObject info = leaveRemoteEndPending();
        new HubStore(context).put("bindingRevision", "new-revision");
        HubControlClient retry = mock(HubControlClient.class);
        assertFalse(HubSessionLease.retryPending(context, retry, info, () -> {}));
        verifyNoInteractions(retry);
    }

    private void assertFailureStage(String stage) throws Exception {
        HubSessionLease lease = startLease();
        Exception failure = new java.io.IOException("secret-token https://192.168.1.10/private");
        JSONObject info = new JSONObject().put("capabilities", new JSONObject()
                .put("remoteDesktopLock", true));
        try (MockedConstruction<HubControlClient> clients = mockConstruction(HubControlClient.class,
                (mock, construction) -> {
                    if ("client-probe".equals(stage)) when(mock.probeInfo()).thenThrow(failure);
                    else when(mock.probeInfo()).thenReturn(info);
                    if ("heartbeat".equals(stage)) when(mock.requestHeartbeat(any())).thenThrow(failure);
                    else when(mock.requestHeartbeat(any())).thenReturn(new JSONObject());
                    when(mock.request(eq("session/desktop"), any())).thenThrow(failure);
                })) {
            try {
                lease.connected();
                ShadowLog.clear();
                heartbeat.invoke(lease);
                String log = ShadowLog.getLogsForTag("HubConnection").stream()
                        .map(item -> item.msg).reduce("", (a, b) -> a + b);
                assertTrue(log, log.contains("stage=" + stage));
                assertTrue(log, log.contains("elapsedMs="));
                assertTrue(log, log.contains("desiredRoute=lan"));
                assertTrue(log, log.contains("type=IOException"));
                assertFalse(log, log.contains("secret-token"));
                assertFalse(log, log.contains("192.168.1.10"));
                assertFalse(log, log.contains("https://"));
            } finally {
                lease.end();
            }
        }
    }
}
