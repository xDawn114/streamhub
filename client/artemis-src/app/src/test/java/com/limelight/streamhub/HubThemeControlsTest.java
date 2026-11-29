package com.limelight.streamhub;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import androidx.core.graphics.ColorUtils;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=34, application=android.app.Application.class, qualifiers="mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class HubThemeControlsTest {
    @Test public void appearancePreferencesRestoreCustomColorsAndAnchor() {
        Context context = RuntimeEnvironment.getApplication();
        try {
            assertTrue(HubTheme.optics(context).heavy);
            new HubOptics(false, 0, false, false, 4, 0x123456, 0xabcdef, 0xffffff,
                    false, .31f, .68f, 0, 0, 0).withAnchor(.73f, .19f).save(context);
            HubOptics value = HubOptics.read(context);
            assertFalse(value.enabled);
            assertFalse(value.reveal);
            assertFalse(value.heavy);
            assertFalse(value.shimmer);
            assertEquals(0, value.flow);
            assertEquals(0x123456, value.swatch(0));
            assertEquals(0xabcdef, value.swatch(1));
            assertEquals(0xffffff, value.swatch(2));
            assertEquals(.73f, value.anchorX(), .0001f);
            assertEquals(.19f, value.anchorY(), .0001f);
            assertEquals(.31f, value.strength, .0001f);
            assertEquals(.68f, value.speed, .0001f);
            assertFalse(HubTheme.decorativeMotion(context));
        } finally {
            HubOptics.DEFAULT.save(context);
            assertTrue(HubTheme.optics(context).enabled);
        }
    }

    @Test public void cardsKeepTheirStaggerUntilTheAnimationStarts() {
        Context context = RuntimeEnvironment.getApplication();
        LinearLayout group = new LinearLayout(context);
        for (int i = 0; i < 3; i++) {
            View card = new View(context);
            card.setBackground(new HubGlass(context, 8));
            group.addView(card);
        }
        HubMotion.cardsIn(group);
        for (int i = 0; i < 3; i++) assertEquals(i * 25L, group.getChildAt(i).animate().getStartDelay());
        for (int i = 0; i < 3; i++) group.getChildAt(i).animate().cancel();
    }

    @Test public void dialogsInstallGlassAndStreamFallbackHidesRawVideoBeforeShow() {
        Context context = RuntimeEnvironment.getApplication();
        for (boolean streaming : new boolean[]{false, true}) {
            android.app.AlertDialog dialog = (streaming ? HubStreamUi.dialog(context) : HubStreamUi.hubDialog(context))
                    .setTitle("Preview").create();
            View decor = dialog.getWindow().getDecorView();
            assertTrue(decor.getBackground() instanceof HubGlass);
            Bitmap image = Bitmap.createBitmap(180, 120, Bitmap.Config.ARGB_8888);
            decor.getBackground().setBounds(0, 0, 180, 120);
            decor.getBackground().draw(new Canvas(image));
            int alpha = Color.alpha(image.getPixel(90, 85));
            if (streaming) assertEquals(255, alpha);
            else assertTrue(alpha > 0 && alpha < 255);
            image.recycle();
        }
    }

    @Test public void bothThemesKeepTextAndControlBoundariesReadable() {
        Context context = RuntimeEnvironment.getApplication();
        for (int theme : new int[]{HubTheme.LIGHT, HubTheme.DARK}) {
            HubTheme.setMode(context, theme);
            for (int fill : new int[]{HubTheme.primary(context), HubTheme.primaryHover(context), HubTheme.primaryPressed(context)})
                assertTrue(ColorUtils.calculateContrast(Color.WHITE, fill) >= 4.5);
            for (int fill : new int[]{HubTheme.surface(context), HubTheme.field(context), HubTheme.hover(context), HubTheme.pressed(context)})
                assertTrue(ColorUtils.calculateContrast(HubTheme.controlBorder(context), fill) >= 3);
            for (boolean primary : new boolean[]{true, false}) {
                Button button = new Button(context); HubButtons.apply(button, primary); button.setEnabled(false);
                assertTrue(ColorUtils.calculateContrast(button.getCurrentTextColor(), HubTheme.disabled(context)) >= 3);
                assertEquals(1f, button.getAlpha(), 0f);
                assertTrue(button.getMinimumHeight() >= 48);
            }
        }
    }

    @Test public void saverChangesGlassToAnOpaqueSurface() {
        Context context = RuntimeEnvironment.getApplication();
        android.os.PowerManager power = context.getSystemService(android.os.PowerManager.class);
        HubGlass glass = new HubGlass(context, 16);
        glass.setBounds(0, 0, 180, 120);
        Bitmap image = Bitmap.createBitmap(180, 120, Bitmap.Config.ARGB_8888);
        try {
            org.robolectric.Shadows.shadowOf(power).setIsPowerSaveMode(true);
            glass.draw(new Canvas(image));
            assertEquals(HubTheme.surface(context), image.getPixel(90, 85));

            org.robolectric.Shadows.shadowOf(power).setIsPowerSaveMode(false);
            image.eraseColor(Color.TRANSPARENT);
            glass.draw(new Canvas(image));
            assertTrue(Color.alpha(image.getPixel(90, 85)) < 255);
        } finally {
            org.robolectric.Shadows.shadowOf(power).setIsPowerSaveMode(false);
            image.recycle();
        }
    }

    @Test public void primarySelectedStateKeepsWhiteTextOnBlue() {
        Context context = RuntimeEnvironment.getApplication();
        for (int theme : new int[]{HubTheme.LIGHT, HubTheme.DARK}) {
            HubTheme.setMode(context, theme);
            Button button = new Button(context); HubButtons.apply(button, true); button.setSelected(true);
            Bitmap image = render(button, 180, 48);
            assertEquals(HubTheme.primaryPressed(context), image.getPixel(12, 24));
            assertEquals(Color.WHITE, button.getCurrentTextColor());
            image.recycle();
        }
    }

    @Test public void switchesKeepBothThumbPositionsAndNativeClickBehavior() {
        Context context = RuntimeEnvironment.getApplication();
        for (int theme : new int[]{HubTheme.LIGHT, HubTheme.DARK}) {
            HubTheme.setMode(context, theme);
            HubSwitch toggle = new HubSwitch(context);
            int[] changed = {0};
            toggle.setOnCheckedChangeListener((button, checked) -> changed[0]++);
            assertFalse(toggle.isChecked());
            Bitmap off = render(toggle, 100, 48);
            assertEquals(Color.WHITE, off.getPixel(62, 24));
            toggle.performClick(); assertTrue(toggle.isChecked()); assertEquals(1, changed[0]);
            Bitmap on = render(toggle, 100, 48);
            assertEquals(Color.WHITE, on.getPixel(86, 24));
            assertEquals(HubTheme.primary(context), on.getPixel(62, 24));
            off.recycle(); on.recycle();
        }
    }

    private Bitmap render(View view, int width, int height) {
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
        view.layout(0, 0, width, height);
        Bitmap image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        view.draw(new Canvas(image));
        return image;
    }
}
