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
