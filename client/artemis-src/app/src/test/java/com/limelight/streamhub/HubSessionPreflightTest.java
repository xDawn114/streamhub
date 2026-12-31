package com.limelight.streamhub;

import android.app.Activity;
import android.content.Context;
import android.view.Display;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE, application = android.app.Application.class)
public class HubSessionPreflightTest {
    private static final String LAN = "192.0.2.10", USB = "192.0.2.11", REMOTE = "100.70.1.1";
    private static final String PRIVATE = "private-device-token";
    private Activity activity;
    private HubStore store;
    private final List<String> progress = new ArrayList<>(), probes = new ArrayList<>(), submissions = new ArrayList<>();
    private final List<Boolean> fallback = new ArrayList<>();
    private final List<JSONObject> remoteStates = new ArrayList<>();
    private boolean changedComputer;
    private Exception localFailure;
    private boolean transientLan;
    private boolean jobFailed, learnUsb, verifyFirst, failRemote;
    private boolean waitForStage, paused, tabletCloned;
    private String jobFailure = PRIVATE;
    private JSONObject submittedMode;
    private int targetWidth, targetHeight, targetFps;
    private final List<Integer> requestedVersions = new ArrayList<>();

    @Before public void setup() {
        activity = Robolectric.buildActivity(Activity.class).setup().get();
        activity.getSharedPreferences("streamhub-device", Context.MODE_PRIVATE).edit().clear()
                .putString("invitation", PRIVATE).putString("deviceId", PRIVATE).putString("hosts", LAN)
                .putString("bindingRevision", UUID.randomUUID().toString()).commit();
        store = new HubStore(activity, new HubStore.InvitationCodec() {
            public String seal(String value) { throw new AssertionError(); }
            public String open(String value) { return value; }
        });
    }

    private JSONObject info(String host) throws Exception {
        probes.add(host);
        if (LAN.equals(host) && transientLan && probes.size() == 1)
            throw new java.net.NoRouteToHostException();
        if (LAN.equals(host) && localFailure != null) throw localFailure;
        if (REMOTE.equals(host) && failRemote) {
            if (fallback.size() == 1) throw new SocketTimeoutException(PRIVATE);
            throw new HubFileRetryPolicy.HttpFailure(401, PRIVATE);
        }
        JSONObject info = new JSONObject().put("deviceId", PRIVATE).put("connectionsPaused", paused);
        if (tabletCloned) info.put("tablet", new JSONObject().put("desktopCleanupPending", true).put("tabletDisplayCloned", true));
        if (!remoteStates.isEmpty()) {
            info.put("remote", remoteStates.get(Math.min(probes.size() - 1, remoteStates.size() - 1)));
            if (changedComputer && probes.size() > 1) info.put("deviceId", "different");
        }
        if (targetWidth > 0) info.put("capabilities", new JSONObject().put("streamResolution",true));
        if (LAN.equals(host) && learnUsb) info.put("addresses", new JSONArray().put(USB));
        return info;
    }

    @Test public void checkUsesCurrentReceiverSwitchOnlyForComputerInitiatedRequests() throws Exception {
        JSONObject info = new JSONObject().put("remote", new JSONObject().put("healthy", true))
                .put("tablet", new JSONObject().put("running", false).put("healthy", false));
        HubSessionCoordinator coordinator = spy(new HubSessionCoordinator(activity, ignored -> {}));
        doReturn(info).when(coordinator).check();
        assertFalse(coordinator.checkStatus().contains("接收电脑副屏请求"));
        info.put("capabilities", new JSONObject().put("receiverRequests", true));
        String disabled = coordinator.checkStatus();
        assertTrue(disabled.contains("从电脑发起") && disabled.contains("接收电脑副屏请求"));
        assertFalse(disabled.contains("驱动") || disabled.contains("未就绪"));
        store.put("receiverEnabled", "true");
        assertEquals("电脑在线，远程桌面已就绪。", coordinator.checkStatus());
    }

