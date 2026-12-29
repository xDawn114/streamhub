package com.limelight.streamhub;

import android.content.Context;
import android.provider.Settings;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.Interpolator;
import android.view.animation.PathInterpolator;
import androidx.dynamicanimation.animation.DynamicAnimation;
import androidx.dynamicanimation.animation.SpringAnimation;
import androidx.dynamicanimation.animation.SpringForce;
import java.util.WeakHashMap;

/** Shared motion tokens for hub surfaces; the streamed video surface is excluded. */
final class HubMotion {
    static final long FAST_MS = 130L;
    static final long STANDARD_MS = 140L;
    static final long PAGE_MS = 180L;
    static final long PANEL_MS = 200L;
    private static final WeakHashMap<View, SpringAnimation[]> springs = new WeakHashMap<>();
    private static final WeakHashMap<View, Boolean> panelVisibility = new WeakHashMap<>();
    private static final Interpolator EASE_OUT = new PathInterpolator(0.333f, 1f, 0.667f, 1f);
    private HubMotion() { }

    static boolean reduced(Context context) {
        try {
            float animator = Settings.Global.getFloat(context.getContentResolver(),
                    Settings.Global.ANIMATOR_DURATION_SCALE, 1f);
            float transition = Settings.Global.getFloat(context.getContentResolver(),
                    Settings.Global.TRANSITION_ANIMATION_SCALE, 1f);
            return animator <= 0f || transition <= 0f || highContrast(context);
        } catch (RuntimeException ignored) {
            return highContrast(context);
        }
    }

