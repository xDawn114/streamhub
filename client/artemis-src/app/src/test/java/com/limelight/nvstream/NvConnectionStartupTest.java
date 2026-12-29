package com.limelight.nvstream;

import com.limelight.nvstream.http.ComputerDetails;
import com.limelight.nvstream.http.HostHttpResponseException;
import com.limelight.nvstream.http.NvApp;
import com.limelight.nvstream.http.NvHTTP;
import com.limelight.shadows.ShadowMoonBridge;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.MockedConstruction;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import okhttp3.HttpUrl;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE, application = android.app.Application.class, shadows = ShadowMoonBridge.class)
public class NvConnectionStartupTest {
    private final NvApp desktop = new NvApp("Desktop", "desktop", 7, false);
    private final NvConnectionListener listener = mock(NvConnectionListener.class);
    private final NvConnection.StartupTimeline timeline = mock(NvConnection.StartupTimeline.class);
    private NvHTTP http;
    private int errorCode;

    private static String info(int paired, String state, int game, String uuid) {
        return "<root status_code=\"200\"><uniqueid>host</uniqueid><appversion>1</appversion>"
                + "<PairStatus>" + paired + "</PairStatus><state>" + state + "</state>"
                + "<currentgame>" + game + "</currentgame>"
                + (uuid == null ? "" : "<currentgameuuid>" + uuid + "</currentgameuuid>") + "</root>";
    }

    private boolean start(String xml, NvApp app, int width, boolean managed) throws Exception {
        StreamConfiguration config = new StreamConfiguration.Builder().setApp(app).setResolution(width, 1080)
                .setRemoteConfiguration(StreamConfiguration.STREAM_CFG_LOCAL).build();
        NvConnection connection = new NvConnection(null, new ComputerDetails.AddressTuple("192.0.2.1", 47989),
                47984, "client", config, null, null);
        if (managed) connection.setStartupTimeline(timeline);
        ConnectionContext context = ReflectionHelpers.getField(connection, "context");
        context.connListener = listener;
        try (MockedConstruction<NvHTTP> clients = mockConstruction(NvHTTP.class, (client, ignored) -> {
            ReflectionHelpers.setField(client, "baseUrlHttp", HttpUrl.get("http://192.0.2.1:47989"));
            when(client.getServerInfo(true)).thenReturn(xml);
            when(client.getServerVersion(xml)).thenCallRealMethod();
            when(client.getComputerDetails(xml)).thenCallRealMethod();
            when(client.getPairState(xml)).thenCallRealMethod();
            when(client.getCurrentGame(xml)).thenCallRealMethod();
            when(client.getCurrentGameUUID(xml)).thenCallRealMethod();
            when(client.getServerCodecModeSupport(xml)).thenCallRealMethod();
            when(client.getAppByName("Desktop")).thenReturn(desktop);
            if (errorCode == 599) when(client.quitApp()).thenThrow(new HostHttpResponseException(599, "denied"));
            else when(client.quitApp()).thenReturn(true);
            when(client.launchApp(any(), anyString(), anyString(), anyInt(), anyBoolean())).thenAnswer(call -> {
                if (errorCode != 0) throw new HostHttpResponseException(errorCode, "denied");
                return true;
            });
        })) {
            boolean result = ReflectionHelpers.callInstanceMethod(connection, "startApp");
            assertEquals(1, clients.constructed().size());
            http = clients.constructed().get(0);
            verify(http, times(managed ? 1 : 0)).enableStartupTiming();
            verify(http).getServerInfo(true);
            verify(http).getPairState(xml);
            verify(http).getCurrentGame(xml);
            verify(http).getCurrentGameUUID(xml);
            return result;
        }
    }

    @Test public void idleHostIgnoresStaleIdAndLaunchesOnceWithoutAppList() throws Exception {
        assertTrue(start(info(1, "MJOLNIR_SERVER_FREE", 7, null), desktop, 1920, true));
        verify(http, never()).getAppByName(anyString());
        verify(http, never()).quitApp();
        verify(http).launchApp(any(), eq("launch"), eq("desktop"), eq(7), eq(false));
        verify(timeline).stageCompleted("app-launch");
    }

    @Test public void eitherIdOrUuidResumesWithoutQuit() throws Exception {
        for (String xml : new String[]{info(1, "HOST_SERVER_BUSY", 7, null), info(1, "HOST_SERVER_BUSY", 9, "desktop"),
                info(1, "HOST_SERVER_FREE", 0, "desktop")}) {
            assertTrue(start(xml, desktop, 1920, true));
            verify(http).launchApp(any(), eq("resume"), eq("desktop"), eq(7), eq(false));
            verify(http, never()).quitApp();
        }
    }

    @Test public void unpairedOrUnsupportedHostStopsBeforeSessionMutation() throws Exception {
        for (int paired = 0; paired <= 1; paired++) {
            String xml = info(paired, "MJOLNIR_SERVER_FREE", 0, null);
            assertFalse(start(xml, desktop, 5120, true));
            verify(http, times(paired)).getServerCodecModeSupport(xml);
            verify(http, never()).quitApp();
            verify(http, never()).launchApp(any(), anyString(), any(), anyInt(), anyBoolean());
        }
        verify(listener).displayMessage(contains("not paired"));
        verify(listener).displayMessage(contains("above 4K"));
    }

    @Test public void resumeDenialAndMinimizedWindowNeverFallThroughToLaunch() throws Exception {
        for (int code : new int[]{470, 525}) {
            errorCode = code;
            assertFalse(start(info(1, "HOST_SERVER_BUSY", 7, null), desktop, 1920, true));
            verify(http, never()).quitApp();
            verify(http, never()).launchApp(any(), eq("launch"), any(), anyInt(), anyBoolean());
        }
        verify(listener).displayMessage(contains("470"));
        verify(listener).displayMessage(contains("minimized"));
        verify(timeline, times(2)).stageCompleted("app-resume");
    }

    @Test public void standaloneNameLookupStillResumesAndInputOnlyDoesNotQuit() throws Exception {
        String xml = info(1, "HOST_SERVER_BUSY", 7, null);
        assertTrue(start(xml, new NvApp("Desktop"), 1920, false));
        verify(http).getAppByName("Desktop");
        verify(http).launchApp(any(), eq("resume"), eq("desktop"), eq(7), eq(false));
        assertTrue(start(xml, new NvApp("Input", NvApp.REMOTE_INPUT_UUID, 8, false), 1920, false));
        verify(http, never()).quitApp();
        verify(http).launchApp(any(), eq("launch"), eq(NvApp.REMOTE_INPUT_UUID), eq(8), eq(false));
    }

    @Test public void anotherSessionMustQuitSuccessfullyBeforeLaunch() throws Exception {
        String xml = info(1, "HOST_SERVER_BUSY", 9, "other");
        errorCode = 599;
        assertFalse(start(xml, desktop, 1920, true));
        verify(http).quitApp();
        verify(http, never()).launchApp(any(), anyString(), any(), anyInt(), anyBoolean());
        verify(listener).displayMessage(contains("599"));
        errorCode = 0;
        assertTrue(start(xml, desktop, 1920, true));
        org.mockito.InOrder order = inOrder(http);
        order.verify(http).quitApp();
        order.verify(http).launchApp(any(), eq("launch"), eq("desktop"), eq(7), eq(false));
    }
}