    @Test public void checkPrioritizesHostBlockersWithoutGuessingFromMissingFields() throws Exception {
        JSONObject remote = new JSONObject(), tablet = new JSONObject();
        JSONObject info = new JSONObject().put("remote", remote).put("tablet", tablet);
        assertEquals("电脑在线。", HubConnectionFeedback.computerStatus(info, false));
        remote.put("healthy", "false");
        assertEquals("电脑在线。", HubConnectionFeedback.computerStatus(info, false));
        remote.put("healthy", false);
        assertTrue(HubConnectionFeedback.computerStatus(info, false).contains("串流引擎"));
        tablet.put("desktopCleanupPending", true);
        assertTrue(HubConnectionFeedback.computerStatus(info, false).contains("回收副屏"));
        tablet.put("tabletDisplayCloned", true);
        String clone = HubConnectionFeedback.computerStatus(info, false);
        assertTrue(clone.contains("用作副屏") && clone.contains("扩展"));
        assertFalse(clone.contains("断开虚拟屏"));
        tablet.put("streaming", true);
        assertTrue(HubConnectionFeedback.computerStatus(info, false).contains("未结束的串流"));
        remote.put("backendReleasePending", true);
        assertTrue(HubConnectionFeedback.computerStatus(info, false).contains("正在结束"));
        info.put("connectionsPaused", true);
        String paused = HubConnectionFeedback.computerStatus(info, false);
        assertTrue(paused.contains("恢复接受连接"));
        assertFalse(paused.contains("引擎") || paused.contains("驱动"));
    }

    private JSONObject request(String host, String path) throws Exception {
        if ("prepare-jobs".equals(path)) {
            submissions.add(host);
            if (!jobFailed) throw new SocketTimeoutException(PRIVATE);
            return new JSONObject().put("jobId", PRIVATE);
        }
        if (path.equals("jobs/" + PRIVATE)) {
            if (waitForStage && requestedVersions.isEmpty())
                return new JSONObject().put("state", "running").put("stage", "display").put("stageVersion", 2);
            return new JSONObject().put("state", "failed").put("stage", "failed").put("message", jobFailure)
                    .put("stageDurationsMs", new JSONObject().put("checking", 10).put("display", 25)
                            .put("cleanup", 11).put(PRIVATE, 999));
        }
        assertEquals("jobs/" + PRIVATE + "/cancel", path);
        return new JSONObject();
    }

    private String prepare(String link) throws Exception {
        return prepare(link, null);
    }

    // Static mocks are thread-local. Exercise the real coordinator and policy with a synchronous race.
    private String prepare(String link, HubSessionLease.Reconnect reconnect) throws Exception {
        try (MockedStatic<HubNetworkStamp> network = mockStatic(HubNetworkStamp.class);
             MockedStatic<HubRoutes> routes = mockStatic(HubRoutes.class);
             MockedStatic<HubSessionLease> leases = mockStatic(HubSessionLease.class);
             MockedStatic<HubProbeRace> race = mockStatic(HubProbeRace.class);
             MockedConstruction<HubControlClient> clients = mockConstruction(HubControlClient.class, (client, context) -> {
                 String host = (String) context.arguments().get(0);
                 when(client.probeInfo(anyLong())).thenAnswer(call -> info(host));
                 when(client.request(anyString(), nullable(JSONObject.class))).thenAnswer(call -> {
                     if ("prepare-jobs".equals(call.getArgument(0))) submittedMode = call.getArgument(1);
                     return request(host, call.getArgument(0));
                 });
                 when(client.awaitJobChange(eq(PRIVATE), anyInt())).thenAnswer(call -> {
                     requestedVersions.add(call.getArgument(1));
                     if (requestedVersions.size() == 1)
                         return new JSONObject().put("state", "running").put("stage", "capture").put("stageVersion", 4);
                     return request(host, "jobs/" + PRIVATE);
                 });
             })) {
            network.when(HubNetworkStamp::current).thenReturn("network");
            network.when(() -> HubNetworkStamp.current(any(HubRoutes.class))).thenReturn("network");
            HubRoutes view = mock(HubRoutes.class);
            when(view.classify(anyString())).thenAnswer(call -> HubRoutes.type(call.getArgument(0)));
            when(view.priority(anyString())).thenCallRealMethod();
            routes.when(HubRoutes::snapshot).thenReturn(view);
            routes.when(() -> HubRoutes.usableAddresses(anyString())).thenCallRealMethod();
            routes.when(() -> HubRoutes.isUsableIpv4(anyString())).thenCallRealMethod();
            routes.when(() -> HubRoutes.isIpv4(anyString())).thenCallRealMethod();
            routes.when(() -> HubRoutes.type(LAN)).thenReturn("lan");
            routes.when(() -> HubRoutes.type(USB)).thenReturn("usb");
            routes.when(() -> HubRoutes.type(REMOTE)).thenReturn("remote");
            race.when(() -> HubProbeRace.first(anyList(), any(), any(), anyLong())).thenAnswer(call -> {
                String host = call.<List<String>>getArgument(0).get(0);
                return new HubProbeRace.Match<>(host, call.<HubProbeRace.Probe<?>>getArgument(1).check(host));
            });
            if (verifyFirst) {
                HubSessionCoordinator checker = new HubSessionCoordinator(activity, ignored -> { });
                ReflectionHelpers.setField(checker, "store", store);
                checker.check();
                assertEquals(Arrays.asList(USB, LAN), store.candidates("auto"));
            }
            HubSessionCoordinator coordinator = new HubSessionCoordinator(activity, progress::add, (budget, snapshot) -> {
                assertTrue(budget.remaining(Long.MAX_VALUE) <= 45000);
                fallback.add(snapshot);
                return Collections.singletonList(REMOTE);
            });
            ReflectionHelpers.setField(coordinator, "store", store);
            IOException error = assertThrows(IOException.class,
                    () -> coordinator.prepare(remoteStates.isEmpty() ? "tablet" : "remote", 0, link, false,
                            "", reconnect, targetWidth, targetHeight, targetFps));
            assertThrows(IOException.class, () -> coordinator.prepare("tablet", 0, link, false));
            assertEquals("正在检查已绑定的电脑…", progress.get(0));
            String visible = progress.toString() + error.getMessage() + store.get("sessionDiagnostics", "");
            for (String value : Arrays.asList(PRIVATE, LAN, USB, REMOTE)) assertFalse(visible.contains(value));
            return error.getMessage();
        }
    }

