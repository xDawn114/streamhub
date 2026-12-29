package com.limelight.streamhub;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import java.util.HashMap;
import java.util.Map;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE, application = android.app.Application.class)
public class HubMultiBindingTest {
    private static final HubStore.InvitationCodec CODEC = new HubStore.InvitationCodec() {
        public String seal(String value) { return "sealed:" + value; }
        public String open(String value) {
            if (!value.startsWith("sealed:")) throw new IllegalArgumentException("Invalid test ciphertext");
            return value.substring(7);
        }
    };
    private Activity activity;
    private SharedPreferences preferences;
    private HubStore store;
    private org.mockito.MockedStatic<HubNetworkStamp> network;

    @Before public void setUp() {
        network = org.mockito.Mockito.mockStatic(HubNetworkStamp.class);
        network.when(HubNetworkStamp::current).thenReturn("offline");
        activity = Robolectric.buildActivity(Activity.class).setup().get();
        preferences = activity.getSharedPreferences("streamhub-device", Context.MODE_PRIVATE);
        preferences.edit().clear().commit();
        activity.getSharedPreferences("streamhub-session-cleanup", Context.MODE_PRIVATE)
                .edit().clear().commit();
        store = new HubStore(activity, CODEC);
    }

    @org.junit.After public void releaseNetwork() { network.close(); }

    private void bind(String id, String trust) throws Exception {
        store.acceptBinding(trust, "192.168.9.20", new JSONObject()
                .put("deviceId", id).put("deviceName", "Same display name"));
    }

    @Test public void tabletSizeBelongsToOneComputerAndIsForgottenWithItsTrust() throws Exception {
        bind("A", "trust-a");
        String old = store.get("bindingRevision", "");
        store.saveTabletSize(old, "2400x1600");
        bind("B", "trust-b");
        store.saveTabletSize(old, "3096x2064");
        assertEquals("", store.tabletSize());
        store.saveTabletSize(store.get("bindingRevision", ""), "1920x1080");
        store.selectBinding("A");
        assertEquals("2400x1600", store.tabletSize());
        bind("A", "new-trust");
        assertEquals("", store.tabletSize());
        store.selectBinding("B");
        assertEquals("1920x1080", store.tabletSize());
        store.clearBinding();
        assertFalse(preferences.contains("tabletSize-B"));
    }

    @Test public void legacyBindingIsVisibleWithoutRewritingCiphertextOrRevision() {
        preferences.edit().putString("deviceId", "A").putString("invitation", "sealed:trust-a")
                .putString("bindingRevision", "legacy").commit();
        Map<String, ?> before = new HashMap<>(preferences.getAll());
        assertEquals(1, store.bindings().size());
        assertEquals("A", store.bindings().get(0).id);
        assertTrue(store.bindings().get(0).active);
        assertEquals(before, preferences.getAll());
    }

    @Test public void bindAThenBThenARecoversExactTrustPinsPolicyAndAddresses() throws Exception {
        bind("A", "trust-a");
        store.put("cert-A-remote", "pin-a");
        store.put("hosts", "192.168.9.21");
        store.put("lastHost", "192.168.9.21");
        store.put("hostPolicyOwner", "A");
        store.put("hostPolicyMode", "host");
        store.put("hostPolicySnapshot", "{\"auto\":false}");
        String sealed = store.get("invitation", ""), revision = store.get("bindingRevision", "");
        bind("B", "trust-b");
        assertEquals(2, store.bindings().size());
        assertEquals("", store.get("cert-A-remote", ""));
        store.put("cert-B-remote", "pin-b");
        store.selectBinding("A");
        assertEquals("trust-a", store.invitation());
        assertEquals(sealed, store.get("invitation", ""));
        assertEquals("pin-a", store.get("cert-A-remote", ""));
        assertEquals("", store.get("cert-B-remote", ""));
        assertEquals("192.168.9.21", store.get("lastHost", ""));
        assertEquals("192.168.9.21", store.get("hosts", ""));
        assertEquals("host", store.hostPolicyMode());
        assertEquals("{\"auto\":false}", store.get("hostPolicySnapshot", ""));
        assertNotEquals(revision, store.get("bindingRevision", ""));
        store.selectBinding("B");
        assertEquals("trust-b", store.invitation());
        assertEquals("pin-b", store.get("cert-B-remote", ""));
    }

