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
    @Test public void motionUsesTheWindowsEaseOutTiming() {
        android.view.animation.Interpolator curve = HubMotion.curve();
        assertEquals(0f, curve.getInterpolation(0f), .001f);
        assertEquals(.875f, curve.getInterpolation(.5f), .01f);
        assertEquals(1f, curve.getInterpolation(1f), .001f);
    }

    @Test public void texturesAreStaticByDefaultAndAccessibilityOverridesMotion() {
        Context context = RuntimeEnvironment.getApplication();
        HubOptics clean = HubTheme.optics(context);
        assertEquals(HubOptics.CLEAN, clean.material());
        assertFalse(clean.enabled || clean.shimmer || clean.reveal);
        HubOptics soft = clean.withMaterial(HubOptics.SOFT);
        assertTrue(soft.fieldIntensity() < soft.intensity);
        assertFalse(HubAurora.shouldAnimate(34,true,true,true,false,false,false,soft.enabled,soft.flow,0));
        HubOptics dynamic = soft.withMaterial(HubOptics.DYNAMIC);
        assertEquals(1, dynamic.flow);
        assertFalse(dynamic.shimmer);
        dynamic.save(context);
        var resolver = context.getContentResolver();
        android.provider.Settings.Global.putFloat(resolver,
                android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 0f);
        assertTrue(HubMotion.reduced(context));
        assertFalse(HubTheme.decorativeMotion(context));
        android.provider.Settings.Global.putFloat(resolver,
                android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f);
        android.provider.Settings.Secure.putInt(resolver, "high_text_contrast_enabled", 1);
        assertTrue(HubMotion.highContrast(context));
        assertFalse(HubTheme.decorativeMotion(context));
        for (int theme : new int[]{HubTheme.LIGHT, HubTheme.DARK}) {
            HubTheme.setMode(context, theme);
            assertEquals(HubTheme.text(context), HubTheme.muted(context));
            assertEquals(HubTheme.controlBorder(context), HubTheme.border(context));
            assertTrue(ColorUtils.calculateContrast(HubTheme.text(context), HubTheme.surface(context)) >= 7);
        }
    }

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
            assertFalse(HubTheme.optics(context).enabled);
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

    @Test public void buttonsKeepRoundedOutlinesAndTonalEdgesWithoutSystemShadows() {
        Context context = RuntimeEnvironment.getApplication();
        for (int theme : new int[]{HubTheme.LIGHT, HubTheme.DARK}) {
            HubTheme.setMode(context, theme);
            for (boolean primary : new boolean[]{false, true}) {
                Button button = new Button(context);
                button.setOutlineProvider(android.view.ViewOutlineProvider.BOUNDS);
                button.setTranslationZ(4f);
                HubButtons.apply(button, primary);
                int normal = primary ? HubTheme.primary(context) : HubTheme.selected(context);
                int pressed = primary ? HubTheme.primaryPressed(context) : HubTheme.pressed(context);
                for (boolean held : new boolean[]{false, true, false}) {
                    button.setPressed(held);
                    Bitmap image = render(button, 120, 48);
                    assertNoSystemShadow(button);
                    android.graphics.Outline outline = new android.graphics.Outline();
                    button.getOutlineProvider().getOutline(button, outline);
                    assertTrue(outline.canClip());
                    assertEquals(HubUiKit.dp(context, HubTheme.CONTROL_RADIUS), outline.getRadius(), .01f);
                    assertEquals(Color.TRANSPARENT, image.getPixel(0, 0));
                    assertEquals(held ? pressed : normal, image.getPixel(60, 24));
                    if (!primary) assertNotEquals(image.getPixel(1, 24), image.getPixel(0, 24));
                    image.recycle();
                }
            }
        }
    }

    @Test public void liftedCardsKeepTheirOutlineAndElevation() {
        Context context = RuntimeEnvironment.getApplication();
        HubTheme.setMode(context, HubTheme.LIGHT);
        LinearLayout card = new LinearLayout(context);
        card.setBackground(new HubGlass(context, HubTheme.CARD_RADIUS));
        HubUiKit.lift(card, 5);
        card.measure(View.MeasureSpec.makeMeasureSpec(180, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(88, View.MeasureSpec.EXACTLY));
        card.layout(0, 0, 180, 88);
        android.graphics.Outline cardOutline = new android.graphics.Outline();
        card.getOutlineProvider().getOutline(card, cardOutline);
        assertTrue(cardOutline.canClip());
        assertEquals(HubUiKit.dp(context, 5), card.getElevation(), .01f);
    }

    @Test public void transparentSettingRowsDoNotCastCardShadows() {
        Context context = RuntimeEnvironment.getApplication();
        LinearLayout row = new LinearLayout(context);
        row.setTranslationZ(4f);
        HubButtons.rowFeedback(row);
        assertNoSystemShadow(row);
        Button action = new Button(context);
        HubButtons.settingAction(action);
        assertNoSystemShadow(action);
    }

    private static void assertNoSystemShadow(View view) {
        assertNull(view.getStateListAnimator());
        assertEquals(0f, view.getElevation(), 0f);
        assertEquals(0f, view.getTranslationZ(), 0f);
    }

    @Test public void dialogsInstallGlassAndStreamFallbackHidesRawVideoBeforeShow() {
        Context context = RuntimeEnvironment.getApplication();
        HubOptics.DEFAULT.withMaterial(HubOptics.SOFT).save(context);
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
            for (int fill : new int[]{HubTheme.background(context), HubTheme.surface(context),
                    HubTheme.field(context), HubTheme.selected(context)}) {
                assertTrue(ColorUtils.calculateContrast(HubTheme.muted(context), fill) >= 4.5);
                assertTrue(ColorUtils.calculateContrast(HubTheme.accent(context), fill) >= 4.5);
            }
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
        HubOptics.DEFAULT.withMaterial(HubOptics.SOFT).save(context);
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

    @Test public void primarySelectedStateHasContrastingInkOnBlue() {
        Context context = RuntimeEnvironment.getApplication();
        for (int theme : new int[]{HubTheme.LIGHT, HubTheme.DARK}) {
            HubTheme.setMode(context, theme);
            Button button = new Button(context); HubButtons.apply(button, true); button.setSelected(true);
            Bitmap image = render(button, 180, 48);
            int selected = image.getPixel(12, 24);
            assertTrue(ColorUtils.calculateContrast(button.getCurrentTextColor(), selected) >= 4.5);
            assertEquals(HubTheme.primaryPressed(context), selected);
            assertEquals(Color.WHITE, button.getCurrentTextColor());
            image.recycle();
        }
    }

    @Test public void heldButtonsUseTheirTonalPressedSurface() {
        Context context = RuntimeEnvironment.getApplication();
        for (int theme : new int[]{HubTheme.LIGHT, HubTheme.DARK}) {
            HubTheme.setMode(context, theme);
            for (boolean primary : new boolean[]{false, true}) {
                Button button = new Button(context);
                HubButtons.apply(button, primary);
                button.setPressed(true);
                Bitmap image = render(button, 180, 48);
                assertEquals(primary ? HubTheme.primaryPressed(context) : HubTheme.pressed(context),
                        image.getPixel(12, 24));
                image.recycle();
            }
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
