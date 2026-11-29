package com.limelight.streamhub;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.LayerDrawable;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewParent;
import java.lang.ref.WeakReference;
import java.util.WeakHashMap;

final class HubEdge extends Drawable {
    private static final WeakHashMap<View, HubEdge> active = new WeakHashMap<>();
    private static final WeakHashMap<View, WeakReference<HubEdge>> targets = new WeakHashMap<>();
    private final Context context;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint hoverPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint surface = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF bounds = new RectF();
    private final float radius, reach;
    private float x = Float.NaN, y;
    private boolean pressed;
    private float hoverWeight;
    private android.animation.ValueAnimator release;

    private HubEdge(View view, int corner) {
        context = view.getContext();
        radius = HubMotion.dp(context, corner);
        reach = HubMotion.dp(context, 72);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(Math.max(1f, context.getResources().getDisplayMetrics().density * 1.5f));
        hoverPaint.setStyle(Paint.Style.STROKE);
        hoverPaint.setStrokeWidth(paint.getStrokeWidth());
    }

    static void attach(View view, int radius) {
        if (edge(view) != null) return;
        HubEdge edge = new HubEdge(view, radius);
        Drawable foreground = view.getForeground();
        view.setForeground(foreground == null ? edge : new LayerDrawable(new Drawable[]{foreground, edge}));
        targets.put(view, new WeakReference<>(edge));
        view.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View target) { }
            @Override public void onViewDetachedFromWindow(View target) { edge.reset(target); edge.clearHover(); }
        });
    }

    static void hover(View root, float x, float y) {
        Context context = root.getContext();
        boolean allowed = root.hasWindowFocus() && HubTheme.optics(context).reveal && HubTheme.decorativeMotion(context);
        Rect viewport = new Rect(), clip = new Rect();
        Point origin = new Point(), offset = new Point();
        allowed = allowed && root.getGlobalVisibleRect(viewport, origin);
        x += origin.x;
        y += origin.y;
        for (var item : targets.entrySet()) {
            View target = item.getKey();
            if (target == null || !inside(target, root)) continue;
            HubEdge edge = item.getValue().get();
            if (edge == null) continue;
            if (!allowed || !target.isShown() || !target.isEnabled() || target.getAlpha() == 0 ||
                    !target.getGlobalVisibleRect(clip, offset) || !clip.intersect(viewport) ||
                    clip.width() < HubMotion.dp(context, 4) || clip.height() < HubMotion.dp(context, 4)) {
                edge.clearHover();
                continue;
            }
            float weight = proximity(clip.left, clip.top, clip.right, clip.bottom, x, y, edge.reach);
            if (weight == 0) edge.clearHover();
            else edge.hoverAt(x - offset.x, y - offset.y, weight,
                    x >= clip.left && x < clip.right && y >= clip.top && y < clip.bottom);
        }
    }

    private static boolean inside(View target, View root) {
        if (target == root) return true;
        for (ViewParent parent = target.getParent(); parent != null; parent = parent.getParent())
            if (parent == root) return true;
        return false;
    }

    static float proximity(float l, float t, float r, float b, float x, float y, float reach) {
        float dx = Math.max(0, Math.max(l - x, x - r));
        float dy = Math.max(0, Math.max(t - y, y - b));
        return HubAurora.motionEnvelope(Math.max(0, 1 - (float)Math.hypot(dx, dy) / reach));
    }

    private void hoverAt(float x, float y, float weight, boolean hit) {
        hoverWeight = weight;
        hoverPaint.setShader(new RadialGradient(x, y, reach * 1.4f,
                new int[]{0xffdff8ff, 0xf950a9ff, 0x0050a9ff}, new float[]{0, .52f, 1}, Shader.TileMode.CLAMP));
        hoverPaint.setAlpha(Math.round(weight * 255));
        surface.setShader(hit ? new RadialGradient(x, y, reach,
                0x32bcf0ff, 0x00bcf0ff, Shader.TileMode.CLAMP) : null);
        invalidateSelf();
    }

    private void clearHover() {
        if (hoverWeight == 0) return;
        hoverWeight = 0;
        hoverPaint.setShader(null);
        surface.setShader(null);
        invalidateSelf();
    }

    static void leave(View root) {
        for (var item : targets.entrySet()) {
            View target = item.getKey();
            HubEdge edge = item.getValue().get();
            if (edge != null && target != null && inside(target, root)) edge.clearHover();
        }
    }

    private static HubEdge edge(View view) {
        Drawable foreground = view.getForeground();
        if (foreground instanceof HubEdge) return (HubEdge)foreground;
        if (foreground instanceof LayerDrawable) {
            LayerDrawable layers = (LayerDrawable)foreground;
            Drawable last = layers.getDrawable(layers.getNumberOfLayers()-1);
            if (last instanceof HubEdge) return (HubEdge)last;
        }
        return null;
    }

    static void touch(View view, MotionEvent event) {
        HubEdge edge = edge(view);
        if (edge == null) return;
        int action = event.getActionMasked();
        if (edge.allowed(view) && (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE && edge.pressed)) {
            edge.pressed = true;
            edge.place(view, event.getX(), event.getY());
        } else if (releaseAction(action)) edge.release(view);
    }

    static boolean releaseAction(int action) { return action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL; }

    private void release(View view) {
        pressed = false;
        if (!allowed(view) || Float.isNaN(x)) { reset(view); return; }
        stopRelease();
        release = android.animation.ValueAnimator.ofInt(255, 0);
        release.setDuration(HubMotion.STANDARD_MS);
        release.setInterpolator(HubMotion.curve());
        release.addUpdateListener(animation -> {
            if (!allowed(view)) { reset(view); return; }
            paint.setAlpha((int) animation.getAnimatedValue());
            invalidateSelf();
        });
        release.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(android.animation.Animator animation) {
                if (release != animation) return;
                release = null;
                reset(view);
            }
        });
        release.start();
    }

    private void stopRelease() {
        if (release != null) {
            android.animation.ValueAnimator running = release;
            release = null;
            running.cancel();
        }
        paint.setAlpha(255);
    }

    private boolean allowed(View view) {
        return view.isEnabled() && view.isShown() && view.hasWindowFocus() && HubTheme.optics(context).reveal &&
                HubTheme.decorativeMotion(context);
    }

    private void place(View target, float x, float y) {
        if (release == null && this.x == x && this.y == y) return;
        stopRelease();
        active.put(target,this);
        this.x = x; this.y = y;
        paint.setShader(new RadialGradient(x, y, reach, new int[]{0xffebf8ff, 0xd74ba3ff, 0x004ba3ff},
                new float[]{0, .45f, 1}, Shader.TileMode.CLAMP));
        invalidateSelf();
    }

    private void reset(View target) {
        active.remove(target);
        pressed = false;
        stopRelease();
        if (Float.isNaN(x)) return;
        x = Float.NaN;
        paint.setShader(null);
        invalidateSelf();
    }

    static void clear(Context context) {
        for (var target : targets.values()) {
            HubEdge edge = target.get();
            if (edge != null && edge.context == context) edge.clearHover();
        }
        for (View view : active.keySet().toArray(new View[0])) {
            HubEdge edge = active.get(view);
            if (view != null && view.getContext() == context && edge != null) edge.reset(view);
        }
    }

    @Override public void draw(Canvas canvas) {
        if (Float.isNaN(x) && hoverWeight == 0) return;
        bounds.set(getBounds());
        float inset = paint.getStrokeWidth() / 2f;
        bounds.inset(inset, inset);
        if (hoverWeight > 0) {
            if (surface.getShader() != null) canvas.drawRoundRect(bounds, radius, radius, surface);
            canvas.drawRoundRect(bounds, radius, radius, hoverPaint);
        }
        if (!Float.isNaN(x)) canvas.drawRoundRect(bounds, radius, radius, paint);
    }
    @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
    @Override public void setColorFilter(ColorFilter filter) { paint.setColorFilter(filter); }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
