package com.limelight.streamhub;

import android.app.Activity;
import android.app.AlertDialog;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.TextView;
import com.limelight.R;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;
import static org.robolectric.Shadows.shadowOf;
import java.util.ArrayList;
import java.util.List;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=28, manifest=Config.NONE, application=android.app.Application.class)
public class HubControlsTest {
    @Test public void temporaryViewportShrinkDoesNotForgetPreferredAnchorPosition() {
        Activity activity=Robolectric.buildActivity(Activity.class).setup().get();
        activity.getSharedPreferences("streamhub_controls",0).edit().putFloat("toolbar_x",1100).putFloat("toolbar_y",900).commit();
        FrameLayout root=new FrameLayout(activity){
            @Override public void getWindowVisibleDisplayFrame(android.graphics.Rect out){out.set(0,0,getWidth(),getHeight());}
        };
        RtInputToolbar toolbar=new RtInputToolbar(activity,root,new RtInputToolbar.Callbacks(){
            public void showKeyboard(){} public void showFullKeyboard(){} public void sendText(String value){} public void sendKeys(short[] keys){}
        });
        View entry=icon(root,"展开电脑控制：输入、快捷键和画面设置");
        for(int[] size:new int[][]{{1600,1400},{800,500},{1600,1400}}){
            root.measure(View.MeasureSpec.makeMeasureSpec(size[0],View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(size[1],View.MeasureSpec.EXACTLY));
            root.layout(0,0,size[0],size[1]);toolbar.refreshLayout();
            FrameLayout.LayoutParams lp=(FrameLayout.LayoutParams)entry.getLayoutParams();
            assertTrue(lp.leftMargin>=0 && lp.topMargin>=0);
            assertTrue(lp.leftMargin+lp.width<=size[0] && lp.topMargin+lp.height<=size[1]);
            if(size[0]==1600){assertEquals(1100,lp.leftMargin);assertEquals(900,lp.topMargin);}
        }
        toolbar.dispose();activity.finish();
    }
    private static class Fixture implements RtInputToolbar.Callbacks {
        final Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        final FrameLayout root = new FrameLayout(activity);
        final RtInputToolbar toolbar;
        int disconnects, stats;
        Fixture() {
            activity.setContentView(root);
            toolbar = new RtInputToolbar(activity, root, this);
            root.measure(View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(1400, View.MeasureSpec.EXACTLY));
            root.layout(0, 0, 900, 1400);
            toolbar.show();
        }
        public void showKeyboard() { }
        public void showFullKeyboard() { }
        public void sendText(String value) { }
        public void sendKeys(short[] keys) { }
        public void disconnect() { disconnects++; }
        public void toggleStats() { stats++; }
    }
    private List<Button> buttons(View root) {
        List<Button> result = new ArrayList<>();
        if (root instanceof Button) result.add((Button) root);
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i=0; i<group.getChildCount(); i++) result.addAll(buttons(group.getChildAt(i)));
        }
        return result;
    }
    private Button button(View root, String label) {
        return buttons(root).stream().filter(view -> label.contentEquals(view.getText())).findFirst().orElseThrow(AssertionError::new);
    }
    private View icon(View root, String label) {
        ArrayList<View> matches = new ArrayList<>();
        root.findViewsWithText(matches, label, View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION);
        assertEquals(label, 1, matches.size());
        assertTrue(matches.get(0) instanceof android.widget.ImageButton);
        assertEquals(label, matches.get(0).getContentDescription());
        return matches.get(0);
    }
    @Test public void eachOperationHasOneEntryWithoutLegacyMenu() {
        Fixture f = new Fixture();
        assertTrue(icon(f.root, "断开当前电脑连接并返回设备页").isShown());
        assertEquals(1, buttons(f.root).stream().filter(v -> v.getText().toString().contains("性能信息")).count());
        assertEquals(1, buttons(f.root).stream().filter(v -> v.getText().toString().contains("更多模式")).count());
        assertFalse(buttons(f.root).stream().anyMatch(v -> v.getText().toString().matches("会话|设置|打开更多设置|安全与输入权限|高级菜单|终止会话")));
        assertEquals(1, buttons(f.root).stream().filter(v -> "诊断".contentEquals(v.getText())).count());
        button(f.root, "协同与画面").performClick();
        button(f.root, "诊断").performClick();
        assertTrue(button(f.root, "‹ 返回").isShown());
        f.toolbar.dispose();
    }
    @Test public void statsToggleHasOneSynchronizedState() {
        Fixture f = new Fixture();
        button(f.root, "显示性能信息").performClick();
        assertEquals(1, f.stats);
        f.toolbar.setStatsVisible(true);
        assertTrue(button(f.root, "隐藏性能信息").isSelected());
        f.toolbar.setStatsVisible(false);
        assertFalse(button(f.root, "显示性能信息").isSelected());
        f.toolbar.dispose();
    }
    @Test public void disconnectCanCancelAndConfirmsExactlyOnce() {
        Fixture f = new Fixture();
        f.activity.getIntent().putExtra(RtStreamSession.EXTRA_MODE, RtStreamSession.REMOTE);
        ArrayList<View> matches = new ArrayList<>();
        f.root.findViewsWithText(matches, "断开当前电脑连接并返回设备页", View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION);
        assertEquals(1, matches.size());
        View exit = matches.get(0);
        exit.performClick();
        AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
        assertNotNull(dialog);
        assertEquals("断开远程连接？", shadowOf(dialog).getTitle());
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick();
        shadowOf(android.os.Looper.getMainLooper()).idle();
        assertEquals(0, f.disconnects);
        exit.performClick();
        ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick();
        shadowOf(android.os.Looper.getMainLooper()).idle();
        assertEquals(1, f.disconnects);
        f.toolbar.dispose();
    }
    @Test public void tabletDisconnectNamesWirelessDisplay() {
        Fixture f = new Fixture();
        f.activity.getIntent().putExtra(RtStreamSession.EXTRA_MODE, RtStreamSession.TABLET);
        icon(f.root, "断开当前电脑连接并返回设备页").performClick();
        AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
        assertEquals("断开无线副屏？", shadowOf(dialog).getTitle());
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick();
        shadowOf(android.os.Looper.getMainLooper()).idle();
        assertEquals(0, f.disconnects);
        f.toolbar.dispose();
    }
    @Test public void controlsOpenFirstAndKeyboardStaysVisibleAcrossTabs() {
        Fixture f=new Fixture();
        assertTrue(button(f.root,"屏幕触控").isShown());
        assertFalse(button(f.root,"切换窗口 · Alt+Tab").isShown());
        for(String tab:new String[]{"操控","协同与画面","快捷"}) {
            button(f.root,tab).performClick();
            assertEquals("快捷".equals(tab), button(f.root,"切换窗口 · Alt+Tab").isShown());
            assertTrue(button(f.root,"键盘").isShown());
            assertEquals("操控".equals(tab), button(f.root, "发送剪贴板").isShown());
            assertEquals("操控".equals(tab), button(f.root, "获取剪贴板").isShown());
        }
        f.toolbar.dispose();
    }
    @Test public void backClosesPanelBeforeEndingSession() {
        Fixture f = new Fixture();
        android.provider.Settings.Global.putFloat(f.activity.getContentResolver(),
                android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 0f);
        button(f.root, "协同与画面").performClick();
        button(f.root, "诊断").performClick();
        assertTrue(f.toolbar.collapseOrConsumeBack());
        assertTrue(button(f.root, "快捷").isShown());
        assertTrue(f.toolbar.collapseOrConsumeBack());
        assertFalse(f.toolbar.collapseOrConsumeBack());
        assertEquals(0, f.disconnects);
        f.toolbar.dispose();
    }
    @Test public void secondaryDialogUsesDarkThemeAndReadableText() {
        Fixture f = new Fixture();
        AlertDialog dialog = HubStreamUi.dialog(f.activity).setTitle("断开远程连接？").setMessage("设置说明")
                .setPositiveButton("知道了", null).setNegativeButton("取消", null).show();
        shadowOf(android.os.Looper.getMainLooper()).idle();
        assertTrue(dialog.getWindow().getDecorView().getBackground() instanceof HubGlass);
        TextView message = dialog.findViewById(android.R.id.message);
        assertEquals("设置说明", message.getText().toString());
        assertTrue(androidx.core.graphics.ColorUtils.calculateContrast(
                message.getCurrentTextColor(), HubStreamUi.SURFACE) >= 4.5);
        assertReadableDialogButton(dialog, AlertDialog.BUTTON_POSITIVE);
        assertReadableDialogButton(dialog, AlertDialog.BUTTON_NEGATIVE);
        dialog.dismiss();
        AlertDialog created = HubStreamUi.dialog(f.activity).setTitle("触控模式")
                .setNeutralButton("关闭", null).create();
        created.show();
        assertReadableDialogButton(created, AlertDialog.BUTTON_NEUTRAL);
        created.dismiss(); f.toolbar.dispose();
    }
    @Test public void deviceAndFilePagesKeepReadableDarkPalette() {
        int[][] pairs = {
                {HubStreamUi.TEXT, HubStreamUi.SURFACE}, {HubStreamUi.MUTED, HubStreamUi.SURFACE},
                {HubStreamUi.ACCENT, androidx.core.graphics.ColorUtils.compositeColors(HubStreamUi.CARD, HubStreamUi.SURFACE)},
                {android.graphics.Color.WHITE, HubStreamUi.PRIMARY},
                {HubStreamUi.WARNING, HubStreamUi.SURFACE}, {HubStreamUi.DANGER, HubStreamUi.SURFACE},
                {HubStreamUi.SUCCESS, HubStreamUi.SURFACE}
        };
        for (int[] pair : pairs) assertTrue("Dark page text must meet 4.5:1 contrast",
                androidx.core.graphics.ColorUtils.calculateContrast(pair[0], pair[1]) >= 4.5);
    }
    @Test public void manualThemeModeReachesPreferenceActivity() {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        try {
            HubTheme.setMode(activity, HubTheme.LIGHT);
            assertFalse(HubTheme.isDark(activity));
            assertEquals(R.style.HubSettingsThemeLight, HubTheme.settingsTheme(activity));
            HubTheme.setMode(activity, HubTheme.DARK);
            assertTrue(HubTheme.isDark(activity));
            assertEquals(R.style.HubSettingsThemeDark, HubTheme.settingsTheme(activity));
        } finally {
            HubTheme.setMode(activity, HubTheme.SYSTEM);
        }
    }
    private void assertReadableDialogButton(AlertDialog dialog, int which) {
        assertTrue("Secondary dialog action must remain readable on the dark surface",
                androidx.core.graphics.ColorUtils.calculateContrast(
                        dialog.getButton(which).getCurrentTextColor(), HubStreamUi.SURFACE) >= 4.5);
    }
    @Test public void redundantHeaderLabelsAreAbsent() {
        Fixture f = new Fixture();
        assertFalse(containsText(f.root, "电脑控制"));
        assertFalse(containsText(f.root, "已连接"));
        assertTrue(icon(f.root, "收起控制面板").isShown());
        f.toolbar.dispose();
    }
    private boolean containsText(View root, String text) {
        if (root instanceof TextView && text.contentEquals(((TextView)root).getText())) return true;
        if (root instanceof ViewGroup) {
            ViewGroup group=(ViewGroup)root;
            for (int i=0;i<group.getChildCount();i++) if(containsText(group.getChildAt(i),text)) return true;
        }
        return false;
    }
}