    private void highRefreshTablet() {
        int id = activity.getWindowManager().getDefaultDisplay().getMode().getModeId();
        Display.Mode panel = ReflectionHelpers.callConstructor(Display.Mode.class,
                ReflectionHelpers.ClassParameter.from(int.class, id),
                ReflectionHelpers.ClassParameter.from(int.class, 3048),
                ReflectionHelpers.ClassParameter.from(int.class, 2032),
                ReflectionHelpers.ClassParameter.from(float.class, 120f));
        org.robolectric.shadows.ShadowDisplayManager.setSupportedModes(Display.DEFAULT_DISPLAY, panel);
        store.put("tabletWirelessFps", "90");
    }

    private static JSONObject engine(boolean live, boolean busy, boolean pending) throws Exception {
        return new JSONObject().put("healthy", true).put("streaming", live)
                .put("backendBusy", busy).put("backendReleasePending", pending);
    }

    @Test public void remoteDrainPollsForConfirmedFreeAndSubmitsOnlyOnce() throws Exception {
        remoteStates.add(engine(false, true, true));
        remoteStates.add(engine(false, true, false));
        remoteStates.add(engine(false, false, false));
        assertTrue(prepare("lan").contains("未重复提交"));
        assertEquals(Arrays.asList(LAN, LAN, LAN), probes);
        assertEquals(Collections.singletonList(LAN), submissions);
        assertEquals("remote", submittedMode.getString("mode"));
        assertTrue(progress.toString().contains("等待电脑释放串流"));
    }

    @Test public void activeVideoIsNotAStaleAppEvenWhenBackendBusyIsFalse() throws Exception {
        remoteStates.add(engine(true, false, false));
        assertTrue(prepare("lan").contains("原设备断开"));
        assertEquals(Collections.singletonList(LAN), probes);
        assertTrue(submissions.isEmpty());
    }

    @Test public void persistentBusyStateStopsPollingWithoutClaimingAnotherUserIsActive() throws Exception {
        remoteStates.add(engine(false, true, false));
        String failure = prepare("lan");
        assertTrue(failure.contains("引擎仍被占用"));
        assertFalse(failure.contains("原设备断开"));
        assertEquals(9, probes.size());
        assertTrue(submissions.isEmpty());
        JSONObject diagnostics = new JSONObject(HubSessionDiagnostics.read(activity));
        assertTrue(HubConnectionFeedback.sessionHint(diagnostics).contains("引擎仍被占用"));
    }

