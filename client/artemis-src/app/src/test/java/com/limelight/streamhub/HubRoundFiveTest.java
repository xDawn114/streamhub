package com.limelight.streamhub;

import android.app.Activity;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import java.util.ArrayList;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE, application = android.app.Application.class)
public class HubRoundFiveTest {
    @Test public void streamMenuHasSingleCollapseAndDisconnectAndThreeTabs() throws Exception {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        FrameLayout root = new FrameLayout(activity);
        activity.setContentView(root);
        RtInputToolbar toolbar = new RtInputToolbar(activity, root, new RtInputToolbar.Callbacks() {
            public void showKeyboard() { }
            public void showFullKeyboard() { }
            public void sendText(String value) { }
            public void sendKeys(short[] keys) { }
        });
        try {
            assertEquals(1, count(root, "断开当前电脑连接并返回设备页", true));
            assertEquals(0, count(root, "退出", false));
            assertEquals(1, count(root, "收起控制面板", true));
            var tabs = RtInputToolbar.class.getDeclaredField("tabRow");
            tabs.setAccessible(true);
            ViewGroup row = (ViewGroup) tabs.get(toolbar);
            for (String label : new String[]{"快捷键", "输入", "画面"}) assertEquals(1, count(row, label, false));
            assertEquals(0, count(row, "收起控制面板", true));
            assertEquals(0, count(root, "旋转屏幕", false));
            var footer = RtInputToolbar.class.getDeclaredField("footer");
            footer.setAccessible(true);
            assertEquals(android.widget.LinearLayout.HORIZONTAL, ((android.widget.LinearLayout)footer.get(toolbar)).getOrientation());
            root.layout(0, 0, 900, 170);
            toolbar.show();
            var header = RtInputToolbar.class.getDeclaredField("handleArea");
            header.setAccessible(true);
            assertEquals(View.VISIBLE, ((View)header.get(toolbar)).getVisibility());
            assertCenteredIcon(root, "收起控制面板");
            assertCenteredIcon(root, "断开当前电脑连接并返回设备页");
        } finally { toolbar.dispose(); activity.finish(); }
    }

    private static void assertCenteredIcon(View root, String description) {
        ArrayList<View> matches = new ArrayList<>();
        root.findViewsWithText(matches, description, View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION);
        assertEquals(1, matches.size());
        assertTrue(matches.get(0) instanceof ImageButton);
        ImageButton button = (ImageButton) matches.get(0);
        int size = Math.round(48 * button.getResources().getDisplayMetrics().density);
        int exactSize = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY);
        button.measure(exactSize, exactSize);
        button.layout(0, 0, size, size);
        RectF glyphBounds = new RectF(button.getDrawable().getBounds());
        assertFalse(glyphBounds.isEmpty());
        button.getImageMatrix().mapRect(glyphBounds);
        assertEquals(size / 2f, glyphBounds.centerX() + button.getPaddingLeft(), .5f);
        assertEquals(size / 2f, glyphBounds.centerY() + button.getPaddingTop(), .5f);
    }

    @Test public void liftingOrCancellingResetsPressedState() throws Exception {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        Button view = new Button(activity) { @Override public boolean hasWindowFocus() { return true; } };
        activity.setContentView(view);
        HubEdge.attach(view, 8);
        var pressed = HubEdge.class.getDeclaredField("pressed");
        pressed.setAccessible(true);
        HubEdge edge = (HubEdge) view.getForeground();
        try {
            for (int action : new int[]{MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL}) {
                touch(view, MotionEvent.ACTION_DOWN);
                assertTrue(pressed.getBoolean(edge));
                touch(view, action);
                assertFalse(pressed.getBoolean(edge));
            }
        } finally { HubEdge.clear(activity); activity.finish(); }
    }

    @Test public void replacingOneSwatchPreservesOtherColorsAndMotionPolicy() {
        HubOptics original = HubOptics.DEFAULT;
        HubOptics custom = HubOpticsPanel.withSwatch(original, 1, 0x123456);
        assertEquals(4, custom.palette);
        assertEquals(original.swatch(0), custom.swatch(0));
        assertEquals(0x123456, custom.swatch(1));
        assertEquals(original.swatch(2), custom.swatch(2));
        assertFalse(HubAurora.shouldAnimate(33, true, true, true, false, false, true, custom.enabled, 0, 0));
    }

    @Test public void customSelectionInheritsEachPresetAndIntensityDefaultsForOldPreferences() {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        try {
            for (int palette = 0; palette < 4; palette++) {
                HubOptics preset = HubOptics.DEFAULT.selectPalette(palette);
                HubOptics custom = preset.selectPalette(4);
                for (int i = 0; i < 3; i++) assertEquals(preset.swatch(i), custom.swatch(i));
            }
            HubTheme.preferences(activity).edit().putString(HubOptics.KEY,
                    "[true,1,true,true,0,0,0,0,true,0.7,0.3,5,0.1,0.2]").apply();
            HubOptics old = HubOptics.read(activity);
            assertEquals(.78f, old.intensity, 0f);
            assertEquals(.7f, old.strength, 0f);
            old.withAnchor(.3f, .5f).save(activity);
            assertEquals(.78f, HubOptics.read(activity).intensity, 0f);
        } finally { activity.finish(); }
    }

    @Test public void appearanceTuningStartsCollapsedAndRequiresExplicitToggle() {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        var panel = new android.widget.LinearLayout(activity);
        activity.setContentView(panel);
        try {
            HubOpticsPanel.add(activity, panel);
            var options = (ViewGroup)panel.getChildAt(1);
            var toggle = (HubSwitch)options.getChildAt(options.getChildCount() - 2);
            var details = options.getChildAt(options.getChildCount() - 1);
            assertEquals("调整极光配色与闪烁", toggle.getText().toString());
            assertFalse(toggle.isChecked());
            assertEquals(View.GONE, details.getVisibility());
            toggle.performClick();
            assertEquals(View.VISIBLE, details.getVisibility());
            assertTrue(count(details, "闪烁位置 · 中心柔光  ▾", false) == 1);
            toggle.performClick();
            assertEquals(View.GONE, details.getVisibility());
            assertNull(HubTheme.preferences(activity).getString(HubOptics.KEY, null));
        } finally { activity.finish(); }
    }

    private static void touch(View view, int action) {
        MotionEvent event = MotionEvent.obtain(0, 0, action, 5, 5, 0);
        try { HubEdge.touch(view, event); } finally { event.recycle(); }
    }

    private static int count(View view, String label, boolean description) {
        int total = 0;
        if (description || view instanceof Button) {
            CharSequence value = description ? view.getContentDescription() : ((Button)view).getText();
            if (value != null && label.contentEquals(value)) total++;
        }
        if (view instanceof ViewGroup) {
            ViewGroup children = (ViewGroup) view;
            for (int i = 0; i < children.getChildCount(); i++) total += count(children.getChildAt(i), label, description);
        }
        return total;
    }
}
