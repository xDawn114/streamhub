package com.limelight.streamhub;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Rect;
import android.view.View;
import android.view.ViewGroup;
import android.widget.*;
import com.limelight.profiles.ProfilesManager;
import com.limelight.profiles.SettingsProfile;
import java.util.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowAlertDialog;
import static org.junit.Assert.*;

/** Native view trees and isolated preference files; no real host, VPN, or user files. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk=34,application=android.app.Application.class,qualifiers="w800dp-h1200dp-port-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class HubUiConsistencyTest {
    private Object field(Object target,String name) throws Exception {var f=target.getClass().getDeclaredField(name);f.setAccessible(true);return f.get(target);}
    private Object invoke(Object target,String method,Class<?>[] types,Object...args)throws Exception{var m=target.getClass().getDeclaredMethod(method,types);m.setAccessible(true);return m.invoke(target,args);}
    private void page(HubActivity activity,int value)throws Exception{invoke(activity,"showPage",new Class<?>[]{int.class},value);}
    private View root(android.app.Activity activity){return ((ViewGroup)activity.findViewById(android.R.id.content)).getChildAt(0);}
    private TextView text(View view,String label) {
        if(view.getVisibility()!=View.VISIBLE)return null;
        if(view instanceof TextView&&label.contentEquals(((TextView)view).getText()))return (TextView)view;
        if(view instanceof ViewGroup)for(int i=0;i<((ViewGroup)view).getChildCount();i++){TextView found=text(((ViewGroup)view).getChildAt(i),label);if(found!=null)return found;}
        return null;
    }
    private void layout(View root,int width,int height){for(int i=0;i<3;i++){root.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(height,View.MeasureSpec.EXACTLY));root.layout(0,0,width,height);}}
    private void snapshot(View root,String name)throws Exception{
        String path=System.getenv("STREAMHUB_RENDER_ROOT");if(path==null)return;
        java.io.File dir=new java.io.File(path);assertTrue(dir.isDirectory()||dir.mkdirs());
        var bitmap=android.graphics.Bitmap.createBitmap(root.getWidth(),root.getHeight(),android.graphics.Bitmap.Config.ARGB_8888);root.draw(new android.graphics.Canvas(bitmap));
        try(var out=new java.io.FileOutputStream(new java.io.File(dir,name))){assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,out));}finally{bitmap.recycle();}
    }
    @Test public void advancedSettingsStayInsideHubAndBackReturnsToSettings()throws Exception{
        for(int theme:new int[]{HubTheme.LIGHT,HubTheme.DARK}){
            HubTheme.setMode(RuntimeEnvironment.getApplication(),theme);
            try(var controller=Robolectric.buildActivity(HubActivity.class).create()){
                HubActivity activity=controller.get();page(activity,2);
                assertNull(text(root(activity),"兼容主机列表"));
                TextView entry=text(root(activity),"音视频与输入高级设置");assertNotNull(entry);
                ((View)entry.getParent().getParent()).performClick();
                assertEquals(5,field(activity,"currentPage"));assertNotNull(text(root(activity),"音视频与输入"));
                assertNull(org.robolectric.Shadows.shadowOf(activity).getNextStartedActivity());
                layout(root(activity),800,1200);snapshot(root(activity),"advanced-theme"+theme+".png");
                activity.onBackPressed();assertEquals(2,field(activity,"currentPage"));assertFalse(activity.isFinishing());
            }
        }
    }
    @Test public void disabledActionsRemainReadableInBothThemes(){
        Context context=RuntimeEnvironment.getApplication();
        for(int theme:new int[]{HubTheme.LIGHT,HubTheme.DARK}){
            HubTheme.setMode(context,theme);
            for(boolean primary:new boolean[]{true,false}){
                Button button=new Button(context);HubButtons.apply(button,primary);button.setEnabled(false);
                int background=((android.graphics.drawable.GradientDrawable)button.getBackground().getCurrent()).getColor().getDefaultColor();
                assertTrue(androidx.core.graphics.ColorUtils.calculateContrast(button.getCurrentTextColor(),background)>=3);
                assertEquals(1f,button.getAlpha(),0f);
            }
        }
    }
    @Test public void fileTabsKeepToolbarAndTabCoordinatesEvenWithLongStatus()throws Exception{
        for(int[] size:new int[][]{{360,720},{800,1200},{1280,800}}){
            RuntimeEnvironment.setQualifiers("w"+size[0]+"dp-h"+size[1]+"dp-"+(size[0]>size[1]?"land":"port")+"-mdpi");
            try(var controller=Robolectric.buildActivity(HubFilesActivity.class).setup()){
                HubFilesActivity activity=controller.get();View root=root(activity);layout(root,size[0],size[1]);
                View tab=(View)field(activity,"computerTab");Rect before=new Rect();tab.getGlobalVisibleRect(before);
                for(int count=0;count<2;count++){
                    ((TextView)field(activity,"state")).setText("请在电脑的设备权限中允许文件访问，并选择可浏览目录。");
                    ((View)field(activity,"tasksTab")).performClick();layout(root,size[0],size[1]);
                    Rect after=new Rect();assertTrue(tab.getGlobalVisibleRect(after));assertEquals(before,after);
                    assertEquals(View.VISIBLE,((View)field(activity,"sendButton")).getVisibility());assertFalse(((View)field(activity,"sendButton")).isEnabled());
                    ((View)field(activity,"computerTab")).performClick();layout(root,size[0],size[1]);tab.getGlobalVisibleRect(after);assertEquals(before,after);
                }
                snapshot(root,"files-fixed-"+size[0]+".png");
            }
        }
    }
    @Test public void shortCodeHintNeverBecomesInputAndHasNoLetterSpacing()throws Exception{
        try(var controller=Robolectric.buildActivity(HubActivity.class).create()){
            EditText code=(EditText)field(controller.get(),"bindingCodeInput");
            assertEquals("",code.getText().toString());assertEquals(0f,code.getLetterSpacing(),0f);assertFalse(code.getHint().toString().contains("012345"));
        }
    }
    @Test public void activeProfileEditsReachDecoderPreferencesAndRollbackOnFailure()throws Exception{
        Context context=RuntimeEnvironment.getApplication();ProfilesManager manager=ProfilesManager.getInstance();manager.load(context);
        SettingsProfile profile=new SettingsProfile(UUID.randomUUID(),"fixture",0,0,new LinkedHashMap<>(Map.of("list_fps","60")));
        manager.add(profile);manager.setActive(profile.getUuid());
        assertTrue(HubAdvancedPreferences.save(context,Map.of("list_fps","90","custom_refresh_rate","90","checkbox_absolute_mouse_mode",true)));
        assertEquals("90",HubAdvancedPreferences.active(context).getString("list_fps",""));
        assertTrue(HubAdvancedPreferences.active(context).getBoolean("checkbox_absolute_mouse_mode",false));
        java.io.File blocker=new java.io.File(context.getCacheDir(),"blocked-dir");try(var file=new java.io.FileOutputStream(blocker)){file.write(1);}
        Context failing=new android.content.ContextWrapper(context){@Override public java.io.File getFilesDir(){return blocker;}};
        assertFalse(HubAdvancedPreferences.save(failing,Map.of("list_fps","120")));
        assertEquals("90",HubAdvancedPreferences.active(context).getString("list_fps",""));
        manager.setActive(null);
    }
    @Test public void tabletDiagnosticsSeparateFirstRenderFromVisibleContent() {
        Context context = RuntimeEnvironment.getApplication();
        HubSessionDiagnostics.begin(context, "tablet", "lan");
        HubSessionDiagnostics.phase(context, "first-frame", 2199);
        String id = HubSessionDiagnostics.traceId(context);
        HubSessionDiagnostics.mediaEvent(context, id, "tablet-blank", 2205);
        HubSessionDiagnostics.mediaEvent(context, id, "tablet-content", 2581);
        String all = allText(HubStreamUi.diagnosticsView(context, null));
        assertTrue(all.contains("首帧渲染 2199 ms"));
        assertTrue(all.contains("副屏 · 局域网 / Wi-Fi · "));
        assertTrue(all.contains("副屏首次检出非黑画面"));
        assertTrue(all.contains("连接后 2581 ms"));
        assertEquals(1, all.split("2199 ms", -1).length - 1);
    }


    @Test public void networkChangeClearsHomeAndDiscardsLatePresence() throws Exception {
        new HubStore(RuntimeEnvironment.getApplication()).put("invitation", "test-only");
        try (var networks = org.mockito.Mockito.mockStatic(HubNetworkStamp.class);
             var labels = org.mockito.Mockito.mockStatic(HubAddressLabels.class);
             var probes = org.mockito.Mockito.mockConstruction(HubPresenceProbe.class);
             var controller = Robolectric.buildActivity(HubActivity.class).create()) {
            var activity = controller.get();
            var probe = probes.constructed().get(0);
            labels.when(() -> HubAddressLabels.actualRoute(org.mockito.Mockito.eq("100.64.0.1"),
                    org.mockito.Mockito.anyList(), org.mockito.Mockito.eq("tailscale"),
                    org.mockito.Mockito.eq(false), org.mockito.Mockito.anyList())).thenCallRealMethod();
            labels.when(() -> HubAddressLabels.describe(org.mockito.Mockito.eq("100.64.0.1"),
                    org.mockito.Mockito.anyList())).thenReturn("异地地址");
            var old = org.mockito.Mockito.mock(HubSessionCoordinator.class);
            var fresh = org.mockito.Mockito.mock(HubSessionCoordinator.class);
            org.mockito.Mockito.when(probe.create(activity)).thenReturn(old, fresh);
            org.mockito.Mockito.when(old.selectedHost()).thenReturn("192.0.2.1");
            org.mockito.Mockito.when(fresh.selectedHost()).thenReturn("100.64.0.1");
            var returns = new ArrayList<java.util.function.Consumer<org.json.JSONObject>>();
            org.mockito.Mockito.doAnswer(call -> {
                returns.add(call.getArgument(2));
                return null;
            }).when(probe).check(org.mockito.Mockito.any(), org.mockito.Mockito.any(), org.mockito.Mockito.any());
            org.robolectric.util.ReflectionHelpers.setField(activity, "foreground", true);
            var home = (TextView) field(activity, "deviceState");
            var details = (TextView) field(activity, "detailsState");
            networks.when(HubNetworkStamp::current).thenReturn("campus");
            invoke(activity, "refreshComputerPresence", new Class<?>[]{});
            assertEquals(1, returns.size());
            networks.when(HubNetworkStamp::current).thenReturn("hotspot");
            invoke(activity, "refreshComputerPresence", new Class<?>[]{});
            assertEquals("only one simultaneous request", 1, returns.size());
            returns.get(0).accept(new org.json.JSONObject());
            assertFalse("stale response restored online", (Boolean) field(activity, "computerOnline"));
            assertEquals("正在检查连接", home.getText().toString());
            assertEquals("正在检查连接", details.getText().toString());
            assertFalse(home.getText().toString().contains("局域网"));
            invoke(activity, "refreshComputerPresence", new Class<?>[]{});
            assertEquals("did not wait for old 12 s interval", 2, returns.size());
            returns.get(1).accept(new org.json.JSONObject());
            assertEquals("在线 · 异地地址", home.getText().toString());
            assertFalse(home.getText().toString().contains("100.64.0.1"));
            assertTrue(details.getText().toString().endsWith("100.64.0.1"));
            invoke(activity, "refreshComputerPresence", new Class<?>[]{});
            assertEquals("unchanged network is still throttled", 2, returns.size());
            networks.verify(HubNetworkStamp::current, org.mockito.Mockito.times(4));
        }
    }

    @Test public void expiredPresenceDoesNotLeaveOldAddressVisible() throws Exception {
        new HubStore(RuntimeEnvironment.getApplication()).put("invitation", "test-only");
        try (var networks = org.mockito.Mockito.mockStatic(HubNetworkStamp.class);
             var controller = Robolectric.buildActivity(HubActivity.class).create()) {
            var activity = controller.get();
            networks.when(HubNetworkStamp::current).thenReturn("same");
            org.robolectric.util.ReflectionHelpers.setField(activity, "presenceNetwork", "same");
            org.robolectric.util.ReflectionHelpers.setField(activity, "nextPresenceAt", Long.MAX_VALUE);
            org.robolectric.util.ReflectionHelpers.setField(activity, "presenceHost", "192.0.2.1");
            org.robolectric.util.ReflectionHelpers.setField(activity, "computerOnline", true);
            var channel = (TextView) field(activity, "deviceState");
            channel.setText("局域网/USB · 192.0.2.1");
            invoke(activity, "refreshComputerPresence", new Class<?>[]{});
            assertFalse(channel.getText().toString().contains("局域网/USB"));
            assertEquals("", field(activity, "presenceHost"));
            assertEquals("暂不可达", ((TextView) field(activity, "detailsState")).getText().toString());
        }
    }

    @Test public void changedNetworkDropsCachedAddressAndStartsOneCheck() throws Exception {
        new HubStore(RuntimeEnvironment.getApplication()).put("invitation", "test-only");
        try (var networks = org.mockito.Mockito.mockStatic(HubNetworkStamp.class);
             var probes = org.mockito.Mockito.mockConstruction(HubPresenceProbe.class);
             var controller = Robolectric.buildActivity(HubActivity.class).create()) {
            var activity = controller.get();
            networks.when(HubNetworkStamp::current).thenReturn("hotspot");
            org.robolectric.util.ReflectionHelpers.setField(activity, "presenceNetwork", "campus");
            org.robolectric.util.ReflectionHelpers.setField(activity, "nextPresenceAt", Long.MAX_VALUE);
            org.robolectric.util.ReflectionHelpers.setField(activity, "presenceValidUntil", Long.MAX_VALUE);
            org.robolectric.util.ReflectionHelpers.setField(activity, "presenceHost", "192.0.2.1");
            org.robolectric.util.ReflectionHelpers.setField(activity, "computerOnline", true);
            var channel = (TextView) field(activity, "deviceState");
            channel.setText("局域网/USB · 192.0.2.1");
            invoke(activity, "refreshComputerPresence", new Class<?>[]{});
            assertFalse(channel.getText().toString().contains("局域网/USB"));
            assertEquals("正在检查连接", ((TextView) field(activity, "deviceState")).getText().toString());
            assertEquals("正在检查连接", ((TextView) field(activity, "detailsState")).getText().toString());
            org.mockito.Mockito.verify(probes.constructed().get(0)).create(activity);
        }
    }

    @Test public void detailsAndHomeDistinguishAnActiveProbeFromAnUnreachableComputer() throws Exception {
        var store = new HubStore(RuntimeEnvironment.getApplication());
        store.put("invitation", "test-only");
        try (var controller = Robolectric.buildActivity(HubActivity.class).create()) {
            HubActivity activity = controller.get();
            TextView home = (TextView) field(activity, "deviceState");
            TextView details = (TextView) field(activity, "detailsState");
            org.robolectric.util.ReflectionHelpers.setField(activity, "nextPresenceAt", Long.MAX_VALUE);
            for (boolean checking : new boolean[]{true, false}) {
                org.robolectric.util.ReflectionHelpers.setField(activity, "presenceChecking", checking);
                invoke(activity, "renderDeviceState", new Class<?>[]{});
                String expected = checking ? "正在检查连接" : "暂不可达";
                assertEquals(expected, home.getText().toString());
                assertEquals(expected, details.getText().toString());
            }
        }
    }

    @Test public void failedSessionOpensGuidanceFromHomeUntilNextAttempt() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        new HubStore(app).put("invitation", "test-only");
        HubSessionDiagnostics.begin(app, "tablet", "remote");
        HubSessionDiagnostics.phase(app, "failed-remote-display", 1830);
        try (var controller = Robolectric.buildActivity(HubActivity.class).create()) {
            HubActivity activity = controller.get();
            String home = allText(root(activity));
            assertTrue(home, home.contains("上次副屏未完成") && home.contains("配置副屏分辨率和方向"));
            assertTrue(home, home.contains("请检查电脑的虚拟显示驱动和副屏设置。"));
            TextView help = text(root(activity), "查看连接诊断 ›");
            assertNotNull(help);
            assertTrue(help.performClick());
            AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
            String detail = allText(dialog.getWindow().getDecorView());
            assertTrue(detail, detail.contains("异地网络 · 配置副屏分辨率和方向"));
            assertTrue(detail.contains("请检查电脑的虚拟显示驱动和副屏设置。"));
            assertFalse(detail.contains("暂无阶段记录"));
            assertEquals("检查连接", dialog.getButton(AlertDialog.BUTTON_NEUTRAL).getText().toString());
            dialog.dismiss();
            HubSessionDiagnostics.begin(activity, "remote", "lan");
            invoke(activity, "refreshDiagnosticsCard", new Class<?>[]{});
            assertNull(text(root(activity), "查看连接诊断 ›"));
            assertEquals(View.GONE, ((View)field(activity,"lastConnectionHint")).getVisibility());
        }
    }

    @Test public void firstFrameAndInterruptedStreamAreDistinctOnHomeAndInDetails() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        new HubStore(app).put("invitation", "test-only");
        HubSessionDiagnostics.begin(app, "remote", "remote");
        HubSessionDiagnostics.phase(app, "first-frame", 2778);
        try (var controller = Robolectric.buildActivity(HubActivity.class).create()) {
            HubActivity activity = controller.get();
            var summary = (TextView) field(activity, "lastConnectionSummary");
            assertEquals(View.GONE, summary.getVisibility());
            String details = allText(HubStreamUi.diagnosticsView(app, null));
            assertTrue(details, details.contains("异地网络") && details.contains("首帧渲染 2778 ms"));
            assertNull(text(root(activity), "查看连接诊断 ›"));
            assertTrue(HubSessionDiagnostics.terminated(app, HubSessionDiagnostics.traceId(app), -1, 3000, 200, 0));
            invoke(activity, "refreshDiagnosticsCard", new Class<?>[]{});
            assertTrue(summary.getText().toString().contains("上次远程桌面中断"));
            assertFalse(summary.getText().toString().contains("首帧"));
            String hint = ((TextView) field(activity, "lastConnectionHint")).getText().toString();
            assertTrue(hint.contains("串流中断"));
            assertTrue(allText(HubStreamUi.diagnosticsView(app, null)).contains(hint));
            assertNotNull(text(root(activity), "查看连接诊断 ›"));
            layout(root(activity), 800, 1200);
            snapshot(root(activity), "home-interrupted.png");
            invoke(activity, "setBusy", new Class<?>[]{boolean.class}, true);
            assertNull(text(root(activity), "查看连接诊断 ›"));
            invoke(activity, "setBusy", new Class<?>[]{boolean.class}, false);
            assertNotNull(text(root(activity), "查看连接诊断 ›"));
            new HubStore(app).put("sessionDiagnostics", "not-json");
            invoke(activity, "refreshDiagnosticsCard", new Class<?>[]{});
            assertEquals("", summary.getText().toString());
            assertNull(text(root(activity), "查看连接诊断 ›"));
        }
    }

    @Test public void latestValidFailureWinsEvenWithMissingFrameAndUnorderedKeys() throws Exception {
        for (boolean reverse : new boolean[]{false, true}) {
            var phases = new org.json.JSONObject().put("first-frame", -1)
                    .put("failed-usb-unknown", 800).put("failed-unknown-display", 900);
            String early = "failed-lan-probe", late = "failed-usb-usb-recheck";
            phases.put(reverse ? late : early, reverse ? 80 : 10);
            phases.put(reverse ? early : late, reverse ? 10 : 80);
            assertTrue(HubConnectionFeedback.failureHint(phases).contains("重新验证 USB"));
            phases.put(early, 80).put("first-frame", org.json.JSONObject.NULL);
            assertTrue(HubConnectionFeedback.failureHint(phases).contains("验证绑定"));
            phases.put("first-frame", 0);
            assertNull(HubConnectionFeedback.failureHint(phases));
        }
    }

    @Test public void interruptedLaunchUsesOnlyEvidenceFromItsOwnSession() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        HubSessionDiagnostics.begin(app, "tablet", "remote");
        String trace = HubSessionDiagnostics.traceId(app);
        assertTrue(HubSessionDiagnostics.mediaEvent(app, trace, "first-video-packet", 420));
        assertTrue(HubSessionDiagnostics.terminated(app, trace, -1, 1200, 120, 0));
        var record = new org.json.JSONObject(HubSessionDiagnostics.read(app));
        assertTrue(HubConnectionFeedback.sessionHint(record).contains("已收到视频"));
        record.getJSONObject("mediaEventsMs").put("decoder-config-failed", 600);
        assertTrue(HubConnectionFeedback.sessionHint(record).contains("解码器"));
        record.getJSONObject("termination").put("heartbeatFailures", 2);
        assertTrue(HubConnectionFeedback.sessionHint(record).contains("检查"));
        record.getJSONObject("termination").put("code", 0);
        assertNull(HubConnectionFeedback.sessionHint(record));
        record.getJSONObject("termination").put("code", -1);
        record.put("traceId", "another-session");
        assertNull(HubConnectionFeedback.sessionHint(record));
    }

    @Test public void diagnosticsUseLocalStagesAndNeverRenderUnknownFailureKeys() {
        Context app = RuntimeEnvironment.getApplication();
        HubSessionDiagnostics.begin(app, "remote");
        HubSessionDiagnostics.phase(app, "failed-secret-display", 10);
        HubSessionDiagnostics.phase(app, "failed-usb-secret-key", 20);
        String unknown = allText(HubStreamUi.diagnosticsView(app, null));
        assertFalse(unknown.contains("secret"));
        assertFalse(unknown.contains("虚拟显示驱动"));
        HubSessionDiagnostics.phase(app, "failed-usb-usb-recheck", 30);
        String failed = allText(HubStreamUi.diagnosticsView(app, null));
        assertTrue(failed, failed.contains("USB 网络 · 重新验证 USB"));
        assertFalse(failed.contains("secret"));
        HubSessionDiagnostics.phase(app, "first-frame", 70);
        String success = allText(HubStreamUi.diagnosticsView(app, null));
        assertTrue(success.contains("首帧渲染 70 ms"));
        assertFalse(success.contains("重新验证 USB"));
    }

    @Test public void diagnosticViewShowsFirstFrameOnceAndSingleSampleWithoutStatistics()throws Exception{
        Context context=RuntimeEnvironment.getApplication();
        HubSessionDiagnostics.begin(context,"remote","lan");
        HubSessionDiagnostics.phase(context,"first-frame",2012);
        HubSessionDiagnostics.hostStages(context,new org.json.JSONObject().put("serverinfo-200",900).put("engine",0));
        new HubStartupTrace(context, 0).performance(90,120,90,1,2,90,56,56.2f,7,4,0,100);
        var rows=HubSessionDiagnostics.performanceSummary(context).getJSONArray("rows");
        assertFalse(rows.toString().contains("中位数"));assertFalse(rows.toString().contains("均值"));assertFalse(rows.toString().contains("范围"));assertFalse(rows.toString().contains("mode "));
        View view=HubStreamUi.diagnosticsView(context,null);String all=allText(view);
        assertEquals(all,1,all.split("2012 ms",-1).length-1);
        assertTrue(all.contains("阶段记录不完整"));
        assertTrue(HubSessionDiagnostics.timeline(context).toString().contains("尚未归因的等待"));
        assertTrue(all.contains("检查时 900 ms"));assertFalse(all.contains("首帧总耗时"));assertNull(text(view,"0 ms"));
        assertTrue(new org.json.JSONObject(HubSessionDiagnostics.read(context)).getJSONArray("samples").getJSONObject(0).has("panelModeId"));
    }
    @Test public void switchTracksRemainVisibleAndThumbStaysInsideInBothThemesAndDirections() {
        Context context=RuntimeEnvironment.getApplication();
        context.getApplicationInfo().flags |= android.content.pm.ApplicationInfo.FLAG_SUPPORTS_RTL;
        for(int theme:new int[]{HubTheme.LIGHT,HubTheme.DARK})for(int direction:new int[]{View.LAYOUT_DIRECTION_LTR,View.LAYOUT_DIRECTION_RTL}) {
            HubTheme.setMode(context,theme);
            HubSwitch control=new HubSwitch(context);control.setLayoutDirection(direction);control.setPadding(8,8,8,8);
            control.setText("测试");int[] colors=new int[2];
            for(int selected=0;selected<2;selected++) {
                control.setChecked(selected==1);control.measure(View.MeasureSpec.makeMeasureSpec(160,1073741824),View.MeasureSpec.makeMeasureSpec(56,1073741824));control.layout(0,0,160,56);
                assertEquals(direction,control.getLayoutDirection());
                var bitmap=android.graphics.Bitmap.createBitmap(160,56,android.graphics.Bitmap.Config.ARGB_8888);
                bitmap.eraseColor(HubTheme.surface(context));control.draw(new android.graphics.Canvas(bitmap));
                int left=direction==View.LAYOUT_DIRECTION_LTR?100:8;
                int center=left+((selected==1)!=(direction==View.LAYOUT_DIRECTION_RTL)?38:14);
                assertEquals(android.graphics.Color.WHITE,bitmap.getPixel(center,28));
                assertEquals(android.graphics.Color.WHITE,bitmap.getPixel(center-8,28));
                assertEquals(android.graphics.Color.WHITE,bitmap.getPixel(center+8,28));
                colors[selected]=bitmap.getPixel(left+26,28);
                assertTrue("theme="+theme+", direction="+direction+", selected="+selected+", color="+Integer.toHexString(colors[selected])+", surface="+Integer.toHexString(HubTheme.surface(context)),androidx.core.graphics.ColorUtils.calculateContrast(colors[selected],HubTheme.surface(context))>=3);
                String renderRoot=System.getenv("STREAMHUB_RENDER_ROOT");
                if(renderRoot!=null)try(var out=new java.io.FileOutputStream(new java.io.File(renderRoot,"switch-"+theme+"-"+direction+"-"+selected+".png"))){bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,out);}catch(java.io.IOException error){throw new AssertionError(error);}
                bitmap.recycle();
                assertEquals("android.widget.Switch",control.getAccessibilityClassName());
            }
            assertNotEquals(colors[0],colors[1]);control.performClick();assertFalse(control.isChecked());
        }
    }
    private String allText(View view) {
        StringBuilder out=new StringBuilder();
        if(view instanceof TextView)out.append(((TextView)view).getText()).append('\n');
        if(view instanceof ViewGroup)for(int i=0;i<((ViewGroup)view).getChildCount();i++)out.append(allText(((ViewGroup)view).getChildAt(i)));
        return out.toString();
    }
}
