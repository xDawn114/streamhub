package com.limelight.streamhub;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.RenderEffect;
import android.graphics.RenderNode;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;

/** Optical edges over the shared atmospheric layer, without per-card background captures. */
final class HubGlass extends Drawable {
    private final Context context;
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint edge = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint sheen = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint samplePaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Path sampleClip = new Path();
    private final RectF face = new RectF();
    private final RectF rim = new RectF();
    private final float radius;
    private final boolean dark;
    private final boolean streaming;
    private boolean veil;
    private int alpha = 255;
    private int generation;
    private Bitmap sample;
    private View sampleTarget, sampleSource;
    private final int[] targetLocation = new int[2], sourceLocation = new int[2];
    private final Rect samplePixels = new Rect();
    private final RectF sampleDestination = new RectF();
    private Shader streamGradient;
    private final Paint streamGlow = new Paint(Paint.ANTI_ALIAS_FLAG);

    HubGlass(Context context, int radiusDp) { this(context, radiusDp, false); }

    HubGlass veil() { veil = true; return this; }

    int clearSample() {
        if (sample != null) { sample = null; sampleTarget = null; sampleSource = null; invalidateSelf(); }
        return ++generation;
    }
    int sampleGeneration() { return generation; }
    void setSample(Bitmap value, View target, View source) {
        sample = value;
        sampleTarget = target;
        sampleSource = source;
        invalidateSelf();
    }

    static boolean sampleRegion(int x, int y, int width, int height, int sourceWidth, int sourceHeight,
                                int bitmapWidth, int bitmapHeight, Rect pixels, RectF destination) {
        if (sourceWidth <= 0 || sourceHeight <= 0) return false;
        int left = Math.max(0, x), top = Math.max(0, y);
        int right = Math.min(sourceWidth, x + width), bottom = Math.min(sourceHeight, y + height);
        if (left >= right || top >= bottom) return false;
        // The capture represents the whole SurfaceView, in a smaller bitmap coordinate space.
        float sx = bitmapWidth / (float) sourceWidth, sy = bitmapHeight / (float) sourceHeight;
        pixels.set((int) Math.floor(left * sx), (int) Math.floor(top * sy),
                Math.min(bitmapWidth, (int) Math.ceil(right * sx)), Math.min(bitmapHeight, (int) Math.ceil(bottom * sy)));
        destination.set(left - x, top - y, right - x, bottom - y);
        return !pixels.isEmpty();
    }

    static final class Backdrop extends View {
        private static final java.util.Set<Backdrop> attached = java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());
        private final View source;
        private final int radius;
        private final boolean popup;
        private final int[] here = new int[2], there = new int[2];
        private final ViewTreeObserver.OnScrollChangedListener scroll = this::sampleChanged;
        private ViewTreeObserver observer;
        private Frost frost;

        Backdrop(View source, int corner, boolean popup) {
            super(source.getContext());
            this.source = source;
            this.popup = popup;
            radius = HubMotion.dp(getContext(), corner);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            setOutlineProvider(new android.view.ViewOutlineProvider() {
                @Override public void getOutline(View view, Outline outline) {
                    outline.setRoundRect(0, 0, getWidth(), getHeight(), radius);
                }
            });
            setClipToOutline(true);
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            observer = source.getViewTreeObserver();
            if (!popup && observer.isAlive()) observer.addOnScrollChangedListener(scroll);
            if (!popup) attached.add(this);
        }

        @Override protected void onDetachedFromWindow() {
            if (observer != null && observer.isAlive()) observer.removeOnScrollChangedListener(scroll);
            observer = null;
            attached.remove(this);
            frost = null;
            super.onDetachedFromWindow();
        }

        void sampleChanged() { if (isShown() && hasWindowFocus() && HubTheme.decorativeMotion(getContext())) invalidate(); }
        static void refresh(Context context) {
            for (Backdrop item : attached) if (item.getContext() == context) item.sampleChanged();
        }