    @Test public void recoveryReusesLiveVideoOnlyAfterTheOldLeaseConfirms() throws Exception {
        remoteStates.add(engine(true, true, false));
        HubSessionLease.Reconnect ticket = recoveryTicket();
        when(ticket.confirmRecovery(any())).thenReturn(true);
        prepare("lan", ticket);
        verify(ticket).confirmRecovery(any());
        assertEquals(Collections.singletonList(LAN), submissions);
        assertEquals(ticket.leaseId(), submittedMode.getString("leaseId"));
        assertFalse(submittedMode.has("streamSizeOverride"));
    }

    @Test public void replacementStreamDuringDrainBlocksWithoutAnyCancelOrJob() throws Exception {
        remoteStates.add(engine(false, true, false));
        remoteStates.add(engine(true, true, false));
        assertTrue(prepare("lan").contains("原设备断开"));
        assertEquals(2, probes.size());
        assertTrue(submissions.isEmpty());
    }

    @Test public void incompleteStatusCannotProveIdleDuringDrain() throws Exception {
        remoteStates.add(engine(false, true, false));
        remoteStates.add(new JSONObject().put("healthy", true));
        assertTrue(prepare("lan").contains("无法确认"));
        assertTrue(submissions.isEmpty());
    }

    @Test public void changedIdentityDuringDrainCannotAuthorizeAnotherPrepare() throws Exception {
        changedComputer = true;
        remoteStates.add(engine(false, true, true));
        remoteStates.add(engine(false, false, false));
        assertTrue(prepare("lan").contains("其他电脑"));
        assertTrue(submissions.isEmpty());
    }

    @Test public void firstLanJobFitsThePanelAt60EvenWith90Selected() throws Exception {
        highRefreshTablet();
        prepare("lan");
        assertEquals(Collections.singletonList(LAN), submissions);
        assertEquals(1920, submittedMode.getInt("width"));
        assertEquals(1280, submittedMode.getInt("height"));
        assertEquals(60, submittedMode.getInt("refreshRate"));
        assertEquals("", store.tabletSize());
    }

    @Test public void remoteFallbackUsesTheSame90LimitAfterFirstFrame() throws Exception {
        highRefreshTablet();
        store.saveTabletSize(store.get("bindingRevision", ""), "auto");
        localFailure = new SocketTimeoutException(PRIVATE);
        prepare("lan");
        assertEquals(Collections.singletonList(REMOTE), submissions);
        assertEquals(90, submittedMode.getInt("refreshRate"));
    }

    @Test public void rejectedSizeReturnsToBalancedOnNextAttemptWithoutResubmitting() throws Exception {
        jobFailed = true;
        jobFailure = "显示驱动未接受副屏分辨率和方向（-2），当前显示模式未更改。";
        store.saveTabletSize(store.get("bindingRevision", ""), "2400x1600");
        assertTrue(prepare("lan").contains("自动中档"));
        assertEquals(Collections.singletonList(LAN), submissions);
        assertEquals(2400, submittedMode.getInt("width"));
        assertEquals("auto", store.tabletSize());
    }

    @Test public void clonedDisplayKeepsTheSavedResolution() throws Exception {
        tabletCloned = true;
        jobFailed = true;
        jobFailure = "副屏处于复制模式，请在电脑显示设置中断开虚拟屏后重试。";
        store.saveTabletSize(store.get("bindingRevision", ""), "2400x1600");
        String message = prepare("lan");
        assertTrue(message.contains("复制模式") && message.contains("扩展这些显示器"));
        assertEquals(Collections.singletonList(LAN), submissions);
        assertEquals("2400x1600", store.tabletSize());
    }

    @Test public void waitsOnlyOnTheLastObservedVersionOfTheSameJob() throws Exception {
        jobFailed = waitForStage = true;
        prepare("auto");
        assertEquals(Arrays.asList(2, 4), requestedVersions);
        assertEquals(Collections.singletonList(LAN), submissions);
        assertTrue(fallback.isEmpty());
    }

