package com.limelight.streamhub;

import android.app.Activity;
import android.view.Display;
import androidx.preference.PreferenceManager;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowDisplayManager;
import org.robolectric.util.ReflectionHelpers;
import static org.junit.Assert.*;
import static org.robolectric.util.ReflectionHelpers.ClassParameter.from;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=28, application=android.app.Application.class)
public class HubQualityPresetTest {
    @Test public void foldableUsesTheActivePanelAndItsOwnRefreshRates() throws Exception {
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            int id = activity.getWindowManager().getDefaultDisplay().getMode().getModeId();
            Display.Mode cover = ReflectionHelpers.callConstructor(Display.Mode.class, from(int.class,id),
                    from(int.class,1080), from(int.class,2400), from(float.class,60f));
            Display.Mode inner = ReflectionHelpers.callConstructor(Display.Mode.class, from(int.class,id + 1),
                    from(int.class,2176), from(int.class,1812), from(float.class,120f));
            ShadowDisplayManager.setSupportedModes(Display.DEFAULT_DISPLAY,inner,cover);
            HubStore store = new HubStore(activity);
            store.put("deviceId", "display-test");
            store.put("invitation", "test-only");
            store.saveTabletSize("", "auto");
            for (String route : new String[]{"lan","remote"}) {
                JSONObject mode = HubDisplayCapabilities.describeTablet(activity, 90, route, 90);
                assertEquals(864, mode.getInt("width"));
                assertEquals(1920, mode.getInt("height"));
                assertEquals(60, mode.getInt("refreshRate"));
            }
        }
    }

    @Test public void firstTabletRequestFitsThePanelWithoutChangingRemoteOrNativeModes() throws Exception {
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            int id = activity.getWindowManager().getDefaultDisplay().getMode().getModeId();
            PreferenceManager.getDefaultSharedPreferences(activity).edit().putString("list_fps", "90").commit();
            HubStore store = new HubStore(activity);
            store.put("deviceId", "display-test");
            store.put("invitation", "test-only");
            for (int[] size : new int[][]{{3048,2032,1920,1280}, {3096,2064,1920,1280},
                    {2560,1600,1920,1200}, {2732,2048,1920,1440}, {1080,2400,1920,864},
                    {1080,2340,1920,886}, {1920,1080,1920,1080}, {1280,800,1280,800}}) {
                Display.Mode panel = ReflectionHelpers.callConstructor(Display.Mode.class, from(int.class, id),
                        from(int.class, size[0]), from(int.class, size[1]), from(float.class, 120f));
                ShadowDisplayManager.setSupportedModes(Display.DEFAULT_DISPLAY, panel);
                for (int angle : new int[]{0,90,180,270}) {
                    boolean portrait = angle == 90 || angle == 270;
                    JSONObject request = HubDisplayCapabilities.describeTablet(activity, angle, "usb");
                    assertEquals(portrait ? size[3] : size[2], request.getInt("width"));
                    assertEquals(portrait ? size[2] : size[3], request.getInt("height"));
                    assertEquals(60, request.getInt("refreshRate"));
                }
            }
            store.put("tabletWirelessFps", "90");
            for (String route : new String[]{"lan", "remote"})
                assertEquals(60, HubDisplayCapabilities.describeTablet(activity, 0, route).getInt("refreshRate"));
            store.saveTabletSize("", "2400x1600");
            assertEquals(90, HubDisplayCapabilities.describeTablet(activity, 0, "usb").getInt("refreshRate"));
            assertEquals(90, HubDisplayCapabilities.describeTablet(activity, 0, "lan").getInt("refreshRate"));
            assertEquals(90, HubDisplayCapabilities.describeTablet(activity, 0, "remote").getInt("refreshRate"));
            assertEquals(60, HubDisplayCapabilities.describeTablet(activity, 0, "auto").getInt("refreshRate"));
            assertEquals(60, HubDisplayCapabilities.describe(activity, 0, "lan").getInt("refreshRate"));
            PreferenceManager.getDefaultSharedPreferences(activity).edit().putString("list_fps", "30").commit();
            assertEquals(90, HubDisplayCapabilities.describeTablet(activity, 90, "remote").getInt("refreshRate"));
            assertEquals(30, HubDisplayCapabilities.describe(activity, 0, "usb").getInt("refreshRate"));
            JSONObject rotated = HubDisplayCapabilities.describeTablet(activity, 90, "usb");
            assertEquals(1600, rotated.getInt("width"));
            assertEquals(2400, rotated.getInt("height"));
            assertEquals(30, rotated.getInt("refreshRate"));
            assertEquals(1280, HubDisplayCapabilities.describeNative(activity, 0).getInt("width"));
            assertEquals(1280, HubDisplayCapabilities.describe(activity, 0, "usb").getInt("width"));
            store.saveTabletSize("", "9999x9999");
            assertEquals(1280, HubDisplayCapabilities.describeTablet(activity, 0, "lan").getInt("width"));
            ShadowDisplayManager.setSupportedModes(Display.DEFAULT_DISPLAY,
                    ReflectionHelpers.callConstructor(Display.Mode.class, from(int.class, id),
                            from(int.class, 2560), from(int.class, 1600), from(float.class, 60f)));
            assertEquals(60, HubDisplayCapabilities.describeTablet(activity, 0, "remote").getInt("refreshRate"));
        }
    }

    @Test public void wirelessTabletPresetsScaleTheNativePanelInAllOrientations() throws Exception {
        try (org.robolectric.android.controller.ActivityController<Activity> controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            int modeId = activity.getWindowManager().getDefaultDisplay().getMode().getModeId();
            Display.Mode panel = ReflectionHelpers.callConstructor(Display.Mode.class, from(int.class, modeId),
                    from(int.class, 3096), from(int.class, 2064), from(float.class, 120f));
            ShadowDisplayManager.setSupportedModes(Display.DEFAULT_DISPLAY, panel);
            PreferenceManager.getDefaultSharedPreferences(activity).edit().putString("list_fps", "90").commit();
            HubStore store = new HubStore(activity);
            for (int angle : new int[]{0, 90, 180, 270}) {
                checkPreset(activity, store, angle, "smooth", 1280, 852, 30);
                checkPreset(activity, store, angle, "balanced", 1920, 1280, 60);
                checkPreset(activity, store, angle, "quality", 2560, 1706, 60);
                checkPreset(activity, store, angle, "advanced", 3096, 2064, 60);
            }
        }
    }

    private static void checkPreset(Activity activity, HubStore store, int angle, String preset,
                                    int width, int height, int hz) throws Exception {
        store.put("qualityPreset", preset);
        boolean portrait = angle == 90 || angle == 270;
        for (String route : new String[]{"lan", "remote"}) {
            JSONObject request = HubDisplayCapabilities.describe(activity, angle, route);
            assertEquals(preset, portrait ? height : width, request.getInt("width"));
            assertEquals(preset, portrait ? width : height, request.getInt("height"));
            assertEquals(preset, hz, request.getInt("refreshRate"));
        }
    }

    @Test public void presetParticipatesInHostPreparationAndClosingQualityKeepsStreamActivity() throws Exception {
        try (org.robolectric.android.controller.ActivityController<Activity> controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            PreferenceManager.getDefaultSharedPreferences(activity).edit().putString("list_fps", "90").commit();
            new HubStore(activity).put("qualityPreset", "smooth");
            JSONObject request = HubDisplayCapabilities.describe(activity, 90, "usb");
            assertEquals(30, request.getInt("refreshRate"));
            assertTrue(Math.max(request.getInt("width"), request.getInt("height")) <= 1280);
            assertEquals(0, request.getInt("width") % 2); assertEquals(0, request.getInt("height") % 2);
            HubQualitySettings.show(activity, true, null);
            android.app.AlertDialog dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
            dialog.getListView().performItemClick(null, 1, 1);
            assertEquals("balanced", new HubStore(activity).get("qualityPreset", ""));
            assertFalse(activity.isFinishing());
            assertNull(org.robolectric.Shadows.shadowOf(activity).getNextStartedActivity());
            new HubStore(activity).put("qualityPreset", "advanced");
            PreferenceManager.getDefaultSharedPreferences(activity).edit().putString("list_fps", "30").commit();
            assertEquals(30, HubDisplayCapabilities.describe(activity, 90, "usb").getInt("refreshRate"));
        }
    }
}
