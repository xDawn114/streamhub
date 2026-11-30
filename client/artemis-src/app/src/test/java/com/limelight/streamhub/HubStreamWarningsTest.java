package com.limelight.streamhub;

import android.app.Application;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=28,manifest=Config.NONE,application=Application.class)
public class HubStreamWarningsTest {
    @Test public void bannerExpiresWithoutResettingAndDismissalPreservesIndicator(){
        Application app=RuntimeEnvironment.getApplication();
        app.getSharedPreferences("streamhub_controls",0).edit().putBoolean("warning_network",true).putBoolean("warning_load",true).commit();
        HubStreamWarnings warnings=new HubStreamWarnings(app);int mask=warnings.activeMask(false,true);
        assertEquals(2,mask);assertTrue(warnings.bannerVisible(mask,100));assertTrue(warnings.bannerVisible(mask,6099));
        assertFalse(warnings.bannerVisible(mask,6100));assertFalse(warnings.bannerVisible(mask,9000));
        assertTrue(warnings.bannerVisible(3,9100));warnings.dismissForSession();
        assertFalse(warnings.bannerVisible(3,9200));assertEquals(3,warnings.activeMask(true,true));
        assertTrue(new HubStreamWarnings(app).bannerVisible(3,9300));
    }
    @Test public void sessionMuteSurvivesReopeningUntilExplicitlyRestored() {
        android.app.Activity activity=org.robolectric.Robolectric.buildActivity(android.app.Activity.class).setup().get();
        activity.getSharedPreferences("streamhub_controls",0).edit().putBoolean("warning_network",true).putBoolean("warning_load",true).commit();
        HubStreamWarnings warnings=new HubStreamWarnings(activity);int[] changes={0};
        sessionMute(warnings.inline(activity, () -> changes[0]++)).performClick();
        assertFalse(warnings.visible(true,true));
        HubSwitch reopened = sessionMute(warnings.inline(activity, () -> changes[0]++));
        assertTrue(reopened.isChecked());
        assertFalse(warnings.visible(true,true));assertEquals(1,changes[0]);
        assertTrue(new HubStreamWarnings(activity).visible(true,true));
        reopened.performClick();
        assertTrue(warnings.visible(true,true));assertEquals(2,changes[0]);activity.finish();
    }
    private static HubSwitch sessionMute(android.view.View view) {
        android.view.ViewGroup group = (android.view.ViewGroup) view;
        for (int index = 0; index < group.getChildCount(); index++) {
            HubSwitch toggle = (HubSwitch) group.getChildAt(index);
            if ("本次不再提示".contentEquals(toggle.getText())) return toggle;
        }
        throw new AssertionError("Session mute should be an inline switch");
    }
    @Test public void mutingNetworkDoesNotHideSimultaneousDecoderAdvisory() {
        Application app=RuntimeEnvironment.getApplication();
        app.getSharedPreferences("streamhub_controls",0).edit().putBoolean("warning_network",false).putBoolean("warning_load",true).commit();
        HubStreamWarnings warnings=new HubStreamWarnings(app);
        assertFalse(warnings.networkVisible(true));assertTrue(warnings.loadVisible(true));assertTrue(warnings.visible(true,true));
        app.getSharedPreferences("streamhub_controls",0).edit().putBoolean("warning_load",false).commit();
        assertFalse(new HubStreamWarnings(app).visible(true,true));
    }
}
