package com.limelight.streamhub;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Bitmap;
import android.graphics.Path;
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
    private boolean controlPanel;
    private boolean veil;
    private int alpha = 255;
    private int generation;
    private Bitmap sample;
    private View sampleTarget, sampleSource;
    private final int[] targetLocation = new int[2], sourceLocation = new int[2];
    private final Rect samplePixels = new Rect();
    private final RectF sampleDestination = new RectF();
    private Shader streamGradient;

    HubGlass(Context context, int radiusDp) { this(context, radiusDp, false); }

    HubGlass veil() { veil = true; return this; }

    static HubGlass controlPanel(Context context) {
        HubGlass glass = new HubGlass(context, 20, true);
        glass.controlPanel = true;
        return glass;
    }

    boolean videoFrostAllowed() {
        return streaming && (controlPanel || HubTheme.optics(context).material() == HubOptics.DYNAMIC)
                && !HubMotion.reduced(context) && !HubAurora.powerSaver(context);
    }

    boolean isStreaming() { return streaming; }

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
        private final boolean rail;
        private final GradientDrawable lens = new GradientDrawable();
        private final GradientDrawable highlight = new GradientDrawable();
        private boolean highContrast;
        private final int[] here = new int[2], there = new int[2];
        private final ViewTreeObserver.OnScrollChangedListener scroll = this::sampleChanged;
        private ViewTreeObserver observer;
        private Frost frost;

        Backdrop(View source, int corner, boolean rail) {
            super(source.getContext());
            this.source = source;
            this.rail = rail;
            radius = HubMotion.dp(getContext(), corner);
            lens.setCornerRadius(radius);
            highlight.setCornerRadius(radius);
            highlight.setColor(android.graphics.Color.TRANSPARENT);
            setMaterial(HubMotion.highContrast(getContext()));
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            setOutlineProvider(new android.view.ViewOutlineProvider() {
                @Override public void getOutline(View view, Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radius);
                }
            });
            setClipToOutline(true);
        }

        private void setMaterial(boolean contrast) {
            Context context = getContext();
            highContrast = contrast;
            boolean dark = HubTheme.isDark(context);
            if (contrast) {
                int solid = HubTheme.surface(context);
                lens.setColors(new int[]{solid, solid});
                lens.setStroke(HubMotion.dp(context, 1), HubTheme.controlBorder(context));
                return;
            }
            lens.setOrientation(GradientDrawable.Orientation.TOP_BOTTOM);
            int frost = dark ? 0xff54749a : 0xffdceafb;
            lens.setColors(new int[]{
                    androidx.core.graphics.ColorUtils.blendARGB(
                            HubTheme.surface(context), frost, dark ? 0.12f : 0.28f),
                    androidx.core.graphics.ColorUtils.blendARGB(
                            HubTheme.background(context), frost, dark ? 0.12f : 0.28f)});
            lens.setStroke(Math.max(1, HubMotion.dp(context, 1)), HubTheme.border(context));
            highlight.setStroke(1, dark ? 0x42ffffff : 0xcaffffff);
        }

        @Override protected void onSizeChanged(int w, int h, int oldW, int oldH) {
            lens.setBounds(0, 0, w, h);
            int inset = HubMotion.dp(getContext(), 1);
            highlight.setBounds(inset, inset, w - inset, h - inset);
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            observer = source.getViewTreeObserver();
            if (!rail && observer.isAlive()) observer.addOnScrollChangedListener(scroll);
            attached.add(this);
        }

        @Override protected void onDetachedFromWindow() {
            if (observer != null && observer.isAlive()) observer.removeOnScrollChangedListener(scroll);
            observer = null;
            attached.remove(this);
            frost = null;
            super.onDetachedFromWindow();
        }

        @Override public void onWindowFocusChanged(boolean focused) {
            super.onWindowFocusChanged(focused);
            invalidate();
        }

        boolean canSample(boolean hardware, boolean focused) {
            return android.os.Build.VERSION.SDK_INT >= 31 && hardware && focused
                    && !HubMotion.highContrast(getContext()) && !HubAurora.videoVisible()
                    && !HubAurora.powerSaver(getContext());
        }

        void sampleChanged() {
            if (isShown() && canSample(isHardwareAccelerated(), hasWindowFocus())) invalidate();
        }
        static void refresh(Context context) {
            for (Backdrop item : attached) if (item.getContext() == context) item.sampleChanged();
        }

        @Override protected void onDraw(Canvas canvas) {
            boolean contrast = HubMotion.highContrast(getContext());
            if (highContrast != contrast) setMaterial(contrast);
            boolean blur = canSample(canvas.isHardwareAccelerated(), hasWindowFocus());
            if (blur) drawSample(canvas);
            // Only the blurred sample may show through. Never reveal sharp text underneath.
            lens.setAlpha(blur ? (HubTheme.optics(getContext()).heavy ? 208 : 148) : 255);
            lens.draw(canvas);
            if (!contrast) highlight.draw(canvas);
        }

        @android.annotation.TargetApi(31)
        private void drawSample(Canvas canvas) {
            if (frost == null) frost = new Frost();
            getLocationOnScreen(here);
            source.getLocationOnScreen(there);
            ViewGroup parent = source.getRootView() instanceof ViewGroup ? (ViewGroup) source.getRootView() : null;
            HubAurora aurora = parent != null ? HubAurora.find(parent) : null;
            frost.draw(canvas, this, rail ? null : source, aurora, here[0], here[1], there[0], there[1]);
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
                if (source != null) {
                    recording.translate(sx - x + radius, sy - y + radius);
                    recording.clipRect(0, 0, source.getWidth(), source.getHeight());
                    source.draw(recording);
                }
            } finally { layer.endRecording(); }
            int saved = output.save();
            output.translate(-radius, -radius);
            output.scale(2f, 2f);
            output.drawRenderNode(layer);
            output.restoreToCount(saved);
        }
    }

    static int mistFill(boolean dark, boolean heavy, boolean veil) {
        int opacity = heavy ? (veil ? 0xf9 : 0xeb) : (veil ? 0xf5 : 0xe0);
        return (opacity << 24) | (dark ? 0x232324 : 0xffffff);
    }

    static Drawable field(Context context) {
        float density = context.getResources().getDisplayMetrics().density;
        GradientDrawable focused = new GradientDrawable();
        focused.setColor(HubTheme.field(context));
        focused.setCornerRadius(HubTheme.CONTROL_RADIUS * density);
        focused.setStroke(Math.max(1, Math.round(2 * density)), HubTheme.focus(context));
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_focused}, focused);
        GradientDrawable normal = new GradientDrawable();
        normal.setColor(HubTheme.field(context));
        normal.setCornerRadius(HubTheme.CONTROL_RADIUS * density);
        normal.setStroke(Math.max(1, Math.round(density)), HubTheme.controlBorder(context));
        states.addState(new int[]{}, normal);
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
                streamGradient = new LinearGradient(bounds.left, bounds.top, bounds.left, bounds.bottom,
                        0xFF202022, HubStreamUi.BACKGROUND, Shader.TileMode.CLAMP);
                return;
            }
            sheen.setShader(new LinearGradient(bounds.left, bounds.top,
                    bounds.left + bounds.width() * 0.54f, bounds.top + bounds.height() * 0.55f,
                    dark ? 0x20DEF5FF : 0x70FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP));
        }
    }

    @Override public void draw(Canvas canvas) {
        HubOptics optics = HubTheme.optics(context);
        boolean highContrast = streaming && HubMotion.highContrast(context);
        edge.setColor(streaming ? (highContrast ? HubStreamUi.TEXT : HubStreamUi.BORDER)
                : HubTheme.border(context));
        edge.setAlpha(streaming ? edge.getAlpha() * alpha / 255 : alpha);
        float rimRadius = Math.max(0, radius - edge.getStrokeWidth() / 2f);
        if (streaming) {
            fill.setShader(highContrast ? null : streamGradient);
            fill.setColor(HubStreamUi.SURFACE);
            fill.setAlpha(alpha);
            canvas.drawRoundRect(face, radius, radius, fill);
            if (sample != null && videoFrostAllowed()) {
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
                    fill.setColor(optics.heavy ? 0xC0101011 : 0xB0101011);
                    fill.setAlpha(fill.getAlpha() * alpha / 255);
                    canvas.drawRoundRect(face, radius, radius, fill);
                }
            }
            canvas.drawRoundRect(rim, rimRadius, rimRadius, edge);
            return;
        }
        boolean flat = !optics.enabled || HubMotion.reduced(context) || HubAurora.powerSaver(context);
        fill.setColor(flat ? HubTheme.surface(context) : mistFill(dark, optics.heavy, veil));
        fill.setAlpha(fill.getAlpha() * alpha / 255);
        canvas.drawRoundRect(face, radius, radius, fill);
        if (!flat)
            canvas.drawRoundRect(face, radius, radius, sheen);
        canvas.drawRoundRect(rim, rimRadius, rimRadius, edge);
    }

    @Override public void getOutline(Outline outline) { outline.setRoundRect(getBounds(), radius); }
    @Override public void setAlpha(int alpha) { this.alpha = alpha; edge.setAlpha(alpha); sheen.setAlpha(alpha); invalidateSelf(); }
    @Override public void setColorFilter(ColorFilter filter) { fill.setColorFilter(filter); edge.setColorFilter(filter); sheen.setColorFilter(filter); invalidateSelf(); }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