    @Test public void legacyMigrationAndRepeatedStoreRecreationKeepAllDevices() throws Exception {
        preferences.edit().putString("deviceId", "A").putString("invitation", "sealed:trust-a")
                .putString("cert-A-tablet", "pin-a").commit();
        bind("B", "trust-b");
        for (int i = 0; i < 3; i++) {
            store = new HubStore(activity, CODEC);
            assertEquals(2, store.bindings().size());
            store.selectBinding("A");
            assertEquals("trust-a", store.invitation());
            assertEquals("pin-a", store.get("cert-A-tablet", ""));
            store.selectBinding("B");
            assertEquals("trust-b", store.invitation());
        }
    }

    @Test public void refreshingInactiveTrustPreservesItsPinsNotTheOtherComputers() throws Exception {
        bind("A", "trust-a");
        store.put("cert-A-remote", "pin-a");
        bind("B", "trust-b");
        store.put("cert-B-remote", "pin-b");
        bind("A", "trust-a");
        assertEquals("pin-a", store.get("cert-A-remote", ""));
        assertEquals("", store.get("cert-B-remote", ""));
        store.selectBinding("B");
        assertEquals("pin-b", store.get("cert-B-remote", ""));
    }

    @Test public void replacingOneTrustClearsOnlyItsOwnPins() throws Exception {
        bind("A", "trust-a");
        store.put("cert-A-remote", "pin-a");
        bind("B", "trust-b");
        store.put("cert-B-remote", "pin-b");
        assertNotNull(store.replacementName("A", "replacement"));
        assertNull(store.replacementName("C", "new-trust"));
        assertNull(store.replacementName("B", "trust-b"));
        bind("A", "replacement");
        assertEquals("", store.get("cert-A-remote", ""));
        store.selectBinding("B");
        assertEquals("trust-b", store.invitation());
        assertEquals("pin-b", store.get("cert-B-remote", ""));
    }

    @Test public void removingCurrentKeepsOtherBindingAndGlobalIdentity() throws Exception {
        bind("A", "trust-a");
        String client = store.clientId(), file = store.fileKey();
        store.saveTransport(new HubTransports.Settings("lan", "", ""));
        bind("B", "trust-b");
        store.clearBinding();
        assertEquals(1, store.bindings().size());
        assertEquals("A", store.get("deviceId", ""));
        assertEquals("trust-a", store.invitation());
        assertEquals(client, store.clientId());
        assertEquals(file, store.fileKey());
        assertEquals("lan", store.transport().provider);
        store.clearBinding();
        assertFalse(store.bound());
        assertTrue(store.bindings().isEmpty());
    }

    @Test public void selectingUnknownOrCurrentBindingDoesNotWrite() throws Exception {
        bind("A", "trust-a");
        Map<String, ?> before = new HashMap<>(preferences.getAll());
        store.selectBinding("A");
        assertEquals(before, preferences.getAll());
        assertThrows(IllegalArgumentException.class, () -> store.selectBinding("missing"));
        assertEquals(before, preferences.getAll());
    }

    @Test public void corruptArchiveIsNotReplacedByANewBinding() throws Exception {
        bind("A", "trust-a");
        store.put("savedBindingsV1", "invalid-json");
        Map<String, ?> before = new HashMap<>(preferences.getAll());
        assertThrows(IllegalStateException.class, () -> bind("B", "trust-b"));
        assertEquals(before, preferences.getAll());
    }

    @Test public void archiveCannotOverrideGlobalIdentityOrSubstituteAnotherDevice() throws Exception {
        bind("A", "trust-a");
        for (JSONObject bad : new JSONObject[] {
                new JSONObject().put("deviceId", "B").put("invitation", "sealed:b").put("clientId", "other"),
                new JSONObject().put("deviceId", "C").put("invitation", "sealed:b")}) {
            store.put("savedBindingsV1", new JSONObject().put("B", bad).toString());
            Map<String, ?> before = new HashMap<>(preferences.getAll());
            assertThrows(IllegalStateException.class, () -> store.selectBinding("B"));
            assertEquals(before, preferences.getAll());
        }
    }

