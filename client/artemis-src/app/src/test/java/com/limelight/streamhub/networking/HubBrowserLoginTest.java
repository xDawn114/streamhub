package com.limelight.streamhub.networking;

import android.app.Activity;
import android.content.Intent;
import android.os.Looper;
import com.limelight.streamhub.HubActivity;
import com.limelight.streamhub.HubTransports;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE, application = android.app.Application.class)
public class HubBrowserLoginTest {
    @Test public void browserReturnStartsTunnelAfterExplicitSystemConsent() throws Exception {
        try (var fixture = new Fixture()) {
            when(fixture.network.prepareVpn()).thenReturn(new Intent("test.vpn.consent"));
            fixture.resumeWithAccount();
            var consent = shadowOf(fixture.activity).getNextStartedActivityForResult();
            assertEquals("test.vpn.consent", consent.intent.getAction());
            verify(fixture.network, never()).connect(any(), any());
            fixture.activityResult(consent.requestCode, Activity.RESULT_OK);
            verify(fixture.network).connect(any(), any());
        }
    }

    @Test public void cancellingWaitDiscardsLateAccountObservation() throws Exception {
        try (var fixture = new Fixture()) {
            var callback = fixture.resumeAndCapture();
            var field = HubActivity.class.getDeclaredField("cancelNetworkLoginButton");
            field.setAccessible(true);
            ((android.view.View) field.get(fixture.activity)).performClick();
            callback.complete(account(), null);
            verify(fixture.network, never()).prepareVpn();
            verify(fixture.network, never()).connect(any(), any());
        }
    }

    @Test public void decliningSystemConsentNeverStartsTunnel() throws Exception {
        try (var fixture = new Fixture()) {
            when(fixture.network.prepareVpn()).thenReturn(new Intent("test.vpn.consent"));
            fixture.resumeWithAccount();
            var consent = shadowOf(fixture.activity).getNextStartedActivityForResult();
            fixture.activityResult(consent.requestCode, Activity.RESULT_CANCELED);
            verify(fixture.network, never()).connect(any(), any());
        }
    }

    @Test public void existingVpnConsentStartsTunnelWithoutAnotherPrompt() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.resumeWithAccount();
            verify(fixture.network).connect(any(), any());
            assertNull(shadowOf(fixture.activity).getNextStartedActivityForResult());
        }
    }

    private static EmbeddedNetwork.Status account() throws Exception {
        return new EmbeddedNetwork.Status(new JSONObject("{\"BackendState\":\"Running\",\"TailscaleIPs\":[\"100.75.1.2\"]}"),
                new HubTransports.Settings("tailscale", "", ""), "");
    }

    private static final class Fixture implements AutoCloseable {
        final org.robolectric.android.controller.ActivityController<HubActivity> controller =
                Robolectric.buildActivity(HubActivity.class).create().start();
        final HubActivity activity = controller.get();
        final EmbeddedNetwork network = mock(EmbeddedNetwork.class);

        Fixture() throws Exception {
            var field = HubActivity.class.getDeclaredField("network");
            field.setAccessible(true);
            field.set(activity, network);
            var begin = HubActivity.class.getDeclaredMethod("beginBrowserWait");
            begin.setAccessible(true);
            begin.invoke(activity);
        }

        EmbeddedNetwork.Callback resumeAndCapture() {
            controller.resume();
            shadowOf(Looper.getMainLooper()).idle();
            var callback = ArgumentCaptor.forClass(EmbeddedNetwork.Callback.class);
            verify(network).status(callback.capture());
            return callback.getValue();
        }

        void resumeWithAccount() throws Exception { resumeAndCapture().complete(account(), null); }

        void activityResult(int code, int result) throws Exception {
            var method = HubActivity.class.getDeclaredMethod("onActivityResult", int.class, int.class, Intent.class);
            method.setAccessible(true);
            method.invoke(activity, code, result, null);
        }

        @Override public void close() { controller.close(); }
    }
}
