package com.limelight.streamhub.networking;

import android.app.Activity;
import android.content.Intent;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.os.Bundle;
import android.os.Looper;
import com.limelight.streamhub.HubActivity;
import com.limelight.streamhub.HubTransports;
import com.limelight.streamhub.HubBrowserAuthorization;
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
    @Test public void pausedSavedAccountDoesNotRequireInteractiveLogin() throws Exception {
        var state = new EmbeddedNetwork.Status(new JSONObject("{\"BackendState\":\"Stopped\",\"SavedAccount\":{\"LoginName\":\"saved@example.invalid\"}}"),
                new HubTransports.Settings("tailscale", "", ""), "");
        assertTrue(state.loggedIn());
        assertTrue(state.addresses.isEmpty());
        assertEquals("saved@example.invalid", state.account);
    }

    @Test public void expiredAccountStillRequiresAuthentication() throws Exception {
        var state = new EmbeddedNetwork.Status(new JSONObject("{\"BackendState\":\"NeedsLogin\",\"SavedAccount\":{\"LoginName\":\"saved@example.invalid\"}}"),
                new HubTransports.Settings("tailscale", "", ""), "");
        assertFalse(state.loggedIn());
    }

    @Test public void emptyPausedAccountIsNotAuthenticated() throws Exception {
        var state = new EmbeddedNetwork.Status(new JSONObject("{\"BackendState\":\"Stopped\"}"),
                new HubTransports.Settings("tailscale", "", ""), "");
        assertFalse(state.loggedIn());
    }

    @Test public void browserUsesExistingSessionAndExplicitReturnAction() {
        Context context = org.robolectric.RuntimeEnvironment.getApplication();
        String url = "https://login.tailscale.com/a/synthetic";
        Intent browser = HubBrowserAuthorization.open(context, new HubTransports.Settings("tailscale", "", ""), url);
        assertEquals(Intent.ACTION_VIEW, browser.getAction());
        assertEquals(url, browser.getDataString());
        assertTrue(browser.hasExtra("android.support.customtabs.extra.SESSION"));
        var items = browser.<Bundle>getParcelableArrayListExtra("android.support.customtabs.extra.MENU_ITEMS");
        assertEquals(1, items.size());
        assertEquals("打开我控制", items.get(0).getString("android.support.customtabs.customaction.MENU_ITEM_TITLE"));
        PendingIntent action = items.get(0).getParcelable("android.support.customtabs.customaction.PENDING_INTENT");
        Intent back = shadowOf(action).getSavedIntent();
        assertEquals(HubActivity.class.getName(), back.getComponent().getClassName());
        assertNull(back.getData());
        assertNull(back.getExtras());
    }

    @Test public void browserRejectsUntrustedAuthorizationOrigin() {
        Context context = org.robolectric.RuntimeEnvironment.getApplication();
        assertThrows(IllegalArgumentException.class, () -> HubBrowserAuthorization.open(context,
                new HubTransports.Settings("tailscale", "", ""), "https://example.invalid/login"));
    }

    @Test public void loginCompletionNotificationOnlyReturnsToTheApp() {
        Context context = org.robolectric.RuntimeEnvironment.getApplication();
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        manager.createNotificationChannel(new android.app.NotificationChannel("streamhub-network", "Network", NotificationManager.IMPORTANCE_LOW));
        EmbeddedVpnService.showLoginReady(context);
        Notification notification = shadowOf(manager).getNotification(47022);
        assertEquals("账号已授权，点按返回我控制", notification.extras.getString(Notification.EXTRA_TEXT));
        assertEquals(HubActivity.class.getName(), shadowOf(notification.contentIntent).getSavedIntent().getComponent().getClassName());
        assertEquals("打开我控制", notification.actions[0].title);
        assertEquals(0, notification.flags & Notification.FLAG_ONGOING_EVENT);
        assertNotEquals(0, notification.flags & Notification.FLAG_AUTO_CANCEL);
    }

    @Test public void clearingLoginNoticePreservesTunnelNotification() {
        Context context = org.robolectric.RuntimeEnvironment.getApplication();
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        manager.createNotificationChannel(new android.app.NotificationChannel("streamhub-network", "Network", NotificationManager.IMPORTANCE_LOW));
        manager.notify(47021, new Notification.Builder(context, "streamhub-network").setContentTitle("Tunnel").build());
        EmbeddedVpnService.showLoginReady(context);
        EmbeddedVpnService.clearLoginReady(context);
        assertNull(shadowOf(manager).getNotification(47022));
        assertNotNull(shadowOf(manager).getNotification(47021));
    }

    @Test public void cancellingLoginClearsCompletionNotice() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.resumeAndCapture().complete(null, null);
            EmbeddedVpnService.showLoginReady(fixture.activity);
            var field = HubActivity.class.getDeclaredField("cancelNetworkLoginButton");
            field.setAccessible(true);
            ((android.view.View) field.get(fixture.activity)).performClick();
            NotificationManager manager = (NotificationManager) fixture.activity.getSystemService(Context.NOTIFICATION_SERVICE);
            assertNull(shadowOf(manager).getNotification(47022));
        }
    }

    @Test public void browserBackgroundObservationKeepsPollingAndNeverConnectsBeforeReturn() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.resumeAndCapture().complete(null, null);
            var field = HubActivity.class.getDeclaredField("loginBrowserOpen");
            field.setAccessible(true);
            field.set(fixture.activity, true);
            fixture.controller.pause();
            clearInvocations(fixture.network);
            var poll = HubActivity.class.getDeclaredMethod("pollBrowserLogin");
            poll.setAccessible(true);
            poll.invoke(fixture.activity);
            var callback = ArgumentCaptor.forClass(EmbeddedNetwork.Callback.class);
            verify(fixture.network).status(callback.capture());
            callback.getValue().complete(account(), null);
            verify(fixture.network, never()).prepareVpn();
            verify(fixture.network, never()).connect(any(), any());
            assertNull(shadowOf(fixture.activity).getNextStartedActivity());
        }
    }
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