    static boolean highContrast(Context context) {
        try {
            return Settings.Secure.getInt(context.getContentResolver(), "high_text_contrast_enabled", 0) != 0;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    static Interpolator curve() {
        return EASE_OUT;
    }

    static Interpolator spring() {
        return EASE_OUT;
    }

    static SpringForce force(float end, float stiffness) {
        return new SpringForce(end).setStiffness(stiffness).setDampingRatio(1f);
    }

    static int dp(Context context, int value) {
        return HubUiKit.dp(context, value);
    }

    private static SpringAnimation spring(View view, int index, DynamicAnimation.ViewProperty property,
            float finalValue, float stiffness) {
        SpringAnimation[] active = springs.get(view);
        if (active == null) {
            active = new SpringAnimation[3];
            springs.put(view, active);
        }
        if (active[index] != null) active[index].cancel();
        SpringAnimation next = new SpringAnimation(view, property);
        next.setSpring(force(finalValue, stiffness));
        active[index] = next;
        SpringAnimation[] owner = active;
        next.addEndListener((animation, cancelled, value, velocity) -> {
            if (owner[index] == animation) owner[index] = null;
            if (owner[0] == null && owner[1] == null && owner[2] == null) springs.remove(view, owner);
        });
        springs.put(view, owner);
        return next;
    }

    private static void cancelSprings(View view) {
        SpringAnimation[] active = springs.remove(view);
        if (active != null) for (SpringAnimation animation : active) if (animation != null) animation.cancel();
    }

    private static void springScale(View view, float target) {
        if (reduced(view.getContext()) || !view.isAttachedToWindow()) {
            cancelSprings(view);
            view.setScaleX(1f);
            view.setScaleY(1f);
            return;
        }
        spring(view, 0, DynamicAnimation.SCALE_X, target, 750f).start();
        spring(view, 1, DynamicAnimation.SCALE_Y, target, 750f).start();
    }

    private static void springPressOffset(View view, float target, float stiffness) {
        if (reduced(view.getContext()) || !view.isAttachedToWindow()) {
            view.setTranslationY(0f);
            return;
        }
        spring(view, 2, DynamicAnimation.TRANSLATION_Y, target, stiffness).start();
    }

    static void tapFeedback(View view) {
        view.setOnTouchListener((target, event) -> {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN && target.isEnabled()) {
                springScale(target, 0.975f);
                springPressOffset(target, dp(target.getContext(), 1), 900f);
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                springScale(target, 1f);
                springPressOffset(target, 0f, 620f);
            }
            return false;
        });
    }

    static void selected(View icon) {
        if (reduced(icon.getContext()) || !icon.isShown()) return;
        icon.setScaleX(0.95f);
        icon.setScaleY(0.95f);
        springScale(icon, 1f);
    }

    static void glideSelection(View view, float x, float y, boolean animate) {
        if (!animate || reduced(view.getContext()) || !view.isAttachedToWindow()) {
            cancelSprings(view);
            view.setTranslationX(x);
            view.setTranslationY(y);
            return;
        }
        SpringAnimation horizontal = spring(view, 0, DynamicAnimation.TRANSLATION_X, x, 1050f);
        horizontal.getSpring().setDampingRatio(0.88f);
        horizontal.start();
        SpringAnimation vertical = spring(view, 1, DynamicAnimation.TRANSLATION_Y, y, 1050f);
        vertical.getSpring().setDampingRatio(0.88f);
        vertical.start();
    }

    static void pageIn(Context context, View view, boolean subpage, boolean cardOrigin) {
        view.animate().cancel();
        cancelSprings(view);
        view.setVisibility(View.VISIBLE);
        view.setPivotX(view.getWidth() > 0 ? view.getWidth() / 2f : 0f);
        view.setPivotY(view.getHeight() > 0 ? view.getHeight() / 2f : 0f);
        if (reduced(context)) {
            view.setAlpha(1f);
            view.setTranslationX(0f);
            view.setTranslationY(0f);
            view.setScaleX(1f);
            view.setScaleY(1f);
            return;
        }
        view.setAlpha(0.88f);
        view.setTranslationX(subpage ? dp(context, 16) : 0f);
        view.setTranslationY(subpage ? 0f : dp(context, 8));
        view.setScaleX(cardOrigin ? 0.98f : 1f);
        view.setScaleY(cardOrigin ? 0.98f : 1f);
        view.animate().alpha(1f)
                .setStartDelay(0).setDuration(cardOrigin ? PANEL_MS : subpage ? PAGE_MS : STANDARD_MS)
                .setInterpolator(curve()).start();
        spring(view, 2, subpage ? DynamicAnimation.TRANSLATION_X : DynamicAnimation.TRANSLATION_Y,
                0f, subpage ? 460f : 700f).start();
        if (cardOrigin) springScale(view, 1f);
    }

    static void contentIn(View view, int xDp, int yDp, long delay) {
        view.animate().cancel();
        cancelSprings(view);
        if (reduced(view.getContext())) {
            view.setAlpha(1f); view.setTranslationX(0f); view.setTranslationY(0f);
            return;
        }
        view.setAlpha(0.85f);
        view.setTranslationX(dp(view.getContext(), xDp));
        view.setTranslationY(dp(view.getContext(), yDp));
        view.animate().alpha(1f).translationX(0f).translationY(0f).setStartDelay(delay)
                .setDuration(STANDARD_MS).setInterpolator(curve()).start();
    }

    static void cardsIn(android.view.ViewGroup content) {
        int index = 0;
        for (int i = 0; i < content.getChildCount() && index < 5; i++) {
            View card = content.getChildAt(i);
            if (card.getVisibility() != View.VISIBLE || !(card.getBackground() instanceof HubGlass)) continue;
            contentIn(card, 0, 9, index++ * 25L);
        }
    }

    static void actionRailIn(ViewGroup rail) {
        if (rail == null) return;
        for (int i = 0; i < rail.getChildCount(); i++) {
            View action = rail.getChildAt(i);
            if (action.getVisibility() != View.VISIBLE) continue;
            action.animate().cancel();
            cancelSprings(action);
            if (reduced(action.getContext())) {
                action.setAlpha(1f);
                action.setTranslationY(0f);
                action.setScaleX(1f);
                action.setScaleY(1f);
                continue;
            }
            action.setAlpha(0.86f);
            action.setScaleX(0.985f);
            action.setScaleY(0.985f);
            action.animate().alpha(1f).setStartDelay(i * 34L).setDuration(PANEL_MS)
                    .setInterpolator(curve()).start();
            springScale(action, 1f);
        }
    }

    static void pageOut(View page, boolean forward) {
        page.animate().cancel();
        cancelSprings(page);
        page.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        if (reduced(page.getContext()) || !page.isShown()) {
            hideImmediately(page);
            return;
        }
        page.animate().alpha(0f).translationX(dp(page.getContext(), forward ? -12 : 12))
                .setStartDelay(0).setDuration(FAST_MS).setInterpolator(curve())
                .withEndAction(() -> hideImmediately(page)).start();
    }

    static void panelVisible(Context context, View view, boolean visible, Runnable settled) {
        Boolean before = panelVisibility.put(view, visible);
        if (before != null && before == visible) return;
        view.setImportantForAccessibility(visible ? View.IMPORTANT_FOR_ACCESSIBILITY_AUTO :
                View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        if (!view.isAttachedToWindow()) {
            view.setVisibility(visible ? View.VISIBLE : View.GONE);
            if (settled != null) settled.run();
        } else if (visible) {
            showPanel(context, view);
            if (settled != null) settled.run();
        } else hidePanel(context, view, settled);
    }

    static void showPanelFromEdge(Context context, View view, int direction) {
        view.animate().cancel();
        cancelSprings(view);
        view.setVisibility(View.VISIBLE);
        if (reduced(context)) {
            view.setAlpha(1f);
            view.setTranslationX(0f);
            view.setTranslationY(0f);
            view.setScaleX(1f);
            view.setScaleY(1f);
            return;
        }
        view.setAlpha(.9f);
        view.setTranslationX(dp(context, direction * 18));
        view.setScaleX(.985f);
        view.setScaleY(.985f);
        view.animate().alpha(1f).scaleX(1f).scaleY(1f)
                .setDuration(PANEL_MS).setInterpolator(curve()).start();
        spring(view, 2, DynamicAnimation.TRANSLATION_X, 0f, 520f).start();
        springScale(view, 1f);
    }

    static void showPanel(Context context, View view) {
        view.animate().cancel();
        cancelSprings(view);
        boolean reversing = view.getVisibility() == View.VISIBLE && view.getAlpha() < 1f;
        view.setVisibility(View.VISIBLE);
        if (reduced(context)) {
            view.setAlpha(1f);
            view.setTranslationY(0f);
            view.setScaleX(1f);
            view.setScaleY(1f);
            return;
        }
        if (!reversing) {
            view.setAlpha(0f);
            view.setTranslationY(dp(context, 16));
            view.setScaleX(0.985f);
            view.setScaleY(0.985f);
        }
        view.animate().alpha(1f).setStartDelay(0).setDuration(PANEL_MS).setInterpolator(curve()).start();
        spring(view, 2, DynamicAnimation.TRANSLATION_Y, 0f, 460f).start();
        springScale(view, 1f);
    }

    static void hidePanel(Context context, View view, Runnable after) {
        view.animate().cancel();
        cancelSprings(view);
        if (view.getVisibility() != View.VISIBLE) {
            if (after != null) after.run();
            return;
        }
        if (reduced(context)) {
            view.setVisibility(View.GONE);
            view.setAlpha(1f);
            view.setTranslationY(0f);
            view.setScaleX(1f);
            view.setScaleY(1f);
            if (after != null) after.run();
            return;
        }
        view.animate().alpha(0f).translationY(dp(context, 12)).scaleX(.985f).scaleY(.985f)
                .setInterpolator(curve()).withEndAction(() -> {
                    view.setVisibility(View.GONE);
                    view.setAlpha(1f);
                    view.setTranslationY(0f);
                    view.setScaleX(1f);
                    view.setScaleY(1f);
                    if (after != null) after.run();
                }).start();
    }

    static void hideImmediately(View view) {
        view.animate().cancel();
        cancelSprings(view);
        view.setVisibility(View.GONE);
        view.setAlpha(1f);
        view.setTranslationX(0f);
        view.setTranslationY(0f);
        view.setScaleX(1f);
        view.setScaleY(1f);
        view.setTranslationZ(0f);
    }

    static void popupIn(Context context, View view) {
        view.animate().cancel();
        cancelSprings(view);
        view.setPivotX(view.getWidth() > 0 ? view.getWidth() / 2f : 0f);
        view.setPivotY(0f);
        if (reduced(context)) {
            view.setAlpha(1f);
            view.setScaleX(1f);
            view.setScaleY(1f);
            return;
        }
        view.setAlpha(0f);
        view.setScaleX(0.96f);
        view.setScaleY(0.96f);
        view.animate().alpha(1f).setStartDelay(0).setDuration(PANEL_MS).setInterpolator(curve()).start();
        springScale(view, 1f);
    }
}