    private HubSessionLease.Reconnect recoveryTicket() {
        HubSessionLease.Reconnect ticket = mock(HubSessionLease.Reconnect.class);
        when(ticket.leaseId()).thenReturn(PRIVATE);
        when(ticket.recovering()).thenReturn(true);
        when(ticket.recoveryRemainingMs()).thenReturn(14000L);
        return ticket;
    }

    @Test public void rateOnlyChangeCanRaiseALiveWirelessSessionWithoutPinningTheSize() throws Exception {
        highRefreshTablet();
        store.put("tabletWirelessFps", "60");
        store.saveTabletSize(store.get("bindingRevision", ""), "auto");
        HubSessionLease.Reconnect ticket = mock(HubSessionLease.Reconnect.class);
        when(ticket.leaseId()).thenReturn(PRIVATE);
        when(ticket.tabletFps()).thenReturn(60);
        when(ticket.wirelessCap()).thenReturn(90);
        prepare("lan", ticket);
        assertEquals(90, submittedMode.getInt("refreshRate"));
        assertEquals(1920, submittedMode.getInt("width"));
        assertEquals(1280, submittedMode.getInt("height"));
        assertEquals("auto", store.tabletSize());
        assertEquals(60, HubTransportPolicy.wirelessTabletFps(store));
    }

    @Test public void oneConfirmationCanRaiseTheRateAndChangeTheSizeOverRemote() throws Exception {
        highRefreshTablet();
        store.saveTabletSize(store.get("bindingRevision", ""), "auto");
        localFailure = new SocketTimeoutException(PRIVATE);
        HubSessionLease.Reconnect ticket = mock(HubSessionLease.Reconnect.class);
        when(ticket.leaseId()).thenReturn(PRIVATE);
        when(ticket.tabletFps()).thenReturn(60);
        when(ticket.wirelessCap()).thenReturn(90);
        targetWidth = 2400;
        targetHeight = 1600;
        targetFps = 90;
        prepare("lan", ticket);
        assertEquals(Collections.singletonList(REMOTE), submissions);
        assertEquals(90, submittedMode.getInt("refreshRate"));
        assertEquals(2400, submittedMode.getInt("width"));
        assertEquals(1600, submittedMode.getInt("height"));
        assertEquals("auto", store.tabletSize());
    }

    @Test public void recoveryConflictAfterRouteChangeIsNotReportedAsAnotherConnection() throws Exception {
        localFailure = new SocketTimeoutException(PRIVATE);
        HubSessionLease.Reconnect ticket = recoveryTicket();
        when(ticket.confirmRecovery(any())).thenThrow(new HubFileRetryPolicy.HttpFailure(409, PRIVATE));
        String error = prepare("lan", ticket);
        assertEquals(Arrays.asList(LAN, REMOTE), probes);
        assertTrue(submissions.isEmpty());
        assertTrue(error.startsWith("异地网络 · 核对电脑上的原会话"));
        assertFalse(error.contains("其他连接"));
        assertTrue(error.contains("手动连接"));
        assertTrue(error.contains("局域网 / Wi-Fi · 验证绑定：等待电脑响应超时"));
        verify(ticket).confirmRecovery(any());
        verify(ticket).abandon();
    }

    @Test public void pausedHostDoesNotNeedALeaseCheckOrAnExpiryGuess() throws Exception {
        paused = true;
        HubSessionLease.Reconnect ticket = recoveryTicket();
        String error = prepare("auto", ticket);
        assertTrue(error.contains("恢复接收"));
        assertFalse(error.contains("失效"));
        assertTrue(submissions.isEmpty());
        verify(ticket, never()).confirmRecovery(any());
        verify(ticket).abandon();
    }

    @Test public void expiryDuringLeaseCheckDoesNotSuggestTheComputerPaused() throws Exception {
        HubSessionLease.Reconnect ticket = recoveryTicket();
        when(ticket.confirmRecovery(any())).thenAnswer(call -> {
            when(ticket.recoveryRemainingMs()).thenReturn(0L);
            return false;
        });
        String error = prepare("auto", ticket);
        assertTrue(error.contains("恢复时间已过"));
        assertFalse(error.contains("暂停"));
        assertTrue(submissions.isEmpty());
        verify(ticket).abandon();
    }