    @Test public void cancellationAndEncryptionFailurePreserveAllBindings() throws Exception {
        bind("A", "trust-a");
        bind("B", "trust-b");
        Map<String, ?> before = new HashMap<>(preferences.getAll());
        assertThrows(java.util.concurrent.CancellationException.class, () -> store.acceptBinding(
                "trust-c", "192.168.9.22", new JSONObject().put("deviceId", "C"), () -> true));
        HubStore broken = new HubStore(activity, new HubStore.InvitationCodec() {
            public String seal(String value) throws Exception { throw new java.io.IOException("test failure"); }
            public String open(String value) { return value; }
        });
        assertThrows(java.io.IOException.class, () -> broken.acceptBinding(
                "trust-c", "192.168.9.22", new JSONObject().put("deviceId", "C")));
        assertEquals(before, preferences.getAll());
    }

    @Test public void oldFileClientCannotResumeAfterSwitchEvenWhenSwitchingBack() throws Exception {
        bind("A", "trust-a");
        HubFileClient old = new HubFileClient(activity);
        bind("B", "trust-b");
        assertThrows(java.util.concurrent.CancellationException.class, old::check);
        store.selectBinding("A");
        assertThrows(java.util.concurrent.CancellationException.class, old::check);
        assertEquals("trust-a", store.invitation());
    }

    @Test public void unfinishedCleanupBlocksEveryBindingMutationWithoutDiscardingTheLease() throws Exception {
        bind("A", "trust-a");
        bind("B", "trust-b");
        SharedPreferences cleanup = activity.getSharedPreferences("streamhub-session-cleanup", Context.MODE_PRIVATE);
        cleanup.edit().putString("pendingRemoteEnd", "pending-test-record").commit();
        Map<String, ?> before = new HashMap<>(preferences.getAll());
        assertTrue(HubSessionLease.bindingChangeBlocked(activity));
        assertThrows(IllegalStateException.class, () -> store.selectBinding("A"));
        assertThrows(IllegalStateException.class, store::clearBinding);
        assertThrows(IllegalStateException.class, () -> bind("C", "trust-c"));
        assertEquals(before, preferences.getAll());
        assertEquals("pending-test-record", cleanup.getString("pendingRemoteEnd", ""));
        cleanup.edit().clear().commit();
        assertFalse(HubSessionLease.bindingChangeBlocked(activity));
        store.selectBinding("A");
        assertEquals("trust-a", store.invitation());
    }

    @Test public void archiveRejectsWrongFieldTypesBeforeChangingTheActiveComputer() throws Exception {
        bind("A", "trust-a");
        for (JSONObject bad : new JSONObject[] {
                new JSONObject().put("deviceId", "B").put("invitation", 123),
                new JSONObject().put("deviceId", "B").put("invitation", "sealed:b").put("hosts", 123),
                new JSONObject().put("deviceId", "B").put("invitation", "sealed:b").put("seen-host", "123")}) {
            store.put("savedBindingsV1", new JSONObject().put("B", bad).toString());
            Map<String, ?> before = new HashMap<>(preferences.getAll());
            assertThrows(IllegalStateException.class, () -> store.selectBinding("B"));
            assertEquals(before, preferences.getAll());
        }
    }

    @Test public void oldReceiverRequestCannotBeUsedAfterSwitchingComputers() throws Exception {
        bind("A", "trust-a");
        String revision = store.get("bindingRevision", "");
        JSONObject request = new JSONObject().put("id", "request-a").put("state", "waiting");
        java.lang.reflect.Field current = HubReceiverService.class.getDeclaredField("currentRequest");
        java.lang.reflect.Field owner = HubReceiverService.class.getDeclaredField("requestBindingRevision");
        current.setAccessible(true);
        owner.setAccessible(true);
        try {
            current.set(null, request);
            owner.set(null, revision);
            assertSame(request, HubReceiverService.current(activity));
            bind("B", "trust-b");
            assertNull(HubReceiverService.current(activity));
            store.selectBinding("A");
            assertNull(HubReceiverService.current(activity));
        } finally {
            current.set(null, null);
            owner.set(null, "");
        }
    }
}