        @Override protected void onDraw(Canvas canvas) {
            if (android.os.Build.VERSION.SDK_INT < 31 || !canvas.isHardwareAccelerated() ||
                    !HubTheme.decorativeMotion(getContext()) || (!popup && !hasWindowFocus()) || getWidth() == 0 || getHeight() == 0) return;
            if (frost == null) frost = new Frost();
            getLocationOnScreen(here);
            source.getLocationOnScreen(there);
            ViewGroup parent = source.getRootView() instanceof ViewGroup ? (ViewGroup) source.getRootView() : null;
            HubAurora aurora = parent != null ? HubAurora.find(parent) : null;
            frost.draw(canvas, this, source, aurora, here[0], here[1], there[0], there[1]);
        }
    }

    @android.annotation.TargetApi(31)
    private static final class Frost {
        private final RenderNode layer = new RenderNode("HubGlassSample");
        private final int[] origin = new int[2];
        private int radius;

        void draw(Canvas output, View target, View source, HubAurora aurora, int x, int y, int sx, int sy) {
            int next = HubMotion.dp(target.getContext(), HubTheme.optics(target.getContext()).heavy ? 36 : 28);
            if (radius != next) {
                radius = next;
                layer.setRenderEffect(RenderEffect.createBlurEffect(radius * .5f, radius * .5f, Shader.TileMode.CLAMP));
            }
            int width = (target.getWidth() + 2 * radius + 1) / 2;
            int height = (target.getHeight() + 2 * radius + 1) / 2;
            layer.setPosition(0, 0, width, height);
            Canvas recording = layer.beginRecording(width, height);
            try {
                recording.drawColor(HubTheme.background(target.getContext()));
                recording.scale(.5f, .5f);
                if (aurora != null) {
                    aurora.getLocationOnScreen(origin);
                    int saved = recording.save();
                    recording.translate(origin[0] - x + radius, origin[1] - y + radius);
                    aurora.draw(recording);
                    recording.restoreToCount(saved);
                }
                recording.translate(sx - x + radius, sy - y + radius);
                recording.clipRect(0, 0, source.getWidth(), source.getHeight());
                source.draw(recording);
            } finally { layer.endRecording(); }
            int saved = output.save();
            output.translate(-radius, -radius);
            output.scale(2f, 2f);
            output.drawRenderNode(layer);
            output.restoreToCount(saved);
        }
    }

    static int mistFill(boolean dark, boolean heavy, boolean veil) {
        return dark ? (heavy ? (veil ? 0xf21b202c : 0xda1b202c) : (veil ? 0xeb202630 : 0xc4202630)) :
                (heavy ? (veil ? 0xf4f7faff : 0xdaf7faff) : (veil ? 0xedf7faff : 0xc4f7faff));
    }

    static Drawable field(Context context) {
        float density = context.getResources().getDisplayMetrics().density;
        GradientDrawable focused = new GradientDrawable();
        focused.setColor(HubTheme.field(context));
        focused.setCornerRadius(8 * density);
        focused.setStroke(Math.max(1, Math.round(2 * density)), HubTheme.focus(context));
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_focused}, focused);
        states.addState(new int[]{}, new HubGlass(context, 8));
        return states;
    }

    HubGlass(Context context, int radiusDp, boolean streaming) {
        this.context = context;
        this.streaming = streaming;
        this.dark = streaming || HubTheme.isDark(context);
        float density = context.getResources().getDisplayMetrics().density;
        radius = radiusDp * density;
        edge.setStyle(Paint.Style.STROKE);
        edge.setStrokeWidth(density);
    }

    @Override protected void onBoundsChange(Rect bounds) {
        face.set(bounds);
        rim.set(face);
        float inset = edge.getStrokeWidth() / 2f;
        rim.inset(inset, inset);
        if (bounds.height() > 0 && bounds.width() > 0) {
            if (streaming) {
                sampleClip.reset();
                sampleClip.addRoundRect(face, radius, radius, Path.Direction.CW);
                streamGradient = new LinearGradient(bounds.left, bounds.top, bounds.right, bounds.bottom,
                        0xff263647, 0xff161e2a, Shader.TileMode.CLAMP);
                HubOptics optics = HubTheme.optics(context);
                int primary = HubStreamUi.opticalTint(optics.primary), secondary = HubStreamUi.opticalTint(optics.secondary);
                int highlight = HubStreamUi.opticalTint(optics.highlight);
                streamGlow.setShader(new RadialGradient(bounds.right - bounds.width() * .12f,
                        bounds.top + bounds.height() * .10f, Math.max(bounds.width(), bounds.height()) * .66f,
                        new int[]{0x20_000000 | secondary, 0x0C_000000 | primary, 0x00_000000 | primary},
                        new float[]{0, .44f, 1}, Shader.TileMode.CLAMP));
                edge.setShader(new LinearGradient(bounds.left, bounds.top, bounds.right, bounds.bottom,
                        new int[]{0xB0_000000 | highlight, 0x76_000000 | secondary, 0x80_000000 | primary}, null, Shader.TileMode.CLAMP));
            } else {
                edge.setShader(new LinearGradient(bounds.left, bounds.top, bounds.right, bounds.bottom,
                        new int[]{dark ? 0xFF8098A9 : 0xFFFFFFFF, dark ? 0xFF46536A : 0xFFBCD9E6,
                                dark ? 0xFF343843 : 0xFFCBD4E2}, null, Shader.TileMode.CLAMP));
            }
            sheen.setShader(new LinearGradient(bounds.left, bounds.top,
                    bounds.left + bounds.width() * 0.54f, bounds.top + bounds.height() * 0.55f,
                    dark ? 0x20DEF5FF : 0x70FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP));
        }
    }

    @Override public void draw(Canvas canvas) {
        HubOptics optics = HubTheme.optics(context);
        boolean flat = HubMotion.reduced(context) || HubAurora.powerSaver(context) || !streaming && !optics.enabled;
        if (streaming) {
            fill.setShader(streamGradient);
            fill.setColor(HubStreamUi.SURFACE);
            fill.setAlpha(alpha);
            canvas.drawRoundRect(face, radius, radius, fill);
            if (sample != null && !flat && optics.enabled) {
                sampleTarget.getLocationOnScreen(targetLocation);
                sampleSource.getLocationOnScreen(sourceLocation);
                int x = targetLocation[0] - sourceLocation[0] + (int) face.left;
                int y = targetLocation[1] - sourceLocation[1] + (int) face.top;
                if (sampleRegion(x, y, (int) face.width(), (int) face.height(), sampleSource.getWidth(),
                        sampleSource.getHeight(), sample.getWidth(), sample.getHeight(), samplePixels, sampleDestination)) {
                    sampleDestination.offset(face.left, face.top);
                    int save = canvas.save();
                    canvas.clipPath(sampleClip);
                    samplePaint.setAlpha(alpha);
                    canvas.drawBitmap(sample, samplePixels, sampleDestination, samplePaint);
                    canvas.restoreToCount(save);
                    fill.setShader(null);
                    fill.setColor(optics.heavy ? 0xc6162332 : 0xc0131e2c);
                    fill.setAlpha(fill.getAlpha() * alpha / 255);
                    canvas.drawRoundRect(face, radius, radius, fill);
                }
            }
            if (!flat && optics.enabled) {
                streamGlow.setAlpha(alpha);
                canvas.drawRoundRect(face, radius, radius, streamGlow);
            }
            float rimRadius = Math.max(0, radius - edge.getStrokeWidth() / 2f);
            canvas.drawRoundRect(rim, rimRadius, rimRadius, edge);
            return;
        }
        fill.setColor(flat ? HubTheme.surface(context) : mistFill(dark, optics.heavy, veil));
        fill.setAlpha(fill.getAlpha() * alpha / 255);
        canvas.drawRoundRect(face, radius, radius, fill);
        if (!flat) {
            canvas.drawRoundRect(face, radius, radius, sheen);
            float rimRadius = Math.max(0, radius - edge.getStrokeWidth() / 2f);
            canvas.drawRoundRect(rim, rimRadius, rimRadius, edge);
        }
    }

    @Override public void getOutline(Outline outline) { outline.setRoundRect(getBounds(), radius); }
    @Override public void setAlpha(int alpha) { this.alpha = alpha; edge.setAlpha(alpha); sheen.setAlpha(alpha); invalidateSelf(); }
    @Override public void setColorFilter(ColorFilter filter) { fill.setColorFilter(filter); edge.setColorFilter(filter); sheen.setColorFilter(filter); invalidateSelf(); }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