    @Test public void expiryBetweenLeaseConfirmationAndSubmissionStopsTheRequest() throws Exception {
        HubSessionLease.Reconnect ticket = recoveryTicket();
        when(ticket.confirmRecovery(any())).thenReturn(true);
        when(ticket.recoveryRemainingMs()).thenAnswer(call ->
                progress.contains("正在提交连接请求…") ? 0L : 14000L);
        String error = prepare("auto", ticket);
        verify(ticket).confirmRecovery(any());
        assertTrue(submissions.isEmpty());
        assertTrue(error.contains("恢复时间已过"));
        assertFalse(error.contains("未收到提交确认"));
        verify(ticket).abandon();
    }

    @Test public void confirmedRecoveryAfterRouteChangeSubmitsOnceEvenIfTheReplyIsLost() throws Exception {
        highRefreshTablet();
        store.saveTabletSize(store.get("bindingRevision", ""), "auto");
        localFailure = new SocketTimeoutException(PRIVATE);
        HubSessionLease.Reconnect ticket = recoveryTicket();
        when(ticket.confirmRecovery(any())).thenReturn(true);
        when(ticket.tabletFps()).thenReturn(60);
        String error = prepare("lan", ticket);
        assertEquals(60, submittedMode.getInt("refreshRate"));
        assertEquals(Arrays.asList(LAN, REMOTE), probes);
        assertEquals(Collections.singletonList(REMOTE), submissions);
        assertTrue(error.contains("未重复提交"));
        verify(ticket).confirmRecovery(any());
        verify(ticket).abandon();
    }

    @Test public void deniedRecoveryHeartbeatNeverFallsBackOrSubmitsANewJob() throws Exception {
        HubSessionLease.Reconnect ticket = recoveryTicket();
        when(ticket.confirmRecovery(any())).thenThrow(new HubFileRetryPolicy.HttpFailure(403, PRIVATE));
        String error = prepare("auto", ticket);
        assertTrue(error.contains("授权"));
        assertEquals(Collections.singletonList(LAN), probes);
        assertTrue(fallback.isEmpty());
        assertTrue(submissions.isEmpty());
        verify(ticket).confirmRecovery(any());
        verify(ticket).abandon();
    }

    @Test public void expiredRecoveryDoesNotProbeOrStartNewSession() throws Exception {
        HubSessionLease.Reconnect ticket = mock(HubSessionLease.Reconnect.class);
        when(ticket.recovering()).thenReturn(true);
        when(ticket.recoveryRemainingMs()).thenReturn(0L);
        assertTrue(prepare("auto", ticket).contains("恢复时间已过"));
        assertTrue(probes.isEmpty());
        assertTrue(submissions.isEmpty());
        assertTrue(fallback.isEmpty());
        verify(ticket, never()).confirmRecovery(any());
        verify(ticket).abandon();
    }

    @Test public void recentVerifiedLanIsRecheckedBeforeNewlyAdvertisedUsb() throws Exception {
        verifyFirst = learnUsb = true;
        prepare("auto");
        assertEquals(Arrays.asList(LAN, LAN), probes);
        assertEquals(Collections.singletonList(LAN), submissions);
        assertTrue(progress.get(1).contains("最近验证的局域网"));
        assertTrue(fallback.isEmpty());
    }

    @Test public void snapshotIsRefreshedOnlyOnceAndDenialKeepsBothEarlierFailures() throws Exception {
        store.put("hosts", LAN + "," + REMOTE);
        localFailure = new SocketTimeoutException(PRIVATE);
        failRemote = true;
        String error = prepare("lan");
        assertEquals(Arrays.asList(true, false), fallback);
        assertEquals(Arrays.asList(LAN, REMOTE, REMOTE), probes);
        assertTrue(submissions.isEmpty());
        assertTrue(error.split("\n")[0].contains("授权"));
        assertTrue(error.contains("局域网 / Wi-Fi · 验证绑定：等待电脑响应超时"));
        assertTrue(error.contains("异地网络 · 验证异地地址：等待电脑响应超时"));
    }

    @Test public void lostSubmissionReplyIsNotAnInvitationToStartAnotherSession() throws Exception {
        String error = prepare("auto");
        assertTrue(error.contains("未重复提交"));
        assertEquals(Collections.singletonList(LAN), submissions);
        assertTrue(fallback.isEmpty());
    }

