package com.limelight.streamhub;

import android.app.AlertDialog;
import android.app.Application;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.os.Looper;
import com.limelight.Game;
import java.util.concurrent.ScheduledExecutorService;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.robolectric.Shadows.shadowOf;
import static org.robolectric.util.ReflectionHelpers.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, application = Application.class)
public class HubReceiverServiceTest {
    private ServiceController<HubReceiverService> controller;
    private HubReceiverService service;
    private HubControlClient client;
    private HubSessionLease lease;

    @Before public void setUp() throws Exception {
        controller = Robolectric.buildService(HubReceiverService.class);
        service = controller.get();
        // Drive polls explicitly and run responses inline so the test controls the click order.
        ScheduledExecutorService worker = mock(ScheduledExecutorService.class);
        doAnswer(call -> {
            call.<Runnable>getArgument(0).run();
            return null;
        }).when(worker).execute(any());
        setField(service, "worker", worker);
        controller.create();
        HubStore store = new HubStore(service);
        store.put("invitation", "invalid-test-trust");
        store.put("receiverEnabled", "true");
        client = mock(HubControlClient.class);
        setField(service, "control", client);
    }

    @After public void tearDown() {
        Game.instance = null;
        if (lease != null) lease.end();
        HubReceiverService.listen(null);
        controller.destroy();
    }

    private Notification notice() {
        shadowOf(Looper.getMainLooper()).idle();
        return shadowOf(service.getSystemService(NotificationManager.class)).getNotification(18410);
    }

    private Notification poll(String id) throws Exception {
        when(client.request(eq("receiver/poll"), any())).thenReturn(answer(id, "waiting"));
        callInstanceMethod(service, "poll");
        return notice();
    }

    private JSONObject answer(String id, String state) throws Exception {
        return new JSONObject().put("request", new JSONObject().put("id", id).put("state", state));
    }

    private void startLease() {
        lease = HubSessionLease.start(service, "127.0.0.1", "receiver-lease", "remote", "", 100);
    }

    @Test public void idleAndExpiredNoticesCannotOpenHome() throws Exception {
        assertNull(notice().contentIntent);
        PendingIntent review = poll("a").contentIntent;
        assertNotNull(review);
        HubReceiverService.current(service).put("expiresAt", "2000-01-01T00:00:00Z");
        assertNull(HubReceiverService.current(service));
        HubReceiverService.listen(null);
        assertNull(notice().contentIntent);
        assertThrows(PendingIntent.CanceledException.class, review::send);
        assertNull(shadowOf(service.getApplication()).getNextStartedActivity());
    }

    @Test public void preparedLeaseRevokesOldReviewUntilExit() throws Exception {
        PendingIntent review = poll("a").contentIntent;
        startLease();
        HubReceiverService.listen(null);
        assertThrows(PendingIntent.CanceledException.class, review::send);
        assertNull(notice().contentIntent);
        assertTrue(lease.allowsInput(lease.startupTrace()));
        lease.end();
        lease = null;
        assertNotNull(poll("a").contentIntent);
    }

    @Test public void rejectDuringGameKeepsLeaseAndInput() throws Exception {
        Game game = Game.instance = Robolectric.buildActivity(Game.class).get();
        setField(game, "grabbedInput", true);
        startLease();
        HubStartupTrace trace = lease.startupTrace();
        setField(game, "hubSessionLease", lease);
        Notification busy = poll("a");
        assertNull(busy.contentIntent);
        assertEquals(1, busy.actions.length);
        busy.actions[0].actionIntent.send();
        Intent reject = shadowOf(service.getApplication()).getNextStartedService();
        assertEquals("reject", reject.getAction());
        when(client.request(eq("requests/a/respond"), any())).thenReturn(answer("a", "rejected"));
        service.onStartCommand(reject, 0, 1);
        assertNull(notice().contentIntent);
        assertNull(HubReceiverService.current(service));
        assertSame(game, Game.instance);
        assertFalse(game.isFinishing());
        assertTrue((boolean) getField(game, "grabbedInput"));
        assertTrue(HubSessionLease.active());
        assertTrue(lease.allowsInput(trace));
        assertNull(shadowOf(service.getApplication()).getNextStartedActivity());
    }

    @Test public void staleReviewAndRejectCannotTargetReplacement() throws Exception {
        Notification first = poll("a");
        PendingIntent reject = first.actions[1].actionIntent;
        Intent queued = shadowOf(reject).getSavedIntent();
        poll("b");
        assertThrows(PendingIntent.CanceledException.class, first.contentIntent::send);
        assertThrows(PendingIntent.CanceledException.class, reject::send);
        service.onStartCommand(queued, 0, 1);
        verify(client, never()).request(startsWith("requests/"), any());
        assertEquals("b", HubReceiverService.current(service).getString("id"));
    }

    @Test public void reviewRequiresConsentAndRechecksGameAtConfirmation() throws Exception {
        Intent review = shadowOf(poll("a").contentIntent).getSavedIntent();
        assertEquals(Intent.ACTION_MAIN, review.getAction());
        assertTrue(review.hasCategory(Intent.CATEGORY_LAUNCHER));
        assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK, review.getFlags());
        try (var home = Robolectric.buildActivity(HubActivity.class).create()) {
            HubActivity activity = home.get();
            setField(activity, "foreground", true);
            activity.onNewIntent(review);
            AlertDialog dialog = getField(activity, "receiverDialog");
            assertTrue(dialog.isShowing());
            verify(client, never()).request(startsWith("requests/"), any());
            Game.instance = Robolectric.buildActivity(Game.class).get();
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            shadowOf(Looper.getMainLooper()).idle();
            verify(client, never()).request(startsWith("requests/"), any());
            assertFalse(Game.instance.isFinishing());
        }
    }

    @Test public void connectingRequiresTheSameExplicitlyAcceptedRequest() throws Exception {
        poll("a");
        HubReceiverService.Completion completion = mock(HubReceiverService.Completion.class);
        HubReceiverService.respond(service, "a", "connecting", completion);
        verify(client, never()).request(startsWith("requests/"), any());
        when(client.request(eq("requests/a/respond"), any())).thenReturn(
                answer("a", "accepted"), answer("a", "connecting"));
        HubReceiverService.respond(service, "a", "accept", completion);
        assertNull(notice().contentIntent);
        HubReceiverService.respond(service, "b", "connecting", completion);
        HubReceiverService.respond(service, "a", "connecting", completion);
        HubReceiverService.respond(service, "a", "connecting", completion);
        shadowOf(Looper.getMainLooper()).idle();
        verify(completion, times(2)).complete(null);
        verify(completion, times(3)).complete(any(java.util.concurrent.CancellationException.class));
        verify(client, times(2)).request(eq("requests/a/respond"), any());
    }

    @Test public void replacementInvalidatesConsentBeforeConnecting() throws Exception {
        poll("a");
        when(client.request(eq("requests/a/respond"), any())).thenReturn(answer("a", "accepted"));
        HubReceiverService.Completion completion = mock(HubReceiverService.Completion.class);
        HubReceiverService.respond(service, "a", "accept", completion);
        poll("b");
        HubReceiverService.respond(service, "a", "connecting", completion);
        shadowOf(Looper.getMainLooper()).idle();
        verify(client, times(1)).request(eq("requests/a/respond"), any());
        verify(completion).complete(any(java.util.concurrent.CancellationException.class));
        assertEquals("b", HubReceiverService.current(service).getString("id"));
    }
}
