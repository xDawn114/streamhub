package com.limelight.streamhub;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.view.MotionEvent;
import android.view.PixelCopy;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowAlertDialog;
import static org.junit.Assert.*;

/** Actual native view trees; unbound stores and create-only hub avoid starting any network. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk=34, application=android.app.Application.class, qualifiers="w360dp-h720dp-port-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class HubMobileUiTest {
    private void window(int width, int height, float scale) {
        RuntimeEnvironment.setQualifiers("w"+width+"dp-h"+height+"dp-"+(width>height?"land":"port")+"-mdpi");
        Configuration config = new Configuration(RuntimeEnvironment.getApplication().getResources().getConfiguration());
        config.fontScale=scale;
        RuntimeEnvironment.getApplication().getResources().updateConfiguration(config,
                RuntimeEnvironment.getApplication().getResources().getDisplayMetrics());
    }
    private void layout(View view,int width,int height) {
        for(int i=0;i<3;i++) {
            view.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height,View.MeasureSpec.EXACTLY));
            view.layout(0,0,width,height);
        }
    }
    private void snapshot(View view,String name) {
        String directory=System.getenv("STREAMHUB_RENDER_ROOT");if(directory==null || directory.isEmpty())return;
        java.io.File root=new java.io.File(directory);assertTrue(root.isDirectory() || root.mkdirs());
        android.graphics.Bitmap image=android.graphics.Bitmap.createBitmap(view.getWidth(),view.getHeight(),android.graphics.Bitmap.Config.ARGB_8888);
        view.draw(new android.graphics.Canvas(image));
        try(java.io.OutputStream output=new java.io.FileOutputStream(new java.io.File(root,name))) {
            assertTrue(image.compress(android.graphics.Bitmap.CompressFormat.PNG,100,output));
        }catch(java.io.IOException error){throw new AssertionError(error);}finally{image.recycle();}
    }
    private View content(Activity activity) { return ((ViewGroup)activity.findViewById(android.R.id.content)).getChildAt(0); }
    private TextView text(View root,String value) {
        if(root.getVisibility()!=View.VISIBLE)return null;
        if(root instanceof TextView && value.contentEquals(((TextView)root).getText()))return (TextView)root;
        if(root instanceof ViewGroup)for(int i=0;i<((ViewGroup)root).getChildCount();i++) {
            TextView found=text(((ViewGroup)root).getChildAt(i),value);if(found!=null)return found;
        }
        return null;
    }
    private Button button(View root,String value) {
        if(root.getVisibility()!=View.VISIBLE)return null;
        if(root instanceof Button && value.contentEquals(((Button)root).getText()))return (Button)root;
        if(root instanceof ViewGroup)for(int i=0;i<((ViewGroup)root).getChildCount();i++) {
            Button found=button(((ViewGroup)root).getChildAt(i),value);if(found!=null)return found;
        }
        return null;
    }
    private void readable(View root) {
        if(root.getVisibility()!=View.VISIBLE)return;
        if(root instanceof TextView) {
            TextView view=(TextView)root;
            if(view.getLayout()!=null && view.getText().length()>0)assertTrue("clipped label: "+view.getText()+" height="+view.getHeight()+" padding="+view.getCompoundPaddingTop()+"/"+view.getCompoundPaddingBottom()+" layout="+view.getLayout().getHeight()+" lines="+view.getLayout().getLineCount()+" scale="+view.getResources().getConfiguration().fontScale+" density="+view.getResources().getDisplayMetrics().density,
                    view.getLayout().getHeight()<=view.getHeight()-view.getCompoundPaddingTop()-view.getCompoundPaddingBottom()+2);
        }
        if(root instanceof Button)assertTrue("small target: "+((Button)root).getText(),root.getHeight()>=48);
        if(root instanceof ViewGroup)for(int i=0;i<((ViewGroup)root).getChildCount();i++) {
            View child=((ViewGroup)root).getChildAt(i);
            if(child.getVisibility()==View.VISIBLE && root.getWidth()>0)
                assertTrue("horizontal overflow in "+root.getClass().getSimpleName(),child.getLeft()>=0 && child.getRight()<=root.getWidth());
            readable(child);
        }
    }
    private View icon(View root, String description) {
        var matches = new java.util.ArrayList<View>();
        root.findViewsWithText(matches, description, View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION);
        var visible = matches.stream().filter(View::isShown).toArray(View[]::new);
        assertEquals(description, 1, visible.length);
        assertEquals(description, visible[0].getContentDescription());
        assertTrue(visible[0] instanceof android.widget.ImageButton);
        return visible[0];
    }

    private void completeTarget(View target, int usableBottom) {
        assertNotNull(target);
        Rect bounds = new Rect();
        assertTrue(target.getGlobalVisibleRect(bounds));
        assertEquals(target.getHeight(), bounds.height());
        assertEquals(String.valueOf(target.getContentDescription()) + " " + target + " parent="
                        + target.getParent() + " parentParent=" + target.getParent().getParent(),
                target.getWidth(), bounds.width());
        assertTrue(target + " bounds=" + bounds + " size=" + target.getWidth() + "x" + target.getHeight() + " parent=" + target.getParent().getClass().getSimpleName(), bounds.height() >= 44 && bounds.width() >= 44);
        assertTrue(bounds.bottom <= usableBottom);
    }
    @Test public void phoneNavigationFitsPortraitLandscapeAndLargeTextWithoutLosingSelection() {
        for(int[] size:new int[][]{{320,640},{411,850},{800,360}})for(float scale:new float[]{1f,1.5f,2f}) {
            window(size[0],size[1],scale);
            try(org.robolectric.android.controller.ActivityController<Activity> c=Robolectric.buildActivity(Activity.class).setup()) {
                Activity activity=c.get();final int[] selected={-1};
                HubNavigation nav=new HubNavigation(activity,new FrameLayout(activity),0,index->selected[0]=index);
                activity.setContentView(nav.view);layout(nav.view,size[0],size[1]);
                if(size[0]>size[1])assertEquals(84,nav.view.getChildAt(0).getLeft());
                assertNavigationState(nav, "全部设备");
                for(String name:new String[]{"全部设备","设置","文件"}) {
                    TextView label=text(nav.view,name);assertNotNull(label);
                    View target=(View)label.getParent();Rect bounds=new Rect();
                    assertTrue(target.getGlobalVisibleRect(bounds));assertTrue(bounds.width()>=48);assertTrue(bounds.height()>=48);
                    assertTrue(label.getBottom()<=target.getHeight());target.performClick();
                }
                assertEquals(3,selected[0]);nav.select(3);assertTrue(((View)text(nav.view,"文件").getParent()).isSelected());
                layout(nav.view,size[0],size[1]);
                assertNavigationState(nav, "文件");
                readable(nav.view);
            }
        }
    }

    @Test public void navigationUsesBlueIconAndLabelWithoutASelectedCapsule() {
        Context app = RuntimeEnvironment.getApplication();
        android.provider.Settings.Global.putFloat(app.getContentResolver(),
                android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 0f);
        android.provider.Settings.Global.putFloat(app.getContentResolver(),
                android.provider.Settings.Global.TRANSITION_ANIMATION_SCALE, 0f);
        window(800, 1200, 1f);
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            FrameLayout content = new FrameLayout(activity);
            content.setBackgroundColor(HubTheme.background(activity));
            HubNavigation nav = new HubNavigation(activity, content, 0, index -> {});
            activity.setContentView(nav.view);
            layout(nav.view, 800, 1200);
            View devices = (View) text(nav.view, "全部设备").getParent();
            View files = (View) text(nav.view, "文件").getParent();
            nav.select(3);
            snapshot(nav.view, "navigation-dock-glass.png");
            assertFalse(devices.isSelected());
            assertTrue(files.isSelected());
            assertNavigationState(nav, "文件");

            files.setPressed(true);
            files.refreshDrawableState();
            android.graphics.drawable.Drawable pressed = files.getBackground().getCurrent();
            assertTrue(pressed instanceof ColorDrawable);
            assertEquals(Color.TRANSPARENT, ((ColorDrawable) pressed).getColor());
        }
    }

    private void assertNavigationState(HubNavigation nav, String label) {
        View item = (View) text(nav.view, label).getParent();
        assertTrue(item.isSelected());
        assertEquals(HubTheme.accent(item.getContext()), text(nav.view, label).getCurrentTextColor());
        android.widget.ImageView icon = (android.widget.ImageView) ((ViewGroup) item).getChildAt(0);
        assertEquals(HubTheme.accent(item.getContext()), icon.getImageTintList().getDefaultColor());
        assertTrue(item.getBackground().getCurrent() instanceof ColorDrawable);
        assertEquals(Color.TRANSPARENT,
                ((ColorDrawable) item.getBackground().getCurrent()).getColor());
    }

    private static Bitmap pixels(View view) {
        Bitmap result = Bitmap.createBitmap(view.getWidth(), view.getHeight(), Bitmap.Config.ARGB_8888);
        view.draw(new Canvas(result));
        return result;
    }

    @Test public void dockLightFollowsAllThreeLayoutsThenLeavesOnlyBlueInk() {
        window(1000, 700, 1f);
        for (String side : new String[]{"left", "right", "bottom"}) {
            boolean horizontal = side.equals("bottom");
            try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
                Activity a = controller.get();
                a.getSharedPreferences("streamhub_controls", 0).edit()
                        .putString("landscape_quick_bar_position", side).commit();
                HubTheme.setMode(a, side.equals("right") ? HubTheme.DARK : HubTheme.LIGHT);
                HubNavigation nav = new HubNavigation(a, new View(a), 0, page -> {});
                a.setContentView(nav.view);
                layout(nav.view, 1000, 700);
                View files = (View) text(nav.view, "文件").getParent();
                View strip = (View) files.getParent();
                int x = horizontal ? strip.getWidth() / 2 : side.equals("right") ? 4 : strip.getWidth() - 4;
                int y = horizontal ? 4 : strip.getHeight() / 2;
                assertEquals(0, pixels(strip).getPixel(x, y));
                nav.select(2);
                assertNavigationState(nav, "设置");
                android.animation.ValueAnimator sweep = org.robolectric.util.ReflectionHelpers.getField(strip, "sweep");
                sweep.setCurrentPlayTime(sweep.getDuration() / 2);
                Bitmap moving = pixels(strip);
                int peak = moving.getPixel(x, y);
                assertEquals(0, moving.getPixel(1, 11));
                assertEquals(0, moving.getPixel(strip.getWidth() - 2, 11));
                assertTrue(side, Color.alpha(peak) > 24);
                snapshot((View) strip.getParent(), "motion-dock-" + side + ".png");
                nav.select(0);
                assertFalse(sweep.isRunning());
                assertEquals(peak, pixels(strip).getPixel(x, y));
                var main = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper());
                main.idleFor(java.time.Duration.ofMillis(400));
                assertEquals(0, pixels(strip).getPixel(x, y));
                assertNavigationState(nav, "全部设备");
                nav.arriveFrom(3);
                sweep = org.robolectric.util.ReflectionHelpers.getField(strip, "sweep");
                assertTrue(sweep.isRunning());
                strip.setVisibility(View.GONE);
                assertFalse(sweep.isRunning());
                strip.setVisibility(View.VISIBLE);
                android.provider.Settings.Secure.putInt(a.getContentResolver(), "high_text_contrast_enabled", 1);
                nav.select(3);
                assertNavigationState(nav, "文件");
                assertEquals(0, pixels(strip).getPixel(x, y));
                android.provider.Settings.Secure.putInt(a.getContentResolver(), "high_text_contrast_enabled", 0);
            }
        }
    }

    @Test public void presetMarkerDoesNotCommitPressOrCancelledScroll() {
        HubMotionClock.start();
        window(800, 1200, 1f);
        try (var c = Robolectric.buildActivity(HubActivity.class).create()) {
            HubActivity a = c.get();
            HubTheme.setMode(a, HubTheme.LIGHT);
            HubStore store = new HubStore(a);
            store.put("qualityPreset", "smooth");
            HubQualitySettings.show(a, false, null);
            AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
            HubMotionClock.frames(3);
            var list = dialog.getListView();
            View row = list.getChildAt(2);
            assertNotNull(row);
            assertTrue(hasMarker(list, 10, HubTheme.accent(a), 0, list.getChildAt(0).getBottom()));
            long now = android.os.SystemClock.uptimeMillis();
            float y = (row.getTop() + row.getBottom()) * .5f;
            MotionEvent down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 90, y, 0);
            assertTrue(list.dispatchTouchEvent(down));
            down.recycle();
            // A quick tap can dismiss the dialog before its initial spring has settled.
            assertTrue(hasMarker(list, 10, HubTheme.accent(a), row.getTop(), row.getBottom()));
            HubMotionClock.frames(6);
            snapshot(dialog.getWindow().getDecorView(), "motion-quality-press.png");
            assertTrue(hasMarker(list, 10, HubTheme.accent(a), row.getTop(), row.getBottom()));
            assertEquals("smooth", store.get("qualityPreset", ""));
            MotionEvent cancel = MotionEvent.obtain(now, now + 96, MotionEvent.ACTION_CANCEL, 90, y, 0);
            list.dispatchTouchEvent(cancel);
            cancel.recycle();
            assertFalse(hasMarker(list, 10, HubTheme.accent(a), 0, list.getHeight()));
            assertTrue(dialog.isShowing());
            assertEquals("smooth", store.get("qualityPreset", ""));
            list.performItemClick(row, 2, 2);
            assertFalse(dialog.isShowing());
            assertEquals("quality", store.get("qualityPreset", ""));
            HubMotionClock.frames(25);
        }
    }

    private static boolean hasMarker(View host, int x, int color, int start, int end) {
        Bitmap image = pixels(host);
        int count = 0;
        for (int y = start; y < end; y++)
            if (image.getPixel(x, y) == color) count++;
        image.recycle();
        return count >= 12;
    }

    @Test public void streamPresetsSaveImmediatelyDuringRapidSelection() {
        HubMotionClock.start();
        window(360, 720, 1f);
        try (var c = Robolectric.buildActivity(Activity.class).setup()) {
            Activity a = c.get();
            HubStore store = new HubStore(a);
            HubStreamPage page = new HubStreamPage(a, () -> {});
            page.setBackgroundColor(HubStreamUi.SURFACE);
            a.setContentView(page);
            HubQualitySettings.show(a, page);
            layout(page, 320, 640);
            var group = (android.widget.RadioGroup) ((ViewGroup) page.getChildAt(0)).getChildAt(1);
            HubMotionClock.frames(25);
            group.getChildAt(0).performClick();
            assertEquals("smooth", store.get("qualityPreset", ""));
            HubMotionClock.frames(3);
            group.getChildAt(2).performClick();
            assertEquals("quality", store.get("qualityPreset", ""));
            HubMotionClock.frames(6);
            snapshot(page, "motion-quality-stream.png");
            View target = group.getChildAt(2);
            assertTrue(hasMarker(group, 1, HubStreamUi.ACCENT, target.getTop(), target.getBottom()));
            HubMotionClock.frames(25);
            assertFalse(hasMarker(group, 1, HubStreamUi.ACCENT, 0, group.getHeight()));
            assertEquals(group.getChildAt(2).getId(), group.getCheckedRadioButtonId());
        }
    }

    @Test public void unavailableQuickAudioOpensOutputSettingsInsteadOfDisablingTheButton() {
        window(800, 1200, 1f);
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            FrameLayout root = new FrameLayout(activity);
            activity.setContentView(root);
            int[] settingsOpened = {0}, audioToggled = {0};
            RtInputToolbar toolbar = new RtInputToolbar(activity, root, new RtInputToolbar.Callbacks() {
                public void showKeyboard() {}
                public void showFullKeyboard() {}
                public void sendText(String text) {}
                public void sendKeys(short[] keys) {}
                public boolean audioAvailable() { return false; }
                public void toggleAudio() { audioToggled[0]++; }
                public void showAudioSettings(HubStreamPage page) { settingsOpened[0]++; }
            });
            toolbar.show();
            layout(root, 800, 1200);
            Button sound = button(root, "声音关");
            assertNotNull(sound);
            assertTrue(sound.isEnabled());
            sound.performClick();
            assertEquals(1, settingsOpened[0]);
            assertEquals(0, audioToggled[0]);
        }
    }

    @Test public void dockSamplesOnlyWhenSafeAndNeverLeaksLegibleTextOnSoftwareCanvas() {
        Context app = RuntimeEnvironment.getApplication();
        android.provider.Settings.Global.putFloat(app.getContentResolver(),
                android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 0f);
        window(320, 640, 1f);
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            View content = new View(activity);
            content.setBackgroundColor(Color.MAGENTA);
            HubNavigation nav = new HubNavigation(activity, content, 0, index -> {});
            activity.setContentView(nav.view);
            layout(nav.view, 320, 640);
            HubGlass.Backdrop dock = org.robolectric.util.ReflectionHelpers.getField(nav, "sample");
            assertFalse(HubTheme.decorativeMotion(activity));
            assertTrue(dock.canSample(true, true));
            assertFalse(dock.canSample(false, true));
            assertFalse(dock.canSample(true, false));
            Bitmap pixels = Bitmap.createBitmap(dock.getWidth(), dock.getHeight(), Bitmap.Config.ARGB_8888);
            dock.draw(new Canvas(pixels));
            int upper = pixels.getPixel(90, 5), lower = pixels.getPixel(90, dock.getHeight() - 6);
            assertEquals(255, Color.alpha(upper));
            assertEquals(255, Color.alpha(lower));
            assertNotEquals(upper, lower);
            assertNotEquals(HubTheme.surface(activity), upper);
            assertNotEquals(Color.MAGENTA, upper);
            HubAurora.setVideoVisible(activity, true);
            try { assertFalse(dock.canSample(true, true)); }
            finally { HubAurora.setVideoVisible(activity, false); }
            var power = org.robolectric.Shadows.shadowOf(app.getSystemService(android.os.PowerManager.class));
            power.setIsPowerSaveMode(true);
            try { assertFalse(dock.canSample(true, true)); }
            finally { power.setIsPowerSaveMode(false); }
            android.provider.Settings.Secure.putInt(app.getContentResolver(), "high_text_contrast_enabled", 1);
            assertFalse(dock.canSample(true, true));
            dock.draw(new Canvas(pixels));
            assertEquals(HubTheme.surface(activity), pixels.getPixel(90, 5));
            assertEquals(HubTheme.surface(activity), pixels.getPixel(90, dock.getHeight() - 6));
            android.provider.Settings.Secure.putInt(app.getContentResolver(), "high_text_contrast_enabled", 0);
            dock.draw(new Canvas(pixels));
            assertEquals(upper, pixels.getPixel(90, 5));
            assertEquals(lower, pixels.getPixel(90, dock.getHeight() - 6));
            pixels.recycle();
        }
    }

    private int actionColor(View button, int y) {
        Bitmap face = Bitmap.createBitmap(button.getWidth(), button.getHeight(), Bitmap.Config.ARGB_8888);
        button.getBackground().setBounds(0, 0, face.getWidth(), face.getHeight());
        button.getBackground().draw(new Canvas(face));
        int pixel = face.getPixel(face.getWidth() / 2, y);
        face.recycle();
        return pixel;
    }

    @Test public void initialHomeActionEntranceDoesNotOffsetButtonsIntoCardPadding() {
        window(1280, 800, 1f);
        new HubStore(RuntimeEnvironment.getApplication()).put("invitation", "test-only");
        try (var controller = Robolectric.buildActivity(HubActivity.class).setup()) {
            View root = content(controller.get());
            TextView remoteLabel = text(root, "远程桌面");
            assertNotNull(remoteLabel);
            View remote = (View) remoteLabel.getParent();
            assertEquals(0f, remote.getTranslationY(), .01f);
            layout(root, 1280, 800);
            Rect visible = new Rect();
            assertTrue(remote.getGlobalVisibleRect(visible));
            assertEquals(remote.getHeight(), visible.height());
        }
    }

    @Test public void firstTabletGuideKeepsRouteActionsAndOnlyReturnsForANewComputer() {
        HubStore store = new HubStore(RuntimeEnvironment.getApplication());
        store.put("invitation", "test-only");
        for (int[] size : new int[][]{{320,640}, {1200,800}, {800,1200}})
            for (int theme : new int[]{HubTheme.LIGHT,HubTheme.DARK}) {
                int width = size[0], height = size[1];
                store.put("deviceId", "fixture-" + width + "-" + theme);
                window(width, height, width == 320 ? 1.5f : 1f);
                HubTheme.setMode(RuntimeEnvironment.getApplication(), theme);
                try (var c = Robolectric.buildActivity(HubActivity.class).create()) {
                    View home = content(c.get());
                    layout(home, width, height);
                    View start = (View)text(home, "用作副屏").getParent();
                    assertTrue(start.performClick());
                    AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
                    View root = dialog.getWindow().getDecorView();
                    int w = Math.min(width - 32, 520);
                    root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(height - 48, View.MeasureSpec.AT_MOST));
                    layout(root, w, root.getMeasuredHeight());
                    assertNotNull(text(root, "首次使用副屏"));
                    String tips = ((TextView)dialog.findViewById(android.R.id.message)).getText().toString();
                    for (String item : new String[]{"中档", "当前分辨率", "扩展", "动态壁纸", "USB 网络共享"})
                        assertTrue(tips.contains(item));
                    snapshot(root, "tablet-first-" + width + (theme == HubTheme.LIGHT ? "-light.png" : "-dark.png"));
                    for (String item : new String[]{"无线网络", "USB 网络共享"}) {
                        Button action = button(root, item);
                        assertNotNull(action);
                        assertTrue(action.getWidth() > 0 && action.getHeight() >= 48);
                        assertTrue(action.getLayout().getEllipsisCount(0) == 0);
                        Rect bounds = new Rect(0, 0, action.getWidth(), action.getHeight());
                        ((ViewGroup)root).offsetDescendantRectToMyCoords(action, bounds);
                        assertTrue(item + " clipped " + bounds, new Rect(0,0,w,root.getHeight()).contains(bounds));
                    }
                    dialog.cancel();
                    assertEquals("", store.tabletSize());
                    store.saveTabletSize(store.get("bindingRevision", ""), "2400x1600");
                    assertTrue(start.performClick());
                    dialog = ShadowAlertDialog.getLatestAlertDialog();
                    assertEquals(2, dialog.getListView().getAdapter().getCount());
                    assertTrue(dialog.getButton(AlertDialog.BUTTON_NEUTRAL).performClick());
                    org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
                    assertEquals("auto", store.tabletSize());
                    dialog = ShadowAlertDialog.getLatestAlertDialog();
                    assertEquals("副屏连接方式", org.robolectric.Shadows.shadowOf(dialog).getTitle().toString());
                    dialog.dismiss();
                } finally { HubTheme.setMode(RuntimeEnvironment.getApplication(), HubTheme.SYSTEM); }
            }
    }

    @Test public void resolutionMenuMarksMatchingDriverSizesAndNeverOffersInventedSizes() {
        window(360, 720, 1f);
        try (var c = Robolectric.buildActivity(Activity.class).setup();
             HubLiveControls controls = new HubLiveControls(c.get())) {
            HubStreamPage page = new HubStreamPage(c.get(), () -> {});
            page.setBackgroundColor(0xff202226);
            String modes = "[{\"width\":1920,\"height\":1080,\"refreshRate\":60}]";
            controls.showResolution(page, 1920, 1080, 60, 3048, 2032, modes, (w,h,f) -> fail());
            assertNotNull(text(page,"电脑没有提供匹配本机比例的尺寸，画面边缘会留黑。"));
            assertNull(text(page,"1920 × 1280 · 匹配"));
            page.clear();
            int[] applied = {0};
            controls.showResolution(page, 1920, 1080, 60, 3048, 2032, modes.substring(0, modes.length()-1)
                    + ",{\"width\":1920,\"height\":1280,\"refreshRate\":60}]",
                    (w,h,f) -> { assertEquals(1920,w); assertEquals(1280,h); assertEquals(60,f); applied[0]++; });
            layout(page, 320, 420);
            snapshot(page, "tablet-resolution.png");
            assertNotNull(text(page,"1920 × 1080 · 当前"));
            android.widget.RadioButton match = (android.widget.RadioButton) text(page,"1920 × 1280 · 匹配");
            match.performClick();
            assertTrue(match.isChecked());
            assertTrue(button(page,"立即应用").performClick());
            assertEquals(0, applied[0]);
            assertTrue(button(page,"应用并重连").performClick());
            assertEquals(1, applied[0]);
        }
    }

    @Test public void currentResolutionCanApplyOnlyTheWirelessCapOrBothChangesAtOnce() {
        for (String route : new String[]{"lan", "remote", "usb"}) {
            window(320, 640, 1f);
            try (var c = Robolectric.buildActivity(Activity.class).setup();
                 HubLiveControls controls = new HubLiveControls(c.get())) {
                c.get().getIntent().putExtra("HubRouteType", route);
                HubStreamPage page = new HubStreamPage(c.get(), () -> {});
                page.setBackgroundColor(0xff202226);
                String modes = "[{\"width\":1920,\"height\":1080,\"refreshRate\":60},"
                        + "{\"width\":1920,\"height\":1280,\"refreshRate\":90},"
                        + "{\"width\":2400,\"height\":1600,\"refreshRate\":60},"
                        + "{\"width\":2560,\"height\":1440,\"refreshRate\":90}]";
                int[] applied = new int[4];
                int initial = route.equals("remote") ? 90 : 60;
                c.get().getIntent().putExtra("HubTabletFpsLimit", initial);
                controls.showResolution(page, 1920, 1280, initial, 3096, 2064, modes,
                        (w,h,f) -> {applied[0]++; applied[1]=w; applied[2]=h; applied[3]=f;});
                layout(page, 320, 480);
                if (route.equals("usb")) {
                    assertNull(text(page, "90 FPS"));
                    page.clear();
                    c.get().getIntent().putExtra("HubRouteType", "lan");
                    controls.showResolution(page, 1920, 1080, 60, 1920, 1080, null, (w,h,f) -> fail());
                    assertNull(text(page, "90 FPS"));
                    continue;
                }
                int requested = initial == 60 ? 90 : 60;
                assertTrue(((android.widget.RadioButton) text(page, initial+" FPS")).isChecked());
                page.jumpDrawablesToCurrentState();
                snapshot(page, "tablet-resolution-"+route+".png");
                text(page, requested+" FPS").performClick();
                assertTrue(((android.widget.RadioButton) text(page, requested+" FPS")).isChecked());
                assertTrue(((android.widget.RadioButton) text(page, "1920 × 1280 · 当前 · 匹配")).isChecked());
                button(page, "立即应用").performClick();
                button(page, "取消").performClick();
                assertEquals(0, applied[0]);
                if (route.equals("remote")) text(page, "2400 × 1600 · 匹配").performClick();
                button(page, "立即应用").performClick();
                button(page, "应用并重连").performClick();
                assertArrayEquals(route.equals("lan") ? new int[]{1,1920,1280,90} : new int[]{1,2400,1600,60}, applied);
                assertEquals(60, HubTransportPolicy.wirelessTabletFps(new HubStore(c.get())));
                button(page, "其他分辨率").performClick();
                assertEquals(View.VISIBLE, text(page, "2560 × 1440").getVisibility());
            }
        }
    }

    @Test public void rateOnlyNeverSilentlyPicksAnotherSizeOnAnIncompleteModeList() {
        try (var c = Robolectric.buildActivity(Activity.class).setup();
             HubLiveControls controls = new HubLiveControls(c.get())) {
            c.get().getIntent().putExtra("HubRouteType", "lan");
            for (boolean canResize : new boolean[]{true,false}) {
                c.get().getIntent().putExtra("HubSupportsResolution",canResize)
                        .putExtra("HubSupportedDisplayModes","[{\"width\":1280,\"height\":800,\"refreshRate\":60}]");
                HubStreamPage page = new HubStreamPage(c.get(), () -> {});
                int[] applied = new int[3];
                HubGamePanelBridge.resolution(c.get(), page, controls, true, true, 1920, 1200, 60, () -> 0,
                        (w,h,f) -> {applied[0]=w; applied[1]=h; applied[2]=f;});
                button(page, "立即应用").performClick();
                assertNull(text(page,"应用并重连"));
                text(page,"90 FPS").performClick();
                button(page, "立即应用").performClick();
                button(page, "应用并重连").performClick();
                assertArrayEquals(new int[]{1920,1200,90}, applied);
            }
        }
    }

    @Test public void homeActionsReflowAndFullLabelsFitOnSmallPhonesInBothThemes() {
        new HubStore(RuntimeEnvironment.getApplication()).put("invitation", "test-only");
        for(int[] size:new int[][]{{320,640},{411,850}})for(int theme:new int[]{HubTheme.LIGHT,HubTheme.DARK}) {
            window(size[0],size[1],1.5f);HubTheme.setMode(RuntimeEnvironment.getApplication(),theme);
            try(org.robolectric.android.controller.ActivityController<HubActivity> c=Robolectric.buildActivity(HubActivity.class).create()) {
                View root=content(c.get());layout(root,size[0],size[1]);
                TextView remote=text(root,"远程桌面"),extended=text(root,"用作副屏");
                assertNotNull(remote);assertNotNull(extended);
                View first=(View)remote.getParent(),second=(View)extended.getParent();
                assertTrue(second.getTop()>=first.getBottom()+8);readable(root);
                View files = (View) text(root, "文件与传图").getParent();
                assertTrue(files.getTop() >= second.getBottom() + 8 && files.isEnabled());
                assertEquals(first.getHeight(),second.getHeight());
                assertEquals(remote.getTextSize(),extended.getTextSize(),.01f);
                assertEquals(remote.getTypeface().getStyle(),extended.getTypeface().getStyle());
                assertTrue(first.isEnabled() && second.isEnabled());
                for (int y : new int[]{3, first.getHeight() - 4}) {
                    int main = actionColor(first, y), other = actionColor(second, y);
                    assertNotEquals(main, other);
                    assertTrue(androidx.core.graphics.ColorUtils.calculateContrast(remote.getCurrentTextColor(), main) >= 4.5);
                    assertTrue(androidx.core.graphics.ColorUtils.calculateContrast(extended.getCurrentTextColor(), other) >= 4.5);
                    assertEquals(0xff2f70e0, main);
                    assertEquals(Color.WHITE, remote.getCurrentTextColor());
                    assertEquals(theme == HubTheme.LIGHT ? 0xffedf3ff : 0xff223451, other);
                    assertEquals(HubTheme.accent(c.get()), extended.getCurrentTextColor());
                }
                assertNotNull(text(root,"全部设备"));
                snapshot(root,"phone-home-"+size[0]+"-"+(theme==HubTheme.LIGHT?"light":"dark")+"-font150.png");
            }finally{HubTheme.setMode(RuntimeEnvironment.getApplication(),HubTheme.SYSTEM);}
        }
    }
    @Test public void stageTwoPagesKeepThreeActionsAndSeparateDiagnosticsInBothThemes() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        android.provider.Settings.Global.putFloat(app.getContentResolver(),
                android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 0f);
        var page = HubActivity.class.getDeclaredMethod("showPage", int.class);
        page.setAccessible(true);
        var update = HubActivity.class.getDeclaredMethod("refreshDiagnosticsCard");
        update.setAccessible(true);
        for (int[] size : new int[][]{{320,640},{800,1200},{1280,800}}) {
            int w = size[0], h = size[1];
            for (int theme : new int[]{HubTheme.LIGHT, HubTheme.DARK}) {
                window(w, h, 1f);
                HubTheme.setMode(app, theme);
                String prefix = "phase2-" + w + (theme == HubTheme.DARK ? "-dark-" : "-light-");
                app.getSharedPreferences("streamhub-device", Context.MODE_PRIVATE).edit().clear().commit();
                try (var controller = Robolectric.buildActivity(HubActivity.class).create()) {
                    View root = content(controller.get());
                    layout(root, w, h);
                    readable(root);
                    for (String label : new String[]{"InPalm", "1　电脑端点「绑定设备」", "2　查找附近电脑，输入 6 位短码", "3　核对校验码，在电脑确认"})
                        assertNotNull(text(root, label));
                    assertNull(text(root, "让电脑随身而行"));
                    assertNull(text(root, "用作副屏"));
                    snapshot(root, prefix + "empty.png");
                    button(root, "添加电脑").performClick();
                    layout(root, w, h);
                    readable(root);
                    assertNotNull(text(root, "查找附近电脑"));
                    assertNotNull(text(root, "短码见电脑端「绑定设备」。如有网络访问提醒，请先检查。"));
                    assertNull(text(root, "电脑 IPv4"));
                    Button remote = button(root, "设置异地连接 ›");
                    Rect link = new Rect();
                    remote.getDrawingRect(link);
                    ((ViewGroup) root).offsetDescendantRectToMyCoords(remote, link);
                    assertTrue("binding link " + link, link.bottom <= h - (w > h ? 0 : 80));
                    snapshot(root, prefix + "bind.png");
                    button(root, "手动方式").performClick();
                    layout(root, w, h);
                    readable(root);
                    assertNotNull(text(root, "使用完整绑定码"));
                    snapshot(root, prefix + "manual.png");
                    FrameLayout slot = org.robolectric.util.ReflectionHelpers.getField(controller.get(), "pageSlot");
                    ScrollView form = (ScrollView) slot.getChildAt(1);
                    assertFalse(form.getClipToPadding());
                    assertEquals(HubUiKit.dp(app, HubNavigation.dockInset(HubWindowLayout.of(app))),
                            form.getPaddingBottom());
                    form.scrollTo(0, 100000);
                    Rect submit = new Rect();
                    Button verify = button(root, "验证并绑定");
                    verify.getDrawingRect(submit);
                    form.offsetDescendantRectToMyCoords(verify, submit);
                    submit.offset(0, -form.getScrollY());
                    assertTrue("manual binding " + submit, submit.top >= 0
                            && submit.bottom <= form.getHeight() - form.getPaddingBottom());
                    snapshot(root, prefix + "manual-bottom.png");
                }
                HubStore store = new HubStore(app);
                store.put("invitation", "test-only");
                store.put("deviceName", "书房电脑");
                HubSessionDiagnostics.begin(app, "remote", "lan");
                HubSessionDiagnostics.phase(app, "first-frame", 1800);
                try (var controller = Robolectric.buildActivity(HubActivity.class).create()) {
                    HubActivity activity = controller.get();
                    org.robolectric.util.ReflectionHelpers.setField(activity, "computerOnline", true);
                    org.robolectric.util.ReflectionHelpers.callInstanceMethod(activity, "renderDeviceState");
                    View root = content(activity);
                    layout(root, w, h);
                    readable(root);
                    assertNotNull(text(root, "在线"));
                    for (String label : new String[]{"远程桌面", "用作副屏", "文件与传图"}) {
                        View target = (View) text(root, label).getParent();
                        Rect bounds = new Rect();
                        target.getDrawingRect(bounds);
                        ((ViewGroup) root).offsetDescendantRectToMyCoords(target, bounds);
                        assertTrue(label + " " + bounds, bounds.top >= 0 && bounds.height() >= 48
                                && bounds.bottom <= h - (w > h ? 0 : 80));
                    }
                    assertNull(text(root, "查看连接诊断 ›"));
                    snapshot(root, prefix + "bound.png");
                    ((View) text(root, "文件与传图").getParent()).performClick();
                    android.content.Intent files = org.robolectric.Shadows.shadowOf(activity).getNextStartedActivity();
                    assertEquals(HubFilesActivity.class.getName(), files.getComponent().getClassName());
                    assertEquals(0, files.getIntExtra("HubDockFrom", -1));
                    HubSessionDiagnostics.begin(app, "tablet", "remote");
                    HubSessionDiagnostics.phase(app, "failed-remote-display", 1830);
                    update.invoke(activity);
                    layout(root, w, h);
                    readable(root);
                    assertNotNull(text(root, "上次副屏未完成"));
                    assertNotNull(text(root, "查看连接诊断 ›"));
                    snapshot(root, prefix + "error.png");
                    View identity = (View) text(root, "书房电脑").getParent().getParent();
                    assertEquals("设备与权限", identity.getContentDescription());
                    assertTrue(identity.performClick());
                    layout(root, w, h);
                    assertNotNull(text(root, "安全与权限"));
                    snapshot(root, prefix + "details.png");
                    page.invoke(activity, 2);
                    layout(root, w, h);
                    FrameLayout slot = org.robolectric.util.ReflectionHelpers.getField(activity, "pageSlot");
                    ((ScrollView) slot.getChildAt(2)).scrollTo(0, 100000);
                    assertNotNull(text(root, "清除当前电脑绑定"));
                    snapshot(root, prefix + "security.png");
                }
            }
        }
    }
    @Test public void classicCardsAndCanvasStayFlatInReducedMotionAndHighContrast() {
        Context app = RuntimeEnvironment.getApplication();
        android.provider.Settings.Global.putFloat(app.getContentResolver(),
                android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 0f);
        window(320, 640, 1f);
        for (int theme : new int[]{HubTheme.LIGHT, HubTheme.DARK}) {
            HubTheme.setMode(app, theme);
            HubGlass card = new HubGlass(app, HubTheme.CARD_RADIUS);
            card.setBounds(0, 0, 320, 180);
            android.graphics.Bitmap surface = android.graphics.Bitmap.createBitmap(
                    320, 180, android.graphics.Bitmap.Config.ARGB_8888);
            for (int contrast : new int[]{0, 1}) {
                android.provider.Settings.Secure.putInt(app.getContentResolver(), "high_text_contrast_enabled", contrast);
                HubAurora sky = HubAurora.find(HubAurora.root(app));
                layout(sky, 320, 180);
                sky.draw(new android.graphics.Canvas(surface));
                int skyTop = surface.getPixel(260, 8), skyBottom = surface.getPixel(72, 172);
                assertEquals(theme == HubTheme.LIGHT ? 0xfff4f6f8 : 0xff151517, skyTop);
                assertEquals(skyTop, skyBottom);
                card.draw(new android.graphics.Canvas(surface));
                int left = surface.getPixel(20, 32), right = surface.getPixel(300, 148);
                assertEquals(theme == HubTheme.LIGHT ? Color.WHITE : 0xff232324, left);
                assertEquals(left, right);
                assertTrue(androidx.core.graphics.ColorUtils.calculateContrast(HubTheme.muted(app), left) >= 4.5);
            }
            surface.recycle();
            try (var controller = Robolectric.buildActivity(HubActivity.class).create()) {
                View root = content(controller.get());
                layout(root, 320, 640);
                readable(root);
                assertNotNull(button(root, "添加电脑"));
                snapshot(root, "phase2-320-contrast-" + theme + ".png");
            }
        }
    }
    @Test public void compactConnectionFeedbackKeepsCancelAboveHistoryAndClearsOldErrors() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        new HubStore(app).put("invitation", "test-only");
        new HubStore(app).put("deviceName", "LABPC");
        HubSessionDiagnostics.begin(app, "tablet", "remote");
        HubSessionDiagnostics.phase(app, "failed-remote-display", 1700);
        window(320, 640, 1.5f);
        try (var controller = Robolectric.buildActivity(HubActivity.class).setup()) {
            HubActivity activity = controller.get();
            View root = content(activity);
            layout(root, 320, 640);
            assertNotNull(text(root, "查看连接诊断 ›"));
            readable(root);
            var setBusy = HubActivity.class.getDeclaredMethod("setBusy", boolean.class);
            setBusy.setAccessible(true);
            setBusy.invoke(activity, true);
            try {
                Button cancel = org.robolectric.util.ReflectionHelpers.getField(activity, "cancelConnection");
                cancel.setVisibility(View.VISIBLE);
                var progress = HubActivity.class.getDeclaredMethod("showProgress", String.class);
                progress.setAccessible(true);
                progress.invoke(activity, "正在配置副屏分辨率和方向…");
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
                layout(root, 320, 640);
                readable(root);
                assertNull(text(root, "查看连接诊断 ›"));
                assertNotNull(text(root, "正在配置副屏分辨率和方向…"));
                assertEquals(cancel, button(root, "取消连接"));
                snapshot(root, "phone-connecting.png");
            } finally {
                setBusy.invoke(activity, false);
            }
        }
    }
    @Test public void wideTabletKeepsCenteredRailAndSideBySideHomeActions() throws Exception {
        new HubStore(RuntimeEnvironment.getApplication()).put("invitation", "test-only");
        window(1280,800,1f);
        try(org.robolectric.android.controller.ActivityController<HubActivity> c=Robolectric.buildActivity(HubActivity.class).create()) {
            View root=content(c.get());layout(root,1280,800);
            View rail = text(root, "设置");
            while (rail != null && !(rail instanceof ScrollView)) rail = (View) rail.getParent();
            assertNotNull(rail);
            assertEquals(84, rail.getWidth());
            assertEquals(400f, (rail.getTop() + rail.getBottom()) / 2f, 1f);
            assertTrue(rail.getHeight() < 260);
            View first=(View)text(root,"远程桌面").getParent(),second=(View)text(root,"用作副屏").getParent();
            View files=(View)text(root,"文件与传图").getParent();
            assertTrue(files.getLeft() >= second.getRight()+8);
            assertNull(text(root,"查看并操作电脑主屏"));
            assertNull(text(root,"发照片、取文件"));
            assertNull(text(root,"权限由电脑管理"));
            assertEquals(80, first.getHeight());
            assertEquals(first.getTop(),second.getTop());assertTrue(second.getLeft()>=first.getRight()+8);readable(root);
            java.lang.reflect.Field slotField=HubActivity.class.getDeclaredField("pageSlot");slotField.setAccessible(true);
            ScrollView home=(ScrollView)((FrameLayout)slotField.get(c.get())).getChildAt(0);
            View page=((FrameLayout)home.getChildAt(0)).getChildAt(0);
            View viewport=(View)page.getParent();
            assertEquals("home starts at the top of the viewport",0,page.getTop());
            assertEquals(24,page.getPaddingTop());
            assertEquals((viewport.getWidth()-page.getWidth())/2,page.getLeft(),1);
            assertNull(text(root,"使用提示"));assertNull(text(root,"连接历史"));
            snapshot(root,"tablet-home-landscape.png");
        }
    }
    @Test public void savedComputersRemainSelectableAndReadableAtLargeFont() throws Exception {
        for (int[] size : new int[][] {{360, 800}, {1280, 800}}) {
            window(size[0], size[1], 2f);
            try (org.robolectric.android.controller.ActivityController<HubActivity> c =
                    Robolectric.buildActivity(HubActivity.class).create()) {
                HubActivity activity = c.get();
                android.content.SharedPreferences prefs = activity.getSharedPreferences(
                        "streamhub-device", android.content.Context.MODE_PRIVATE);
                prefs.edit().putString("deviceId", "A").putString("deviceName", "Computer A")
                        .putString("invitation", "sealed-a")
                        .putString("savedBindingsV1", new org.json.JSONObject().put("B",
                                new org.json.JSONObject().put("deviceId", "B")
                                        .put("deviceName", "Computer B").put("invitation", "sealed-b")).toString())
                        .commit();
                java.lang.reflect.Method build = HubActivity.class.getDeclaredMethod("build");
                build.setAccessible(true);
                build.invoke(activity);
                View root = content(activity);
                layout(root, size[0], size[1]);
                assertNotNull(text(root, "Computer A"));
                TextView other = text(root, "Computer B");
                assertNotNull(other);
                snapshot(root, "multi-binding-before-" + size[0] + "-font200.png");
                readable(root);
                ((View) other.getParent().getParent()).performClick();
                assertEquals("B", prefs.getString("deviceId", ""));
                assertEquals("sealed-b", prefs.getString("invitation", ""));
                root = content(activity);
                layout(root, size[0], size[1]);
                TextView first = text(root, "Computer A");
                assertNotNull(first);
                ((View) first.getParent().getParent()).performClick();
                assertEquals("A", prefs.getString("deviceId", ""));
                assertEquals("sealed-a", prefs.getString("invitation", ""));
                root = content(activity);
                layout(root, size[0], size[1]);
                snapshot(root, "multi-binding-" + size[0] + "-font200.png");
                readable(root);
                prefs.edit().clear().commit();
            }
        }
    }

    @Test public void addressUpdateCanBeCancelledWithoutTouchingTheBinding() throws Exception {
        window(360, 800, 1.5f);
        try (var controller = Robolectric.buildActivity(HubActivity.class).setup()) {
            HubActivity activity = controller.get();
            var prefs = activity.getSharedPreferences("streamhub-device", Context.MODE_PRIVATE);
            prefs.edit().putString("deviceId", "A").putString("invitation", "sealed-a")
                    .putString("lastHost", "192.168.9.20").putString("hosts", "192.168.9.20")
                    .putString("bindingRevision", "original").commit();
            var before = new java.util.HashMap<>(prefs.getAll());
            var open = HubActivity.class.getDeclaredMethod("showConnectionAddresses");
            open.setAccessible(true);
            try (var network = org.mockito.Mockito.mockStatic(java.net.NetworkInterface.class)) {
                network.when(java.net.NetworkInterface::getNetworkInterfaces)
                        .thenReturn(java.util.Collections.emptyEnumeration());
                open.invoke(activity);
            }
            AlertDialog addresses = ShadowAlertDialog.getLatestAlertDialog();
            assertEquals("更新地址", addresses.getButton(AlertDialog.BUTTON_NEUTRAL).getText());
            addresses.getButton(AlertDialog.BUTTON_NEUTRAL).performClick();
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
            AlertDialog update = ShadowAlertDialog.getLatestAlertDialog();
            EditText input = findAddress(update.getWindow().getDecorView());
            assertNotNull(input);
            assertEquals("192.168.9.20", input.getText().toString());
            input.setText("https://192.168.9.21");
            update.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            assertTrue(update.isShowing());
            assertNotNull(input.getError());
            assertEquals(before, prefs.getAll());
            input.setText("192.168.9.21");
            update.getButton(AlertDialog.BUTTON_NEGATIVE).performClick();
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
            assertFalse(update.isShowing());
            assertEquals(before, prefs.getAll());
        }
    }

    private EditText findAddress(View root) {
        if (root instanceof EditText && "输入电脑当前显示的 IPv4".contentEquals(((EditText) root).getHint()))
            return (EditText) root;
        if (root instanceof ViewGroup)
            for (int i = 0; i < ((ViewGroup) root).getChildCount(); i++) {
                EditText found = findAddress(((ViewGroup) root).getChildAt(i));
                if (found != null) return found;
            }
        return null;
    }

    @Test public void portraitTabletTopAlignsHomeWithoutAddingFillerCards() throws Exception {
        window(800,1200,1f);
        try(org.robolectric.android.controller.ActivityController<HubActivity> c=Robolectric.buildActivity(HubActivity.class).create()) {
            View root=content(c.get());layout(root,800,1200);
            java.lang.reflect.Field slotField=HubActivity.class.getDeclaredField("pageSlot");slotField.setAccessible(true);
            ScrollView home=(ScrollView)((FrameLayout)slotField.get(c.get())).getChildAt(0);
            View page=((FrameLayout)home.getChildAt(0)).getChildAt(0),viewport=(View)page.getParent();
            assertEquals(720,page.getWidth());assertEquals(0,page.getTop());
            assertEquals(24,page.getPaddingTop());
            assertEquals((viewport.getWidth()-page.getWidth())/2,page.getLeft(),1);
            assertNull(text(root,"使用提示"));assertNull(text(root,"连接历史"));readable(root);
            snapshot(root,"tablet-home-portrait.png");
        }
    }
    @Test public void shortCodeFormScrollsAndDoesNotClipTheSixDigitsOnPhone() throws Exception {
        window(320,640,1.5f);
        try(org.robolectric.android.controller.ActivityController<HubActivity> c=Robolectric.buildActivity(HubActivity.class).create()) {
            java.lang.reflect.Method show=HubActivity.class.getDeclaredMethod("showPage",int.class);show.setAccessible(true);show.invoke(c.get(),1);
            View root=content(c.get());layout(root,320,640);
            EditText code=findCode(root);assertNotNull(code);code.setText("012345");layout(root,320,640);
            assertEquals("012345",code.getText().toString());assertTrue(code.getHeight()>=64);
            View parent=(View)code.getParent();
            assertNotNull(text(root,"核对校验码"));assertNotNull(text(root,"查找附近电脑"));
            assertNull(text(root, "电脑 IPv4"));
            assertTrue(code.getLayout().getLineWidth(0)<=code.getWidth()-code.getCompoundPaddingLeft()-code.getCompoundPaddingRight());
            code.requestFocus();code.requestRectangleOnScreen(new Rect(0,0,code.getWidth(),code.getHeight()),true);
            snapshot(root,"phone-shortcode-font150.png");
            // The create-only host is not a real displayed window. Check the form's viewport,
            // rather than asking WindowManager for visibility on a nonexistent physical screen.
            while(!(parent instanceof ScrollView))parent=(View)parent.getParent();
            ScrollView scroll=(ScrollView)parent;Rect shown=new Rect(0,0,code.getWidth(),code.getHeight());
            scroll.offsetDescendantRectToMyCoords(code,shown);shown.offset(-scroll.getScrollX(),-scroll.getScrollY());
            assertTrue(shown.toString(),shown.top>=0 && shown.bottom<=scroll.getHeight()-scroll.getPaddingBottom());
            String message = "未完成：" + HubLocalBinding.connectionError(
                    new java.net.SocketTimeoutException(), HubLocalBinding.Step.NEARBY).getMessage();
            var progress = HubActivity.class.getDeclaredMethod("showProgress", String.class);
            progress.setAccessible(true);
            progress.invoke(c.get(), message);
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
            layout(root, 320, 640);
            TextView hint = text(root, message);
            assertNotNull(hint);
            readable(hint);
            assertEquals(message.length(), hint.getLayout().getLineEnd(hint.getLineCount() - 1));
            hint.requestRectangleOnScreen(new Rect(0, 0, hint.getWidth(), hint.getHeight()), true);
            snapshot(root, "phone-binding-timeout-font150.png");
        }
    }
    private EditText findCode(View root) {
        if(root instanceof EditText && ((EditText)root).getHint()!=null && ((EditText)root).getHint().toString().contains("六位数字"))return (EditText)root;
        if(root instanceof ViewGroup)for(int i=0;i<((ViewGroup)root).getChildCount();i++) {EditText result=findCode(((ViewGroup)root).getChildAt(i));if(result!=null)return result;}
        return null;
    }
    @Test public void filePageTabsAndHeaderFitACompactLargeTextWindow() throws Exception {
        window(320,640,1.5f);
        try(org.robolectric.android.controller.ActivityController<HubFilesActivity> c=Robolectric.buildActivity(HubFilesActivity.class).setup()) {
            View root=content(c.get());layout(root,320,640);readable(root);
            assertNotNull(text(root,"文件"));java.lang.reflect.Field field=HubFilesActivity.class.getDeclaredField("sendButton");field.setAccessible(true);View send=(View)field.get(c.get());assertNotNull(send);assertTrue(send.isShown());
            assertTrue(send.getWidth()>=48);assertNotNull(send.getContentDescription());
            text(root,"传输任务").performClick();layout(root,320,640);
            assertTrue(send.isShown());assertFalse(send.isEnabled());readable(root);
            snapshot(root,"phone-files-font150.png");
        }
    }
    @Test public void settingsSeparateInputCompatibilityAndHelpWithoutChangingPreferenceActions() throws Exception {
        window(800,1200,1f);
        try(org.robolectric.android.controller.ActivityController<HubActivity> c=Robolectric.buildActivity(HubActivity.class).create()) {
            java.lang.reflect.Method show=HubActivity.class.getDeclaredMethod("showPage",int.class);show.setAccessible(true);show.invoke(c.get(),2);
            View root=content(c.get());layout(root,800,1200);
            View input=(View)text(root,"系统快捷键").getParent().getParent().getParent();
            View help=(View)text(root,"使用手册").getParent().getParent().getParent();
            View compatible=(View)text(root,"音视频与输入高级设置").getParent().getParent().getParent();
            assertNotNull(text((View)input.getParent(),"输入"));assertNotNull(text((View)help.getParent(),"帮助"));assertNotNull(text((View)compatible.getParent(),"高级"));
            assertNull(text(compatible,"系统快捷键"));assertNull(text(compatible,"使用手册"));
            ((View)text(root,"使用手册").getParent().getParent()).performClick();
            AlertDialog dialog=ShadowAlertDialog.getLatestAlertDialog();assertTrue(dialog.isShowing());dialog.dismiss();
            snapshot(root,"tablet-settings-groups.png");
        }
    }
    @Test public void inSessionTabletLimitsDoNotChangeTheRemotePreset() {
        HubMotionClock.start();
        window(320, 640, 1.5f);
        try (var c = Robolectric.buildActivity(Activity.class).setup()) {
            HubStore store = new HubStore(c.get());
            store.put("qualityPreset", "smooth");
            HubStreamPage page = new HubStreamPage(c.get(), () -> {});
            page.setBackgroundColor(HubStreamUi.SURFACE);
            HubQualitySettings.showWirelessTablet(c.get(), page);
            layout(page, 288, 560);
            assertTrue(((android.widget.RadioButton)text(page, "60 FPS · 默认")).isChecked());
            text(page, "90 FPS").performClick();
            assertEquals(90, HubTransportPolicy.wirelessTabletFps(store));
            assertEquals("stable", store.get("tabletQuality", "stable"));
            text(page, "清晰优先（需要更好网络）").performClick();
            assertEquals("clear", store.get("tabletQuality", ""));
            assertEquals("smooth", store.get("qualityPreset", ""));
            HubMotionClock.frames(25);
            readable(page);
            snapshot(page, "tablet-stream-fps.png");
        }
    }

    @Test public void wirelessTabletLimitIsSharedAndOnlySavedOnSelection() throws Exception {
        window(800, 1200, 1f);
        try (var c = Robolectric.buildActivity(HubActivity.class).create()) {
            HubActivity activity = c.get();
            HubStore store = new HubStore(activity);
            store.put("qualityPreset", "smooth");
            var show = HubActivity.class.getDeclaredMethod("showPage", int.class);
            show.setAccessible(true);
            show.invoke(activity, 2);
            View root = content(activity);
            layout(root, 800, 1200);
            View row = (View)text(root, "无线副屏帧率上限").getParent().getParent();
            assertNotNull(text(row,"60 FPS · 默认"));
            row.performClick();
            AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
            assertEquals(2, dialog.getListView().getAdapter().getCount());
            assertEquals(0, dialog.getListView().getCheckedItemPosition());
            dialog.cancel();
            assertEquals("", store.get("tabletWirelessFps", ""));
            row.performClick();
            ShadowAlertDialog.getLatestAlertDialog().getListView().performItemClick(null, 1, 1);
            assertNotNull(text(row, "90 FPS"));
            for (String route : new String[]{"lan", "remote"})
                assertEquals(90, HubTransportPolicy.tabletFpsLimit(new HubStore(activity), route));
            assertEquals("smooth",store.get("qualityPreset",""));
            layout(root, 800, 1200);
            View group = (View) row.getParent();
            readable(group);
            snapshot(group, "tablet-wireless-fps.png");
            row.performClick();
            dialog = ShadowAlertDialog.getLatestAlertDialog();
            assertEquals(1, dialog.getListView().getCheckedItemPosition());
            dialog.getListView().performItemClick(null, 0, 0);
            for (String route : new String[]{"lan", "remote"})
                assertEquals(60, HubTransportPolicy.tabletFpsLimit(store, route));
            assertEquals(90, HubTransportPolicy.tabletFpsLimit(store, "usb"));
            HubQualitySettings.saveWirelessFps(store, 1);
            org.robolectric.util.ReflectionHelpers.<Runnable>getField(activity, "refreshTabletSettings").run();
            assertNotNull(text(row, "90 FPS"));
            row.performClick();
            dialog = ShadowAlertDialog.getLatestAlertDialog();
            assertEquals(1, dialog.getListView().getCheckedItemPosition());
            dialog.dismiss();
        }
    }

    @Test public void settingsChoicesPreserveThemeAudioAndOrientationInCenteredTabletColumn() throws Exception {
        window(1280,800,1f);
        HubTheme.setMode(RuntimeEnvironment.getApplication(),HubTheme.LIGHT);
        try(org.robolectric.android.controller.ActivityController<HubActivity> c=Robolectric.buildActivity(HubActivity.class).create()) {
            HubActivity activity=c.get();java.lang.reflect.Method show=HubActivity.class.getDeclaredMethod("showPage",int.class);show.setAccessible(true);show.invoke(activity,2);
            View root=content(activity);layout(root,1280,800);
            java.lang.reflect.Field slotField=HubActivity.class.getDeclaredField("pageSlot");slotField.setAccessible(true);
            FrameLayout slot=(FrameLayout)slotField.get(activity);ScrollView scroll=(ScrollView)slot.getChildAt(2);
            View page=((FrameLayout)scroll.getChildAt(0)).getChildAt(0);
            assertEquals(720,page.getWidth());assertEquals((scroll.getWidth()-page.getWidth())/2,page.getLeft());
            assertEquals(0,viewsOfType(page,android.widget.Spinner.class));
            ((View)text(root,"平板发起时的方向").getParent().getParent()).performClick();
            AlertDialog dialog=ShadowAlertDialog.getLatestAlertDialog();dialog.getListView().performItemClick(null,2,2);
            java.lang.reflect.Method degrees=HubActivity.class.getDeclaredMethod("selectedOrientation");degrees.setAccessible(true);assertEquals(90,degrees.invoke(activity));
            ((View)text(root,"输出设备").getParent().getParent()).performClick();
            dialog=ShadowAlertDialog.getLatestAlertDialog();dialog.getListView().performItemClick(null,2,2);
            assertEquals("both",androidx.preference.PreferenceManager.getDefaultSharedPreferences(activity).getString("streamhub_audio_output",""));
            ((View)text(root,"主题").getParent().getParent()).performClick();
            dialog=ShadowAlertDialog.getLatestAlertDialog();dialog.getListView().performItemClick(null,HubTheme.DARK,HubTheme.DARK);
            assertEquals(HubTheme.DARK,HubTheme.mode(activity));root=content(activity);layout(root,1280,800);
            java.lang.reflect.Field selected=HubActivity.class.getDeclaredField("selectedOrientationIndex");selected.setAccessible(true);assertEquals(2,selected.getInt(activity));
            assertNotNull(text(root,"设置"));snapshot(root,"tablet-settings-centered-dark.png");
        }finally{HubTheme.setMode(RuntimeEnvironment.getApplication(),HubTheme.SYSTEM);}
    }
    private int viewsOfType(View root,Class<?> type){int count=type.isInstance(root)?1:0;if(root instanceof ViewGroup)for(int i=0;i<((ViewGroup)root).getChildCount();i++)count+=viewsOfType(((ViewGroup)root).getChildAt(i),type);return count;}
    @Test public void settingsAndConnectionStayReadableWithLargePhoneText() {
        window(320,640,1.5f);
        try(org.robolectric.android.controller.ActivityController<HubActivity> c=Robolectric.buildActivity(HubActivity.class).create()) {
            View root=content(c.get());layout(root,320,640);
            for(int page:new int[]{1,2,4}) {
                try{java.lang.reflect.Method show=HubActivity.class.getDeclaredMethod("showPage",int.class);show.setAccessible(true);show.invoke(c.get(),page);}
                catch(Exception error){throw new AssertionError(error);}
                layout(root,320,640);readable(root);
                snapshot(root,"phone-"+(page==1?"connection":page==4?"account":"settings")+"-font150.png");
            }
        }
    }
    @Test public void appearanceFitsPhoneAndBothTabletOrientationsInBothThemes() throws Exception {
        var show = HubActivity.class.getDeclaredMethod("showPage", int.class);
        show.setAccessible(true);
        for (int[] size : new int[][]{{320,640}, {800,1200}, {1280,800}}) {
            for (int theme : new int[]{HubTheme.LIGHT, HubTheme.DARK}) {
                window(size[0], size[1], 1f);
                HubTheme.setMode(RuntimeEnvironment.getApplication(), theme);
                String prefix = "appearance-" + size[0] + "x" + size[1]
                        + (theme == HubTheme.LIGHT ? "-light" : "-dark");
                try (var controller = Robolectric.buildActivity(HubActivity.class).create()) {
                    HubActivity activity = controller.get();
                    show.invoke(activity, 2);
                    View root = content(activity);
                    layout(root, size[0], size[1]);
                    readable(root);
                    assertNotNull(text(root, "主题"));
                    assertNotNull(text(root, "纯净"));
                    assertNull(text(root, "启用背景效果"));
                    Button toggle = button(root, "高级外观（可选）");
                    assertNotNull(toggle);
                    snapshot(root, prefix + "-collapsed.png");
                    toggle.performClick();
                    layout(root, size[0], size[1]);
                    readable(root);
                    assertNotNull(text(root, "启用背景效果"));
                    assertNotNull(text(root, "柔光闪烁"));
                    snapshot(root, prefix + "-expanded.png");
                    toggle.performClick();
                    assertNull(text(root, "启用背景效果"));
                    assertNull(HubTheme.preferences(activity).getString(HubOptics.KEY, null));
                }
            }
        }
    }

    @Test public void landscapeQuickBarPlacementIsSavedFromAppearanceSettings() throws Exception {
        window(800, 1200, 1f);
        var controls = RuntimeEnvironment.getApplication().getSharedPreferences("streamhub_controls", Context.MODE_PRIVATE);
        controls.edit().remove("landscape_quick_bar_position").commit();
        try (var controller = Robolectric.buildActivity(HubActivity.class).create()) {
            HubActivity activity = controller.get();
            var show = HubActivity.class.getDeclaredMethod("showPage", int.class);
            show.setAccessible(true);
            show.invoke(activity, 2);
            View root = content(activity);
            layout(root, 800, 1200);
            TextView title = text(root, "横屏 Dock 位置");
            assertNotNull(title);
            View row = (View) title.getParent().getParent();
            assertEquals("横屏 Dock 位置，左侧", row.getContentDescription());
            row.performClick();
            AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
            assertEquals(3, dialog.getListView().getCount());
            assertEquals("左侧", dialog.getListView().getItemAtPosition(1));
            assertEquals("右侧", dialog.getListView().getItemAtPosition(2));
            dialog.getListView().performItemClick(null, 0, dialog.getListView().getItemIdAtPosition(0));
            assertEquals("bottom", controls.getString("landscape_quick_bar_position", ""));
            assertEquals("横屏 Dock 位置，底部", row.getContentDescription());
            snapshot(root, "tablet-settings-landscape-dock.png");
        } finally {
            controls.edit().remove("landscape_quick_bar_position").commit();
        }
    }

    @Test public void landscapeDockChoiceChangesTheRenderedRailSideAndBottomMode() throws Exception {
        window(1280, 800, 1f);
        var controls = RuntimeEnvironment.getApplication().getSharedPreferences(
                "streamhub_controls", Context.MODE_PRIVATE);
        boolean hadPosition = controls.contains("landscape_quick_bar_position");
        String priorPosition = controls.getString("landscape_quick_bar_position", "left");
        controls.edit().putString("landscape_quick_bar_position", "left").commit();
        try (var controller = Robolectric.buildActivity(HubActivity.class).setup()) {
            HubActivity activity = controller.get();
            var show = HubActivity.class.getDeclaredMethod("showPage", int.class);
            show.setAccessible(true);
            show.invoke(activity, 2);
            layout(content(activity), 1280, 800);
            java.lang.reflect.Field field = HubActivity.class.getDeclaredField("navigation");
            field.setAccessible(true);
            for (int choice : new int[] {2, 1, 0}) {
                View root = content(activity);
                TextView title = text(root, "横屏 Dock 位置");
                ((View) title.getParent().getParent()).performClick();
                AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
                dialog.getListView().performItemClick(null, choice,
                        dialog.getListView().getItemIdAtPosition(choice));
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
                layout(content(activity), 1280, 800);
                HubNavigation navigation = (HubNavigation) field.get(activity);
                View dock = navigation.view.getChildAt(1);
                if (choice == 2) {
                    assertTrue(dock instanceof ScrollView);
                    assertTrue(dock.getLeft() > 1000);
                } else if (choice == 1) {
                    assertTrue(dock instanceof ScrollView);
                    assertTrue(dock.getRight() < 200);
                } else {
                    assertFalse(dock instanceof ScrollView);
                    assertFalse(HubWindowLayout.of(activity).landscapeRail());
                }
            }
        } finally {
            if (hadPosition) controls.edit().putString("landscape_quick_bar_position", priorPosition).commit();
            else controls.edit().remove("landscape_quick_bar_position").commit();
        }
    }

    @Test public void appearanceTextureKeepsLegacyTuningAndAdvancedPanelCollapsed() throws Exception {
        window(360,800,1f);
        HubOptics legacy = new HubOptics(true, 1, true, true, 4, 0x123456, 0xabcdef,
                0x654321, true, .7f, .3f, 5, .1f, .2f, .6f);
        legacy.save(RuntimeEnvironment.getApplication());
        try(org.robolectric.android.controller.ActivityController<HubActivity> c=Robolectric.buildActivity(HubActivity.class).create()) {
            HubActivity activity=c.get();
            var show = HubActivity.class.getDeclaredMethod("showPage", int.class);
            show.setAccessible(true);
            show.invoke(activity, 2);
            View root=content(activity); layout(root,360,800);
            assertEquals(HubOptics.DYNAMIC, HubTheme.optics(activity).material());
            assertNotNull(text(root, "动态"));
            ((View)text(root,"背景质感").getParent().getParent()).performClick();
            AlertDialog dialog=ShadowAlertDialog.getLatestAlertDialog();
            dialog.getListView().performItemClick(null,HubOptics.SOFT,HubOptics.SOFT);
            HubOptics soft=HubTheme.optics(activity);
            assertEquals(HubOptics.SOFT,soft.material());
            assertTrue(soft.enabled); assertFalse(soft.reveal); assertFalse(soft.shimmer);
            assertEquals(2,soft.flow); assertEquals(4,soft.palette);
            assertEquals(0x123456,soft.primary); assertEquals(0xabcdef,soft.secondary);
            assertEquals(.7f,soft.strength,0f); assertEquals(.3f,soft.speed,0f);
            layout(root,360,800);
            Button advanced=button(root,"高级外观（可选）");
            assertNotNull(advanced); snapshot(root,"phone-appearance-soft-collapsed.png");
            advanced.performClick();
            layout(root,360,800);
            assertNotNull(button(root,"配色方案 · 自定义  ▾"));
            snapshot(root,"phone-appearance-soft-advanced.png");
            text(root, "柔光闪烁").performClick();
            assertNotNull(text(root, "动态"));
            ((View)text(root,"背景质感").getParent().getParent()).performClick();
            dialog = ShadowAlertDialog.getLatestAlertDialog();
            assertEquals(HubOptics.DYNAMIC, dialog.getListView().getCheckedItemPosition());
            dialog.getListView().performItemClick(null, HubOptics.CLEAN, HubOptics.CLEAN);
            assertFalse(((HubSwitch)text(root, "启用背景效果")).isChecked());
            assertNotNull(text(root, "纯净"));
            assertEquals(legacy.primary, HubOptics.read(activity).primary);
        }
    }
    @org.robolectric.annotation.Implements(PixelCopy.class)
    public static class FrostCopy {
        static int count;
        static Bitmap sample;
        static PixelCopy.OnPixelCopyFinishedListener callback;

        @org.robolectric.annotation.Implementation
        protected static void request(SurfaceView video, Bitmap bitmap,
                PixelCopy.OnPixelCopyFinishedListener done, android.os.Handler handler) {
            count++;
            sample = bitmap;
            callback = done;
            bitmap.eraseColor(Color.BLACK);
            for (int y = 0; y < bitmap.getHeight(); y++)
                for (int x = bitmap.getWidth() / 2; x < bitmap.getWidth(); x++)
                    bitmap.setPixel(x, y, Color.WHITE);
        }
    }

    @Test @Config(shadows = {FrostCopy.class})
    public void blackPanelSoftensOneFrameAndRejectsIneligibleOrLateCopies() {
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            var resolver = activity.getContentResolver();
            String motion = android.provider.Settings.Global.ANIMATOR_DURATION_SCALE;
            android.provider.Settings.Global.putFloat(resolver, motion, 1);
            FrameLayout root = new FrameLayout(activity);
            activity.setContentView(root);
            SurfaceView video = org.mockito.Mockito.mock(SurfaceView.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
            org.mockito.Mockito.when(video.getHolder().getSurface().isValid()).thenReturn(true);
            org.mockito.Mockito.when(video.isShown()).thenReturn(true);
            org.mockito.Mockito.when(video.getWidth()).thenReturn(320);
            org.mockito.Mockito.when(video.getHeight()).thenReturn(640);
            View panel = new View(activity);
            HubGlass glass = HubGlass.controlPanel(activity);
            panel.setBackground(glass);
            root.addView(panel, new FrameLayout.LayoutParams(320, 640));
            layout(root, 320, 640);
            controller.windowFocusChanged(true);
            java.util.function.Supplier<SurfaceView> source = () -> video;
            HubStreamFrost.register(activity, source);
            FrostCopy.count = 0;
            Runnable sample = () -> HubStreamFrost.sample(activity, panel, null, glass);
            assertFalse(new HubGlass(activity, 16, true).videoFrostAllowed());
            int secure = android.view.WindowManager.LayoutParams.FLAG_SECURE;
            activity.getWindow().addFlags(secure);
            sample.run();
            activity.getWindow().clearFlags(secure);
            android.provider.Settings.Global.putFloat(resolver, motion, 0);
            sample.run();
            android.provider.Settings.Global.putFloat(resolver, motion, 1);
            android.provider.Settings.Secure.putInt(resolver, "high_text_contrast_enabled", 1);
            sample.run();
            android.provider.Settings.Secure.putInt(resolver, "high_text_contrast_enabled", 0);
            controller.windowFocusChanged(false);
            sample.run();
            controller.windowFocusChanged(true);
            assertEquals(0, FrostCopy.count);
            sample.run();
            assertEquals(1, FrostCopy.count);
            assertEquals(96, FrostCopy.sample.getHeight());
            FrostCopy.callback.onPixelCopyFinished(PixelCopy.SUCCESS);
            assertTrue(FrostCopy.sample.isRecycled());
            Bitmap image = Bitmap.createBitmap(320, 640, Bitmap.Config.ARGB_8888);
            panel.draw(new Canvas(image));
            int dark = Color.red(image.getPixel(42, 320));
            int edge = Color.red(image.getPixel(160, 320));
            int bright = Color.red(image.getPixel(274, 320));
            assertTrue(dark < edge && edge < bright && bright < 80);
            assertEquals(1, FrostCopy.count);
            sample.run();
            glass.clearSample();
            FrostCopy.callback.onPixelCopyFinished(PixelCopy.SUCCESS);
            panel.draw(new Canvas(image));
            assertEquals(image.getPixel(42, 320), image.getPixel(274, 320));
            assertTrue(FrostCopy.sample.isRecycled());
            HubStreamFrost.unregister(activity);
            image.recycle();
        }
    }

    private void slide(HubTabStrip strip, int action, float x) {
        long now = android.os.SystemClock.uptimeMillis();
        MotionEvent event = MotionEvent.obtain(now, now, action, x, strip.getHeight() / 2f, 0);
        assertTrue(strip.dispatchTouchEvent(event));
        event.recycle();
    }

    @Test public void railStretchesInTransitAndReversesFromItsVisibleEdges() {
        window(320, 640, 1f);
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity a = controller.get();
            FrameLayout root = new FrameLayout(a);
            a.setContentView(root);
            controller.windowFocusChanged(true);
            RtInputToolbar toolbar = new RtInputToolbar(a, root, new RtInputToolbar.Callbacks() {
                public void showKeyboard() {}
                public void showFullKeyboard() {}
                public void sendText(String text) {}
                public void sendKeys(short[] keys) {}
            });
            layout(root, 320, 640);
            toolbar.show();
            toolbar.refreshLayout();
            layout(root, 320, 640);
            Button first = button(root, "操控"), second = button(root, "快捷");
            HubTabStrip strip = (HubTabStrip) first.getParent();
            second.performClick();
            android.animation.ValueAnimator animator = org.robolectric.util.ReflectionHelpers.getField(strip, "animator");
            animator.setCurrentPlayTime(44);
            float left = org.robolectric.util.ReflectionHelpers.getField(strip, "left");
            float right = org.robolectric.util.ReflectionHelpers.getField(strip, "right");
            assertTrue(left > first.getLeft() && right < second.getRight());
            assertTrue(right - left > first.getWidth() + 8);
            snapshot(strip, "motion-rail-right.png");
            first.performClick();
            assertFalse(animator.isRunning());
            assertEquals(left, org.robolectric.util.ReflectionHelpers.<Float>getField(strip, "left"), .01f);
            assertEquals(right, org.robolectric.util.ReflectionHelpers.<Float>getField(strip, "right"), .01f);
            animator = org.robolectric.util.ReflectionHelpers.getField(strip, "animator");
            animator.setCurrentPlayTime(44);
            snapshot(strip, "motion-rail-reverse.png");
            slide(strip, MotionEvent.ACTION_DOWN, 45);
            slide(strip, MotionEvent.ACTION_MOVE, (second.getLeft() + second.getRight()) / 2f);
            assertFalse(animator.isRunning());
            assertEquals(second.getLeft(), org.robolectric.util.ReflectionHelpers.<Float>getField(strip, "left"), .01f);
            slide(strip, MotionEvent.ACTION_CANCEL, 140);
            android.provider.Settings.Secure.putInt(a.getContentResolver(), "high_text_contrast_enabled", 1);
            second.performClick();
            assertNull(org.robolectric.util.ReflectionHelpers.getField(strip, "animator"));
            assertTrue(second.isSelected());
            toolbar.dispose();
        }
    }

    @Test public void animatedRailSettlesOnTheLastPageAndDiscardsCancelledDrags() {
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            android.provider.Settings.Global.putFloat(activity.getContentResolver(),
                    android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f);
            HubTabStrip strip = new HubTabStrip(activity, HubStreamUi.PRIMARY, true);
            FrameLayout root = new FrameLayout(activity);
            root.addView(strip, new FrameLayout.LayoutParams(320, 48));
            activity.setContentView(root);
            controller.windowFocusChanged(true);
            int[] clicks = {0};
            for (int i = 0; i < 3; i++) {
                View tab = new View(activity);
                tab.setOnClickListener(v -> { clicks[0]++; strip.select(v); });
                strip.addView(tab, new LinearLayout.LayoutParams(i == 2 ? 140 : 90, 48));
            }
            layout(root, 360, 640);
            assertEquals(48, strip.getHeight());
            assertEquals(90, strip.getChildAt(1).getLeft());
            strip.select(strip.getChildAt(0));
            slide(strip, MotionEvent.ACTION_DOWN, 135);
            slide(strip, MotionEvent.ACTION_UP, 135);
            var main = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper());
            main.idleFor(java.time.Duration.ofMillis(36));
            assertEquals(1, clicks[0]);
            slide(strip, MotionEvent.ACTION_DOWN, 135);
            slide(strip, MotionEvent.ACTION_MOVE, 210);
            slide(strip, MotionEvent.ACTION_UP, 210);
            assertEquals(2, clicks[0]);
            slide(strip, MotionEvent.ACTION_DOWN, 240);
            slide(strip, MotionEvent.ACTION_MOVE, 46);
            slide(strip, MotionEvent.ACTION_CANCEL, 46);
            main.idleFor(java.time.Duration.ofMillis(300));
            assertEquals(2, clicks[0]);
            Bitmap image = Bitmap.createBitmap(320, 48, Bitmap.Config.ARGB_8888);
            strip.draw(new Canvas(image));
            assertEquals(HubStreamUi.PRIMARY, image.getPixel(250, 24));
            assertEquals(Color.TRANSPARENT, image.getPixel(45, 24));
            assertEquals(Color.TRANSPARENT, image.getPixel(135, 24));
            image.recycle();
        }
    }

    private void checkRail(View root, String prefix) {
        Button controls = button(root, "操控"), shortcuts = button(root, "快捷"), share = button(root, "协同与画面");
        HubTabStrip rail = (HubTabStrip) controls.getParent();
        Button watch = button(root, "仅观看");
        View disconnect = icon(root, "断开当前电脑连接并返回设备页");
        assertTrue(disconnect.getLeft() - watch.getRight() >= 16);
        assertTrue(rail.getTop() - ((View) watch.getParent()).getBottom() >= 12);
        float from = controls.getX() + controls.getWidth() / 2f;
        float to = share.getX() + share.getWidth() / 2f;
        slide(rail, MotionEvent.ACTION_DOWN, from);
        slide(rail, MotionEvent.ACTION_MOVE, shortcuts.getLeft());
        assertTrue(controls.isSelected());
        snapshot(root, prefix + "sliding.png");
        slide(rail, MotionEvent.ACTION_MOVE, to);
        slide(rail, MotionEvent.ACTION_UP, to);
        assertTrue(share.isSelected());
        assertNotNull(button(root, "发图片"));
        slide(rail, MotionEvent.ACTION_DOWN, to);
        slide(rail, MotionEvent.ACTION_MOVE, from);
        slide(rail, MotionEvent.ACTION_CANCEL, from);
        assertTrue(share.isSelected());
        slide(rail, MotionEvent.ACTION_DOWN, to);
        slide(rail, MotionEvent.ACTION_MOVE, from);
        slide(rail, MotionEvent.ACTION_UP, from);
        assertTrue(controls.isSelected());
        assertNotNull(button(root, "发送剪贴板"));
    }

    @Test public void shortcutEditorFitsPhoneAndTablets() {
        for (int[] size : new int[][]{{320,640}, {640,320}, {800,1200}, {1280,800}}) {
            int w = size[0], h = size[1];
            window(w, h, 1f);
            try (var c = Robolectric.buildActivity(Activity.class).setup()) {
                Activity activity = c.get();
                android.provider.Settings.Global.putFloat(activity.getContentResolver(),
                        android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 0f);
                AlertDialog editor = HubQuickBarEditor.showMenu(activity, true, 0, () -> fail("unexpected save"));
                View list = editor.getWindow().getDecorView();
                renderShortcutDialog(list, w, h, "list");
                assertNotNull(button(list, "复制 · Ctrl+C"));
                for (String label : new String[]{"切换窗口 · Alt+Tab", "窗口列表 · Ctrl+Alt+Tab", "任务管理器 · Ctrl+Shift+Esc"}) {
                    Button row = button(list, label);
                    assertTrue(label, row.getWidth() >= 112 && row.getLineCount() <= 2);
                }
                editor.getButton(AlertDialog.BUTTON_NEUTRAL).performClick();
                AlertDialog add = ShadowAlertDialog.getLatestAlertDialog();
                View form = add.getWindow().getDecorView();
                for (String key : new String[]{"Ctrl", "Shift", "字母", "P"}) button(form, key).performClick();
                renderShortcutDialog(form, w, h, "add");
                assertNotNull(text(form, "Ctrl+Shift+P"));
                for (String label : new String[]{"Ctrl", "Shift", "字母", "P"}) {
                    Button target = button(form, label);
                    assertTrue(label, target.getHeight() >= 48 && target.getWidth() >= 48);
                    assertTrue(label, target.isSelected());
                }
                add.dismiss();
                editor.dismiss();
            }
        }
    }

    private void renderShortcutDialog(View decor, int w, int h, String stage) {
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        decor.measure(View.MeasureSpec.makeMeasureSpec(Math.min(520,w-32),View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h-24,View.MeasureSpec.AT_MOST));
        decor.layout(0,0,decor.getMeasuredWidth(),decor.getMeasuredHeight());
        assertTrue(decor.getHeight() <= h - 24);
        snapshot(decor, "shortcut-" + w + "-" + stage + ".png");
    }

    @Test public void playerMenuAndQuickBarFitPhoneAndTabletsWithAndWithoutIme() {
        for (int[] size : new int[][]{{320,640}, {800,1200}, {1280,800}}) {
            int w = size[0], h = size[1];
            window(w, h, 1f);
            try (var c = Robolectric.buildActivity(Activity.class).setup()) {
                Activity activity = c.get();
                android.provider.Settings.Global.putFloat(activity.getContentResolver(),
                        android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 0f);
                activity.getSharedPreferences("streamhub_controls", android.content.Context.MODE_PRIVATE)
                        .edit().putString("landscape_quick_bar_position", "bottom").commit();
                int[] bottom = {h};
                FrameLayout root = new FrameLayout(activity) {
                    @Override public void getWindowVisibleDisplayFrame(Rect frame) {
                        frame.set(0, 0, w, bottom[0]);
                    }
                };
                activity.setContentView(root);
                c.windowFocusChanged(true);
                RtInputToolbar toolbar = new RtInputToolbar(activity, root, new RtInputToolbar.Callbacks() {
                    boolean gestures, pointer;
                    public void showKeyboard() {}
                    public void showFullKeyboard() {}
                    public void sendText(String text) {}
                    public void sendKeys(short[] keys) {}
                    public boolean remoteDesktop() { return true; }
                    public boolean audioAvailable() { return true; }
                    public boolean pipAvailable() { return true; }
                    public boolean privacyAvailable() { return true; }
                    public boolean gestureMode() { return gestures; }
                    public boolean trackpadMode() { return pointer; }
                    public void setGestureMode() { gestures = true; pointer = false; }
                    public void setTrackpadMode(boolean value) { gestures = false; pointer = value; }
                });
                toolbar.setSessionInfo("书房电脑 · 远程桌面", "");
                String prefix = "phase3-" + w + "-";
                layout(root, w, h);
                toolbar.show();
                toolbar.refreshLayout();
                layout(root, w, h);
                button(root, "手势触控").performClick();
                layout(root, w, h);
                assertTrue(button(root, "手势触控").isSelected());
                assertNull(text(root, "悬浮鼠标"));
                assertNotNull(button(root, "发送剪贴板").getCompoundDrawablesRelative()[0]);
                completeTarget(button(root, "获取剪贴板"), h);
                completeTarget(icon(root, "断开当前电脑连接并返回设备页"), h);
                snapshot(root, prefix + "gesture.png");
                checkRail(root, prefix);
                button(root, "触控板").performClick();
                layout(root, w, h);
                assertTrue(button(root, "触控板").isSelected());
                completeTarget(text(root, "悬浮鼠标"), h);
                snapshot(root, prefix + "trackpad.png");
                for (String tab : new String[]{"快捷", "协同与画面"}) {
                    button(root, tab).performClick();
                    org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
                    layout(root, w, h);
                    assertTrue(button(root, tab).isSelected());
                    if (tab.equals("快捷")) {
                        completeTarget(button(root, "复制 · Ctrl+C"), h);
                        assertNull(text(root, "清除修饰键"));
                        snapshot(root, prefix + "keys.png");
                    } else {
                        for (String label : new String[]{"发图片","上传文件","最近传输","保存到本机"}) {
                            Button action = button(root, label);
                            completeTarget(action, h);
                            assertTrue(action.getCompoundDrawablesRelative()[0] instanceof HubControlGlyph);
                        }
                        snapshot(root, prefix + "share.png");
                    }
                }
                toolbar.collapse();
                layout(root, w, h);
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
                layout(root, w, h);
                snapshot(root, prefix + "quick-before-targets.png");
                completeTarget(button(root, "复制"), h);
                completeTarget(button(root, "粘贴"), h);
                completeTarget(button(root, "键盘"), h);
                completeTarget(button(root, "图片"), h);
                for (String label : new String[]{"键盘", "图片", "复制", "粘贴"}) {
                    Button key = button(root, label);
                    assertEquals(1, key.getLineCount());
                    for (var glyph : key.getCompoundDrawablesRelative()) assertNull(glyph);
                }
                snapshot(root, prefix + "quick.png");
                bottom[0] = h * 3 / 5;
                toolbar.refreshLayout();
                layout(root, w, h);
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
                layout(root, w, h);
                completeTarget(button(root, "收起"), bottom[0]);
                completeTarget(button(root, "图片"), bottom[0]);
                completeTarget(button(root, "文件"), bottom[0]);
                completeTarget(button(root, "保存到本机"), bottom[0]);
                snapshot(root, prefix + "ime.png");
                button(root, "⋯").performClick();
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
                AlertDialog menu = ShadowAlertDialog.getLatestAlertDialog();
                assertTrue(menu.isShowing());
                assertEquals("分组与编辑", menu.getButton(AlertDialog.BUTTON_POSITIVE).getText().toString());
                var list = menu.getListView();
                var expected = java.util.List.of("图片", "文件", "保存到本机", "拍照", "剪贴板", "最近传输");
                assertEquals(expected.size(), list.getCount());
                for (int i = 0; i < list.getCount(); i++) {
                    TextView row = (TextView) list.getAdapter().getView(i, null, list);
                    assertEquals(expected.get(i), row.getText().toString());
                    assertTrue(row.getCompoundDrawablesRelative()[0] instanceof HubControlGlyph);
                }
                snapshot(menu.getWindow().getDecorView(), prefix + "transfer.png");
                menu.dismiss();
                toolbar.dispose();
            }
        }
    }
    @Test public void landscapeKeyboardKeepsCompleteExitAndKeyboardActions() {
        window(800,360,1f);
        try(org.robolectric.android.controller.ActivityController<Activity> c=Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity=c.get();final int[] visibleHeight={360},hidden={0};
            FrameLayout root=new FrameLayout(activity) {
                @Override public void getWindowVisibleDisplayFrame(Rect out){out.set(0,0,getWidth(),visibleHeight[0]);}
            };activity.setContentView(root);
            RtInputToolbar toolbar=new RtInputToolbar(activity,root,new RtInputToolbar.Callbacks(){
                public void showKeyboard(){}public void showFullKeyboard(){}public void sendText(String text){}public void sendKeys(short[] keys){}
                public void hideKeyboard(){hidden[0]++;}
            });
            android.provider.Settings.Global.putFloat(activity.getContentResolver(),
                    android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 0f);
            layout(root,800,360);toolbar.show();layout(root,800,360);
            visibleHeight[0]=248;toolbar.refreshLayout();layout(root,800,360);
            snapshot(root,"phone-controls-landscape-compact.png");
            completeTarget(button(root, "操控"), visibleHeight[0]);
            completeTarget(button(root, "收起键盘"), visibleHeight[0]);
            completeTarget(icon(root, "断开当前电脑连接并返回设备页"), visibleHeight[0]);
            visibleHeight[0]=140;toolbar.refreshLayout();layout(root,800,360);
            completeTarget(button(root, "收起键盘"), visibleHeight[0]);
            completeTarget(icon(root, "断开当前电脑连接并返回设备页"), visibleHeight[0]);
            completeTarget(icon(root, "收起控制面板"), visibleHeight[0]);
            snapshot(root,"phone-controls-landscape-ime.png");
            button(root,"收起键盘").performClick();assertEquals(1,hidden[0]);
            visibleHeight[0]=360;toolbar.refreshLayout();toolbar.show();layout(root,800,360);
            assertNotNull(button(root,"快捷"));assertNotNull(button(root,"键盘"));
            toolbar.dispose();
        }
    }
    @Test public void shortStreamWindowKeepsTabsFooterAndScrollableBodyReachable() {
        window(800,360,1.3f);
        try(org.robolectric.android.controller.ActivityController<Activity> c=Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity=c.get();FrameLayout root=new FrameLayout(activity) {
                @Override public void getWindowVisibleDisplayFrame(Rect out){out.set(0,0,getWidth(),getHeight());}
            };activity.setContentView(root);
            RtInputToolbar toolbar=new RtInputToolbar(activity,root,new RtInputToolbar.Callbacks(){
                public void showKeyboard(){}public void showFullKeyboard(){}public void sendText(String text){}public void sendKeys(short[] keys){}
            });
            android.provider.Settings.Global.putFloat(activity.getContentResolver(),
                    android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 0f);
            layout(root,800,320);toolbar.show();layout(root,800,320);toolbar.refreshLayout();layout(root,800,320);
            for(String name:new String[]{"操控","快捷","协同与画面"}) {
                text(root,name).performClick();layout(root,800,320);
                completeTarget(button(root, "键盘"), 320);
                completeTarget(icon(root, "收起控制面板"), 320);
                completeTarget(icon(root, "断开当前电脑连接并返回设备页"), 320);
                if ("操控".equals(name)) {
                    assertNotNull(button(root, "发送剪贴板"));
                    assertNotNull(button(root, "获取剪贴板"));
                }
            }
            View panel=((ViewGroup)root).getChildAt(0);ScrollView body=null;
            for(int i=0;i<((ViewGroup)panel).getChildCount();i++)if(((ViewGroup)panel).getChildAt(i) instanceof ScrollView)body=(ScrollView)((ViewGroup)panel).getChildAt(i);
            snapshot(root,"phone-controls-landscape.png");
            assertNotNull(body);assertTrue("controls body height: "+body.getHeight(),body.getHeight()>=96);
            toolbar.dispose();
        }
    }
}