    @Test public void authorizationFailureNeverStartsTunnelOrCreatesSession() throws Exception {
        localFailure = new HubFileRetryPolicy.HttpFailure(403, PRIVATE);
        store.put("hosts", LAN + "," + REMOTE);
        String error = prepare("auto");
        assertTrue(error.contains("授权"));
        assertFalse(error.contains("超时"));
        assertEquals(Collections.singletonList(LAN), probes);
        assertTrue(fallback.isEmpty());
        assertTrue(submissions.isEmpty());
    }

    @Test public void wirelessRetainsTheFailedDirectPathAndLastRealHostStage() throws Exception {
        localFailure = new SocketTimeoutException(PRIVATE);
        jobFailed = true;
        String error = prepare("lan");
        assertEquals(Collections.singletonList(false), fallback);
        assertEquals(Arrays.asList(LAN, REMOTE), probes);
        assertEquals(Collections.singletonList(REMOTE), submissions);
        assertTrue(error.startsWith("异地网络 · 配置副屏"));
        assertTrue(error.contains("局域网 / Wi-Fi · 验证绑定"));
        assertTrue(store.get("sessionDiagnostics", "").contains("failed-remote-display"));
    }

    @Test public void usbUsesAnotherRouteForMetadataOnly() throws Exception {
        learnUsb = true;
        String error = prepare("usb");
        assertEquals(Arrays.asList(LAN, USB), probes);
        assertEquals(Collections.singletonList(USB), submissions);
        assertTrue(fallback.isEmpty());
        assertTrue(error.startsWith("USB 网络 · 提交连接请求"));
        assertTrue(error.contains("未找到 USB 地址"));
    }

    @Test public void localRecoveryCanOutlastOneRouteMissWithoutResubmission() throws Exception {
        store.saveTransport(new HubTransports.Settings("lan", "", ""));
        transientLan = true;
        HubSessionLease.Reconnect ticket = recoveryTicket();
        when(ticket.confirmRecovery(any())).thenReturn(true);
        String error = prepare("lan", ticket);
        assertEquals(Arrays.asList(LAN, LAN), probes);
        assertTrue(fallback.isEmpty());
        verify(ticket).confirmRecovery(any());
        assertEquals(Collections.singletonList(LAN), submissions);
        assertTrue(error.contains("未重复提交"));
        verify(ticket).abandon();
    }

    @Test public void localRecoveryStopsAfterSecondMiss() throws Exception {
        store.saveTransport(new HubTransports.Settings("lan", "", ""));
        localFailure = new java.net.NoRouteToHostException();
        HubSessionLease.Reconnect ticket = recoveryTicket();
        prepare("auto", ticket);
        assertEquals(Arrays.asList(LAN, LAN), probes);
        verify(ticket, never()).confirmRecovery(any());
        assertTrue(submissions.isEmpty());
        assertTrue(fallback.isEmpty());
    }

    @Test public void localRecoveryNeverRetriesIdentityFailure() throws Exception {
        store.saveTransport(new HubTransports.Settings("lan", "", ""));
        localFailure = new HubTransportProbe.WrongComputer();
        HubSessionLease.Reconnect ticket = recoveryTicket();
        prepare("lan", ticket);
        assertEquals(Collections.singletonList(LAN), probes);
        verify(ticket, never()).confirmRecovery(any());
        assertTrue(submissions.isEmpty());
    }

    @Test public void localProviderCannotUseSavedRemoteOrStartVpn() throws Exception {
        store.saveTransport(new HubTransports.Settings("lan", "", ""));
        store.put("hosts", LAN + "," + REMOTE);
        localFailure = new SocketTimeoutException(PRIVATE);
        assertTrue(prepare("auto").contains("局域网"));
        assertEquals(Collections.singletonList(LAN), probes);
        assertTrue(fallback.isEmpty());
        assertTrue(submissions.isEmpty());
    }

    @Test public void manualProviderCannotUseAdvertisedAlternativesOrStartVpn() throws Exception {
        store.saveTransport(new HubTransports.Settings("manual", "", LAN));
        store.put("hosts", USB + "," + REMOTE);
        localFailure = new SocketTimeoutException(PRIVATE);
        assertTrue(prepare("auto").contains("局域网"));
        assertEquals(Collections.singletonList(LAN), probes);
        assertTrue(fallback.isEmpty());
        assertTrue(submissions.isEmpty());
    }
}
