package com.limelight.streamhub;

import android.app.Activity;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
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
    @Test public void streamMenuHasSingleCollapseAndDisconnectAndThreeTabs() {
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
            ViewGroup row = tabStrip(root);
            assertNotNull(row);
            for (String label : new String[]{"操控", "快捷", "协同与画面"}) assertEquals(1, count(row, label, false));
            assertEquals(0, count(row, "收起控制面板", true));
            assertEquals(0, count(root, "旋转屏幕", false));
            var footer = (LinearLayout) describedView(root, "断开当前电脑连接并返回设备页").getParent();
            assertEquals(LinearLayout.HORIZONTAL, footer.getOrientation());
            root.layout(0, 0, 900, 170);
            toolbar.show();
            var header = (View) describedView(root, "收起控制面板").getParent();
            assertEquals(View.VISIBLE, header.getVisibility());
            assertCenteredIcon(root, "收起控制面板");
            assertCenteredIcon(root, "断开当前电脑连接并返回设备页");
        } finally { toolbar.dispose(); activity.finish(); }
    }

    private static void assertCenteredIcon(View root, String description) {
        View icon = describedView(root, description);
        assertTrue(icon instanceof ImageButton);
        ImageButton button = (ImageButton) icon;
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

    private static View describedView(View root, String description) {
        ArrayList<View> matches = new ArrayList<>();
        collectDescribedViews(root, description, matches);
        assertEquals(description, 1, matches.size());
        return matches.get(0);
    }

    private static void collectDescribedViews(View view, String description, ArrayList<View> matches) {
        if (view.getContentDescription() != null && description.contentEquals(view.getContentDescription())) {
            matches.add(view);
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                collectDescribedViews(group.getChildAt(i), description, matches);
            }
        }
    }

    private static HubTabStrip tabStrip(View view) {
        if (view instanceof HubTabStrip) return (HubTabStrip) view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                HubTabStrip strip = tabStrip(group.getChildAt(i));
                if (strip != null) return strip;
            }
        }
        return null;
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
            touch(view, MotionEvent.ACTION_DOWN);
            assertFalse(pressed.getBoolean(edge));
            new HubOptics(true, 1, true, true, 0, 0, 0, 0, false, .4f, .45f, 0, .2f, .2f).save(activity);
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
        HubActivity activity = Robolectric.buildActivity(HubActivity.class).create().get();
        var panel = new android.widget.LinearLayout(activity);
        activity.setContentView(panel);
        try {
            HubOpticsPanel.add(activity, panel);
            Button toggle = (Button)panel.getChildAt(1);
            var details = panel.getChildAt(2);
            assertEquals("高级外观（可选）", toggle.getText().toString());
            assertEquals("已收起", androidx.core.view.ViewCompat.getStateDescription(toggle));
            assertEquals(View.GONE, details.getVisibility());
            toggle.performClick();
            assertEquals(View.VISIBLE, details.getVisibility());
            assertEquals("已展开", androidx.core.view.ViewCompat.getStateDescription(toggle));
            assertTrue(count(details, "闪烁位置 · 中心柔光  ▾", false) == 1);
            toggle.performClick();
            assertEquals(View.GONE, details.getVisibility());
            assertNull(HubTheme.preferences(activity).getString(HubOptics.KEY, null));
        } finally { activity.finish(); }
    }

    @Test public void flowAndFrostOpenInPlaceAndRememberTheSelection() {
        HubActivity activity = Robolectric.buildActivity(HubActivity.class).create().get();
        LinearLayout panel = new LinearLayout(activity);
        activity.setContentView(panel);
        HubOptics.DEFAULT.save(activity);
        try {
            HubOpticsPanel.add(activity, panel);
            panel.getChildAt(1).performClick();
            LinearLayout options = (LinearLayout) panel.getChildAt(2);
            Button flow = (Button) options.getChildAt(1);
            RadioGroup flows = (RadioGroup) options.getChildAt(2);
            Button frost = (Button) options.getChildAt(3);
            RadioGroup frosts = (RadioGroup) options.getChildAt(4);
            assertEquals(View.GONE, flows.getVisibility());
            assertEquals(View.GONE, frosts.getVisibility());
            flow.performClick();
            assertEquals(View.VISIBLE, flows.getVisibility());
            assertEquals(flows.getChildAt(HubOptics.DEFAULT.flow).getId(), flows.getCheckedRadioButtonId());
            frost.performClick();
            assertEquals(View.GONE, flows.getVisibility());
            assertEquals(View.VISIBLE, frosts.getVisibility());
            assertNull(org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog());
            RadioButton heavy = (RadioButton) frosts.getChildAt(1);
            heavy.performClick();
            assertEquals(View.GONE, frosts.getVisibility());
            assertEquals("玻璃磨砂 · 高清晰重磨砂  ▾", frost.getText());
            assertTrue(HubOptics.read(activity).heavy);
            flow.performClick();
            flows.getChildAt(2).performClick();
            assertEquals(View.GONE, flows.getVisibility());
            assertEquals("背景流动 · 静止光场  ▾", flow.getText());
            assertEquals(2, HubOptics.read(activity).flow);
            flow.performClick();
            flow.performClick();
            assertEquals(View.GONE, flows.getVisibility());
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
