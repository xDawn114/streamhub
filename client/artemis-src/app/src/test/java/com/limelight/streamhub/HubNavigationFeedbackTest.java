package com.limelight.streamhub;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Looper;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageButton;
import android.widget.ScrollView;
import android.widget.TextView;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowAlertDialog;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

/** Create-only activities: no network, installed state or native VPN is started. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk=34, application=android.app.Application.class, qualifiers="w800dp-h1200dp-port-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class HubNavigationFeedbackTest {
    @Before public void reset() {
        Context context = RuntimeEnvironment.getApplication();
        context.getSharedPreferences("streamhub-device", Context.MODE_PRIVATE).edit().clear().commit();
        HubTheme.setMode(context, HubTheme.LIGHT);
    }
    private Object invoke(HubActivity activity, String name, Class<?>[] types, Object... args) throws Exception {
        java.lang.reflect.Method method = HubActivity.class.getDeclaredMethod(name, types); method.setAccessible(true);
        return method.invoke(activity, args);
    }
    private void page(HubActivity activity, int page) throws Exception { invoke(activity, "showPage", new Class<?>[]{int.class}, page); }
    private int page(HubActivity activity) throws Exception {
        java.lang.reflect.Field field = HubActivity.class.getDeclaredField("currentPage"); field.setAccessible(true); return field.getInt(activity);
    }
    private View root(HubActivity activity) { return ((ViewGroup)activity.findViewById(android.R.id.content)).getChildAt(0); }
    private TextView text(View root, String value) {
        if (root.getVisibility() != View.VISIBLE) return null;
        if (root instanceof TextView && value.contentEquals(((TextView)root).getText())) return (TextView)root;
        if (root instanceof ViewGroup) for (int i=0; i<((ViewGroup)root).getChildCount(); i++) {
            TextView found = text(((ViewGroup)root).getChildAt(i), value); if (found != null) return found;
        }
        return null;
    }
    private ImageButton back(View root) {
        if (root.getVisibility() != View.VISIBLE) return null;
        if (root instanceof ImageButton && root.getContentDescription() != null && root.getContentDescription().toString().startsWith("返回")) return (ImageButton)root;
        if (root instanceof ViewGroup) for (int i=0; i<((ViewGroup)root).getChildCount(); i++) {
            ImageButton found = back(((ViewGroup)root).getChildAt(i)); if (found != null) return found;
        }
        return null;
    }
    private void snapshot(View view, String name, int width, int height) throws Exception {
        String path = System.getenv("STREAMHUB_RENDER_ROOT"); if (path == null || path.isEmpty()) return;
        for (int i=0; i<3; i++) {
            view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
            view.layout(0, 0, width, height);
        }
        android.graphics.Bitmap bitmap = android.graphics.Bitmap.createBitmap(width, height, android.graphics.Bitmap.Config.ARGB_8888);
        view.draw(new android.graphics.Canvas(bitmap));
        java.io.File directory = new java.io.File(path); assertTrue(directory.isDirectory() || directory.mkdirs());
        try (var output = new java.io.FileOutputStream(new java.io.File(directory, name))) { assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, output)); }
        finally { bitmap.recycle(); }
    }
    @Test public void systemBackAndHeaderReturnToDevicesWithoutFinishingApp() throws Exception {
        try (var controller = Robolectric.buildActivity(HubActivity.class).create()) {
            HubActivity activity = controller.get(); page(activity, 1);
            assertNotNull(text(root(activity), "添加电脑")); assertNull(text(root(activity), "账号与连接"));
            assertNull(text(root(activity), "电脑 IPv4")); assertNotNull(text(root(activity), "6 位短码"));
            assertNotNull(text(root(activity), "查找附近电脑"));
            snapshot(root(activity), "tablet-add-computer.png", 800, 1200);
            activity.onBackPressed(); assertEquals(0, page(activity)); assertFalse(activity.isFinishing());
            page(activity, 1); ImageButton target = back(root(activity)); assertNotNull(target);
            assertTrue(target.getLayoutParams().width >= 48 && target.getLayoutParams().height >= 48);
            target.performClick(); assertEquals(0, page(activity)); assertFalse(activity.isFinishing());
        }
    }
    @Test public void nearbyOnlyFillsTheShortCodeFormAndStopsWhenDismissed() throws Exception {
        try (var discovery = org.mockito.Mockito.mockConstruction(HubLanDiscovery.class);
             var controller = Robolectric.buildActivity(HubActivity.class).create()) {
            HubActivity activity = controller.get();
            text(root(activity), "添加电脑").performClick();
            assertEquals(1, page(activity));
            text(root(activity), "核对校验码").performClick();
            shadowOf(Looper.getMainLooper()).idle();
            assertNotNull(text(root(activity), "请先点「查找附近电脑」，选择要绑定的电脑。"));
            text(root(activity), "查找附近电脑").performClick();
            HubLanDiscovery search = discovery.constructed().get(0);
            var listener = org.mockito.ArgumentCaptor.forClass(HubLanDiscovery.Listener.class);
            org.mockito.Mockito.verify(search).start(listener.capture());
            var device = new HubLanDiscovery.Device("service", "fixture", "书房电脑", "192.168.1.20", "");
            listener.getValue().update(java.util.Collections.singletonList(device), "");
            AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
            text(dialog.getWindow().getDecorView(), "书房电脑\n192.168.1.20").performClick();
            shadowOf(Looper.getMainLooper()).idle();
            org.mockito.Mockito.verify(search).stop();
            assertFalse(dialog.isShowing());
            assertNull(org.robolectric.util.ReflectionHelpers.getField(activity, "nearbyDialog"));
            assertNotNull(text(root(activity), "已选：书房电脑 · 更换"));
            android.widget.EditText address = org.robolectric.util.ReflectionHelpers.getField(activity, "bindingAddressInput");
            android.widget.EditText code = org.robolectric.util.ReflectionHelpers.getField(activity, "bindingCodeInput");
            assertEquals(device.address, address.getText().toString());
            assertNull(HubShortCodeForm.read(address, code));
            code.setText("123456");
            assertEquals(device.address, HubShortCodeForm.read(address, code).address);
            text(root(activity), "手动方式").performClick();
            assertEquals(0, address.length());
            assertEquals(0, code.length());
            address.setText("192.168.1.40");
            text(root(activity), "返回附近发现").performClick();
            assertEquals(0, address.length());
            assertFalse(new HubStore(activity).bound());
            text(root(activity), "查找附近电脑").performClick();
            activity.onBackPressed();
            shadowOf(Looper.getMainLooper()).idle();
            org.mockito.Mockito.verify(discovery.constructed().get(1)).stop();
        }
    }
    @Test public void shortCodeTimeoutStaysInTheDialogUntilDismissedWithoutAutomaticRetry() throws Exception {
        try (var controller = Robolectric.buildActivity(HubActivity.class).create()) {
            HubActivity activity = controller.get();
            page(activity,1);
            java.util.concurrent.ExecutorService worker = org.robolectric.util.ReflectionHelpers.getField(activity,"worker");
            String host = "192.168.1.20";
            var timeout = new java.net.SocketTimeoutException("fixture-only");
            var translated = HubLocalBinding.connectionError(timeout, HubLocalBinding.Step.NEARBY);
            String reason = "未完成：" + translated.getMessage();
            var transport = worker.submit(() -> {
                var mock = org.mockito.Mockito.mockStatic(HubLocalBinding.class);
                mock.when(() -> HubLocalBinding.lookup(host)).thenThrow(timeout);
                mock.when(() -> HubLocalBinding.connectionError(timeout, HubLocalBinding.Step.NEARBY)).thenReturn(translated);
                return mock;
            }).get();
            try (var network = org.mockito.Mockito.mockStatic(HubNetworkStamp.class)) {
                network.when(HubNetworkStamp::current).thenReturn("fixture-only");
                invoke(activity,"beginLocalBinding",new Class<?>[]{String.class,String.class},host,"012345");
                AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
                View decor = dialog.getWindow().getDecorView();
                assertNotNull(text(decor,"正在连接电脑…"));
                worker.submit(() -> {}).get();
                shadowOf(Looper.getMainLooper()).idle();
                assertTrue(dialog.isShowing());
                assertNotNull(text(decor,"绑定未完成"));
                assertNotNull(text(decor,translated.getMessage()));
                assertNull(text(decor,"等待电脑确认"));
                assertNotNull(text(root(activity),reason));
                snapshot(decor,"shortcode-timeout-dialog.png",480,200);
                dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick();
                shadowOf(Looper.getMainLooper()).idle();
                assertFalse(dialog.isShowing());
                assertFalse(new HubStore(activity).bound());
                worker.submit(() -> transport.verify(() -> HubLocalBinding.lookup(host))).get();
            } finally {
                worker.submit(transport::close).get();
            }
        }
    }

    @Test public void emptyNearbySearchExplainsTheNextStepAndRetryClearsIt() {
        try (var controller = Robolectric.buildActivity(HubActivity.class).create()) {
            HubActivity activity = controller.get();
            HubLanDiscovery search = org.mockito.Mockito.spy(new HubLanDiscovery(activity));
            org.mockito.Mockito.doNothing().when(search).start(org.mockito.Mockito.any());
            Object stats = org.robolectric.util.ReflectionHelpers.getField(search, "stats");
            org.robolectric.util.ReflectionHelpers.setField(stats, "state", "查找中");
            AlertDialog dialog = HubNearbyPicker.show(activity, search, device -> fail(), d -> {});
            View content = dialog.getWindow().getDecorView();
            shadowOf(Looper.getMainLooper()).idleFor(10, java.util.concurrent.TimeUnit.SECONDS);
            String empty = search.summary();
            assertNotNull(text(content, empty));
            assertTrue(empty.contains("同一网络") && empty.contains("绑定设备") && empty.contains("重新查找"));
            assertFalse(empty.contains("地址") || empty.contains("隔离"));
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).performClick();
            assertNull(text(content, empty));
            org.robolectric.util.ReflectionHelpers.setField(stats, "state", "没有可用的局域网接口");
            shadowOf(Looper.getMainLooper()).idleFor(10, java.util.concurrent.TimeUnit.SECONDS);
            assertNotNull(text(content, search.summary()));
            assertTrue(search.summary().contains("USB 网络共享"));
            dialog.dismiss();
        }
    }
    @Test public void unboundConnectionCheckPointsToNearbyInsteadOfAnAddress() throws Exception {
        try (var controller = Robolectric.buildActivity(HubActivity.class).create()) {
            invoke(controller.get(), "showConnectionDiagnostics", new Class<?>[]{});
            AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
            shadowOf(Looper.getMainLooper()).idle();
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).performClick();
            assertNotNull(text(dialog.getWindow().getDecorView(), "请先点「添加电脑」→「查找附近电脑」完成绑定。"));
            dialog.dismiss();
        }
    }
    @Test public void waitingForAuthorizationCanCopyLinkOrCancelAndRetry() throws Exception {
        try (var controller = Robolectric.buildActivity(HubActivity.class).create()) {
            HubActivity activity = controller.get();
            invoke(activity, "openAccount", new Class<?>[]{});
            String url = "https://login.tailscale.com/";
            org.robolectric.util.ReflectionHelpers.setField(activity, "authorizationUrl", url);
            invoke(activity, "beginBrowserWait", new Class<?>[]{});
            invoke(activity, "updateAccountActions", new Class<?>[]{boolean.class, boolean.class, boolean.class},
                    true, false, false);
            assertFalse(text(root(activity), "登录连接账号").isEnabled());
            text(root(activity), "复制授权链接").performClick();
            shadowOf(Looper.getMainLooper()).idle();
            android.content.ClipboardManager clipboard = activity.getSystemService(android.content.ClipboardManager.class);
            assertEquals(url, clipboard.getPrimaryClip().getItemAt(0).getText().toString());
            text(root(activity), "取消等待授权").performClick();
            assertNull(text(root(activity), "授权链接已复制。请在浏览器里打开，完成授权后回到 InPalm。"));
            assertNull(text(root(activity), "取消等待授权"));
            assertTrue(text(root(activity), "登录连接账号").isEnabled());
            assertNotNull(text(root(activity), "已停止等待，已保存的账号不受影响。可重新登录或连接。"));
        }
    }
    @Test public void accountHasItsOwnDestinationAndReturnsToItsSettingsParent() throws Exception {
        try (var controller = Robolectric.buildActivity(HubActivity.class).create()) {
            HubActivity activity = controller.get(); page(activity, 2);
            invoke(activity, "openAccount", new Class<?>[]{});
            assertEquals(4, page(activity)); assertNotNull(text(root(activity), "账号与连接"));
            assertNull(text(root(activity), "附近电脑")); assertNotNull(text(root(activity), "连接方式"));
            snapshot(root(activity), "tablet-account-connection.png", 800, 1200);
            activity.onBackPressed(); assertEquals(2, page(activity)); assertFalse(activity.isFinishing());
        }
    }
    @Test public void recreatedSubpageKeepsItsParentAndSystemBackBehavior() throws Exception {
        Bundle saved = new Bundle();
        try (var controller = Robolectric.buildActivity(HubActivity.class).create()) {
            page(controller.get(), 2); invoke(controller.get(), "openAccount", new Class<?>[]{});
            invoke(controller.get(), "onSaveInstanceState", new Class<?>[]{Bundle.class}, saved);
        }
        try (var controller = Robolectric.buildActivity(HubActivity.class).create(saved)) {
            assertEquals(4, page(controller.get())); controller.get().onBackPressed(); assertEquals(2, page(controller.get()));
        }
    }
    @Test public void checkAndLoginFeedbackIsVisibleOnThePageWhereItWasRequested() throws Exception {
        try (var controller = Robolectric.buildActivity(HubActivity.class).create()) {
            HubActivity activity = controller.get(); page(activity, 1);
            invoke(activity, "checkComputer", new Class<?>[]{}); shadowOf(Looper.getMainLooper()).idle();
            assertNotNull(text(root(activity), "请先添加电脑。"));
            assertNull(text(root(activity), "电脑地址"));
            assertNull(text(root(activity), "使用完整绑定码"));
            text(root(activity), "手动方式").performClick();
            assertNotNull(text(root(activity), "电脑 IPv4"));
            assertNotNull(text(root(activity), "使用完整绑定码")); assertNotNull(text(root(activity), "电脑地址"));
            invoke(activity, "refreshBindingSummary", new Class<?>[]{}); assertNotNull(text(root(activity), "电脑地址"));
            invoke(activity, "openAccount", new Class<?>[]{});
            invoke(activity, "showProgress", new Class<?>[]{String.class}, "正在获取账号授权地址…"); shadowOf(Looper.getMainLooper()).idle();
            assertNotNull(text(root(activity), "正在获取账号授权地址…"));
            invoke(activity, "showProgress", new Class<?>[]{String.class}, "授权请求超时，请重试。"); shadowOf(Looper.getMainLooper()).idle();
            assertNotNull(text(root(activity), "授权请求超时，请重试。"));
            activity.onBackPressed();
            assertEquals(1, page(activity));
            assertNotNull(text(root(activity), "电脑 IPv4"));
        }
    }
    @Test public void transientAccountErrorKeepsTheLoginRetryAction() throws Exception {
        try (var controller = Robolectric.buildActivity(HubActivity.class).create()) {
            HubActivity activity = controller.get(); invoke(activity, "openAccount", new Class<?>[]{});
            invoke(activity, "renderNetwork", new Class<?>[]{com.limelight.streamhub.networking.EmbeddedNetwork.Status.class, String.class}, null, "网络暂不可用");
            assertNotNull(text(root(activity), "网络暂不可用")); assertNotNull(text(root(activity), "登录连接账号"));
        }
    }
    @Test public void deviceAddressFeedbackRemainsVisibleAfterPresenceRefresh() throws Exception {
        try (var controller = Robolectric.buildActivity(HubActivity.class).create()) {
            HubActivity activity = controller.get();
            page(activity, 6);
            for (String message : new String[] {"正在验证电脑地址…", "未完成：连接超时", "电脑地址已更新，原绑定保留。"}) {
                invoke(activity, "showProgress", new Class<?>[]{String.class}, message);
                shadowOf(Looper.getMainLooper()).idle();
                invoke(activity, "renderDeviceState", new Class<?>[]{});
                TextView feedback = text(root(activity), message);
                assertNotNull("device page shows operation result", feedback);
                assertEquals(View.ACCESSIBILITY_LIVE_REGION_POLITE, feedback.getAccessibilityLiveRegion());
            }
            snapshot(root(activity), "device-address-feedback.png", 800, 1200);
        }
    }
    @Test public void bindingReturnsHomeOnlyAfterSuccessAndRetainsInputOnFailure() throws Exception {
        for (boolean success : new boolean[]{false, true}) {
            try (var network = org.mockito.Mockito.mockStatic(HubNetworkStamp.class);
                    var controller = Robolectric.buildActivity(HubActivity.class).create()) {
                network.when(HubNetworkStamp::current).thenReturn("test-network");
                HubActivity activity = controller.get(); page(activity, 1);
                java.lang.reflect.Field codeField = HubActivity.class.getDeclaredField("bindingCodeInput"); codeField.setAccessible(true);
                android.widget.EditText code = (android.widget.EditText)codeField.get(activity); code.setText("012345");
                Class<?> workType = Class.forName("com.limelight.streamhub.HubActivity$Work");
                Object work = java.lang.reflect.Proxy.newProxyInstance(workType.getClassLoader(), new Class<?>[]{workType}, (proxy, method, args) -> {
                    if (!success) throw new java.io.IOException("测试连接失败");
                    return "绑定已保存。";
                });
                java.util.concurrent.atomic.AtomicBoolean completed = new java.util.concurrent.atomic.AtomicBoolean();
                Runnable finish = () -> {
                    try { invoke(activity, "returnHomeAfterBinding", new Class<?>[]{}); }
                    catch (Exception error) { throw new AssertionError(error); }
                    completed.set(true);
                };
                invoke(activity, "run", new Class<?>[]{workType, Runnable.class}, work, finish);
                java.lang.reflect.Field busy = HubActivity.class.getDeclaredField("busy"); busy.setAccessible(true);
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
                while (busy.getBoolean(activity) && System.nanoTime() < deadline) {
                    Thread.sleep(10); shadowOf(Looper.getMainLooper()).idle();
                }
                assertFalse("binding operation completed", busy.getBoolean(activity));
                assertEquals(success, completed.get()); assertEquals(success ? 0 : 1, page(activity));
                assertEquals(success ? "" : "012345", code.getText().toString());
            }
        }
    }
    private int background(Context context) {
        TypedValue value = new TypedValue(); assertTrue(context.getTheme().resolveAttribute(android.R.attr.colorBackground, value, true)); return value.data;
    }
    @Test public void settingsQualityUsesTheAppThemeWhileStreamingKeepsDarkControls() throws Exception {
        for (int theme : new int[]{HubTheme.LIGHT, HubTheme.DARK}) {
            HubTheme.setMode(RuntimeEnvironment.getApplication(), theme);
            try (var controller = Robolectric.buildActivity(HubActivity.class).create()) {
                HubActivity activity = controller.get(); HubQualitySettings.show(activity, false, null);
                AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
                assertEquals(background(HubStreamUi.hubContext(activity)), background(dialog.getContext()));
                snapshot(dialog.getWindow().getDecorView(), "quality-settings-" + (theme == HubTheme.LIGHT ? "light" : "dark") + ".png", 520, 560); dialog.dismiss();
                HubQualitySettings.show(activity, true, null); dialog = ShadowAlertDialog.getLatestAlertDialog();
                assertEquals(background(HubStreamUi.context(activity)), background(dialog.getContext())); dialog.dismiss();
            }
        }
    }
    @Test public void manualSeparatesSectionHeadingsFromBodyInAScrollableView() throws Exception {
        try (var controller = Robolectric.buildActivity(HubActivity.class).create()) {
            HubActivity activity = controller.get(); invoke(activity, "showManual", new Class<?>[]{});
            AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog(); View decor = dialog.getWindow().getDecorView();
            TextView heading = text(decor, "添加电脑"); assertNotNull(heading); assertTrue(heading.getTypeface().isBold());
            ViewGroup sections = (ViewGroup)heading.getParent(); TextView body = (TextView)sections.getChildAt(1);
            assertTrue(heading.getTextSize() > body.getTextSize()); assertFalse(body.getTypeface().isBold());
            assertTrue(sections.getParent() instanceof ScrollView);
            assertTrue(((TextView)sections.getChildAt(sections.getChildCount()-1)).getText().toString().contains("重启后仍保持暂停"));
            snapshot(decor, "tablet-manual.png", 520, 720);
            ScrollView scroll = (ScrollView)sections.getParent(); scroll.scrollTo(0, 100000);
            TextView last = (TextView)sections.getChildAt(sections.getChildCount()-1);
            assertTrue("last manual paragraph remains reachable", last.getBottom() <= scroll.getScrollY() + scroll.getHeight());
            snapshot(decor, "tablet-manual-end.png", 520, 720);
            dialog.dismiss();
        }
    }
}
