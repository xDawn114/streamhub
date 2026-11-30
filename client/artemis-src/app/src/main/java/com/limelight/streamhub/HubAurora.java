package com.limelight.streamhub;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.ContentObserver;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RenderNode;
import android.graphics.RenderEffect;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.View;
import android.view.ViewGroup;
import android.view.MotionEvent;
import android.widget.FrameLayout;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;

/** Management surfaces only. The streaming activity never owns an aurora renderer. */
public final class HubAurora extends View {
    private static final Set<HubAurora> attached = Collections.newSetFromMap(new WeakHashMap<>());
    private static final Set<Activity> videoWindows = Collections.newSetFromMap(new WeakHashMap<>());
    private static long totalRenderedSteps, videoStartSteps;
    private final StaticField fallback = new StaticField();
    private final int basis;
    private final boolean dark;
    private HubOptics optics = HubOptics.DEFAULT;
    private float breath;
    private static final long IDLE_MS = 2800;
    private static final long POINTER_MS = 520;
    private static final long FRAME_NS = 16_666_666L;
    private long lastActivity = SystemClock.uptimeMillis();
    private long lastFrame;
    private long lastPointer = -POINTER_MS;
    private float targetX, targetY, lightX, lightY, lightOpacity;
    private final android.view.Choreographer.FrameCallback frame = this::advance;
    private void advance(long now) {
        if (!running) return;
        long time = SystemClock.uptimeMillis();
        long idle = time - lastActivity;
        float glow = optics.reveal ? pointerOpacity(time - lastPointer) : 0;
        boolean fieldMoving = optics.flow == 0 || optics.flow == 1 && idle < IDLE_MS;
        if (!fieldMoving && glow == 0 && lightOpacity == 0) { updateFrames(); return; }
        long interval = optics.flow == 0 ? FRAME_NS * 2 : FRAME_NS;
        if (lastFrame == 0 || now - lastFrame >= interval - 500_000L) {
            float elapsed = lastFrame == 0 ? 0f : Math.min(0.05f, (now - lastFrame) / 1e9f);
            float remaining = optics.flow == 0 ? 1f : fieldMoving ? 1f - (float) idle / IDLE_MS : 0f;
            float travel = elapsed * motionEnvelope(remaining);
            phase = (phase + travel * phaseRate(optics.speed)) % 6.2831855f;
            breath = (breath + travel * (0.5f + optics.speed * 2f)) % 6.2831855f;
            float blend = 1f - (float) Math.exp(-elapsed * 23f);
            lightX += (targetX - lightX) * blend;
            lightY += (targetY - lightY) * blend;
            lightOpacity = glow;
            lastFrame = now;
            renderedSteps++;
            totalRenderedSteps++;
            invalidate();
            if (optics.flow == 0 || (renderedSteps & 1) == 0) HubGlass.Backdrop.refresh(getContext());
        }
        android.view.Choreographer.getInstance().postFrameCallback(frame);
    }
    private boolean watching;
    private final android.content.SharedPreferences.OnSharedPreferenceChangeListener opticsChanged = (prefs, key) -> {
        if (HubOptics.KEY.equals(key)) { lastActivity = SystemClock.uptimeMillis(); refreshAppearance(); }
    };
    private boolean running;
    private boolean reduced;
    private boolean powerSaver;
    private boolean visible;
    private float phase;
    private long renderedSteps;
    private Api33 shader;
    private final ContentObserver preferences = new ContentObserver(new Handler(Looper.getMainLooper())) {
        @Override public void onChange(boolean selfChange) {
            refreshAppearance();
        }
    };
    private final BroadcastReceiver power = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) { refreshAppearance(); }
    };

    private void refreshAppearance() {
        updateFrames();
        invalidate();
        invalidateGlass(getRootView());
    }

    private static void invalidateGlass(View view) {
        if (view instanceof HubGlass.Backdrop) view.invalidate();
        if (view.getBackground() != null || view.getForeground() != null) view.invalidate();
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) invalidateGlass(group.getChildAt(i));
        }
    }

    static HubAurora find(View view) {
        if (view instanceof HubAurora) return (HubAurora) view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                HubAurora found = find(group.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    static boolean powerSaver(Context context) {
        PowerManager manager = context.getSystemService(PowerManager.class);
        return manager != null && manager.isPowerSaveMode();
    }

    /** Called on the UI thread; video in picture-in-picture still owns the render budget. */
    public static void setVideoVisible(Activity activity, boolean visible) {
        boolean wasVisible = videoVisible();
        if (visible ? !videoWindows.add(activity) : !videoWindows.remove(activity)) return;
        for (HubAurora backdrop : attached) backdrop.refreshAppearance();
        if (wasVisible != videoVisible()) {
            if (visible) videoStartSteps = totalRenderedSteps;
            android.util.Log.i("HubAurora", "video=" + visible + " renderedSteps=" + totalRenderedSteps +
                    " videoDelta=" + (totalRenderedSteps - videoStartSteps));
        }
    }

    static boolean videoVisible() { return !videoWindows.isEmpty(); }

    static void noteInteraction(Activity activity) {
        for (HubAurora backdrop : attached) {
            if (backdrop.getContext() != activity) continue;
            backdrop.lastActivity = SystemClock.uptimeMillis();
            if (!backdrop.running) backdrop.updateFrames();
        }
    }

    static FrameLayout wrap(Context context, View content) {
        FrameLayout root = root(context);
        root.addView(content, new FrameLayout.LayoutParams(-1, -1));
        return root;
    }

    static FrameLayout root(Context context) { return new PointerRoot(context); }

    private static final class PointerRoot extends FrameLayout {
        private final HubAurora aurora;
        private float hoverX, hoverY;
        private boolean hovering;
        private final android.view.ViewTreeObserver.OnScrollChangedListener scroll = () -> {
            if (hovering) HubEdge.hover(this, hoverX, hoverY);
        };
        PointerRoot(Context context) {
            super(context);
            aurora = new HubAurora(context);
            addView(aurora, new FrameLayout.LayoutParams(-1, -1));
        }
        @Override public boolean dispatchTouchEvent(MotionEvent event) {
            observe(event);
            return super.dispatchTouchEvent(event);
        }
        @Override public boolean dispatchHoverEvent(MotionEvent event) {
            observe(event);
            if (event.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE) {
                hovering = event.getActionMasked() != MotionEvent.ACTION_HOVER_EXIT;
                if (hovering) {
                    hoverX = event.getX(); hoverY = event.getY();
                    HubEdge.hover(this, hoverX, hoverY);
                } else HubEdge.leave(this);
            }
            return super.dispatchHoverEvent(event);
        }
        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            getViewTreeObserver().addOnScrollChangedListener(scroll);
        }
        @Override protected void onDetachedFromWindow() {
            getViewTreeObserver().removeOnScrollChangedListener(scroll);
            hovering = false;
            HubEdge.leave(this);
            super.onDetachedFromWindow();
        }
        @Override public void onWindowFocusChanged(boolean focused) {
            super.onWindowFocusChanged(focused);
            if (!focused) { hovering = false; HubEdge.leave(this); }
        }
        private void observe(MotionEvent event) {
            boolean mouse = event.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE;
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                case MotionEvent.ACTION_MOVE:
                case MotionEvent.ACTION_HOVER_ENTER:
                case MotionEvent.ACTION_HOVER_MOVE:
                    if (mouse) aurora.pointAt(event.getX(), event.getY());
                    else if (event.getActionMasked() == MotionEvent.ACTION_DOWN || event.getActionMasked() == MotionEvent.ACTION_MOVE)
                        aurora.interact();
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                case MotionEvent.ACTION_HOVER_EXIT:
                    if (mouse) aurora.releasePointer();
                    break;
                default: break;
            }
        }
    }

    static float pointerOpacity(long age) {
        float remaining = Math.max(0, 1f - Math.max(0, age) / (float) POINTER_MS);
        return motionEnvelope(remaining);
    }

    static float motionEnvelope(float t) { return t * t * (3f - 2f * t); }
    static float phaseRate(float speed) { return .30f + 1.30f * speed; }

    private void interact() {
        if (optics.flow != 1) return;
        lastActivity = SystemClock.uptimeMillis();
        if (!running) updateFrames();
    }

    private void pointAt(float x, float y) {
        interact();
        if (!optics.reveal || !hasWindowFocus() || !visible || powerSaver || reduced ||
                videoVisible() || !optics.enabled || Build.VERSION.SDK_INT < 33 || !isHardwareAccelerated() ||
                getWidth() == 0 || getHeight() == 0) return;
        targetX = HubOptics.unit(x / getWidth());
        targetY = HubOptics.unit(y / getHeight());
        if (lightOpacity == 0) { lightX = targetX; lightY = targetY; }
        lastPointer = lastActivity = SystemClock.uptimeMillis();
        if (!running) updateFrames();
    }

    private void releasePointer() {
        lastPointer = Math.min(lastPointer, SystemClock.uptimeMillis() - POINTER_MS / 3);
    }

    private HubAurora(Context context) {
        super(context);
        dark = HubTheme.isDark(context);
        basis = HubTheme.background(context);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        HubStreamUi.keepColors(this);
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        Context context = getContext();
        HubTheme.preferences(context).registerOnSharedPreferenceChangeListener(opticsChanged);
        context.registerReceiver(power, new IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED));
        context.getContentResolver().registerContentObserver(Settings.Global.getUriFor(
                Settings.Global.ANIMATOR_DURATION_SCALE), false, preferences);
        context.getContentResolver().registerContentObserver(Settings.Global.getUriFor(
                Settings.Global.TRANSITION_ANIMATION_SCALE), false, preferences);
        context.getContentResolver().registerContentObserver(Settings.Secure.getUriFor(
                "high_text_contrast_enabled"), false, preferences);
        watching = true;
        attached.add(this);
        lastActivity = SystemClock.uptimeMillis();
        updateFrames();
    }

    @Override protected void onDetachedFromWindow() {
        if (watching) {
            watching = false;
            attached.remove(this);
            getContext().unregisterReceiver(power);
            getContext().getContentResolver().unregisterContentObserver(preferences);
            HubTheme.preferences(getContext()).unregisterOnSharedPreferenceChangeListener(opticsChanged);
        }
        updateFrames();
        super.onDetachedFromWindow();
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused) lastActivity = SystemClock.uptimeMillis();
        updateFrames();
        if (!focused) HubEdge.clear(getContext());
    }

    @Override public void onVisibilityAggregated(boolean visible) {
        super.onVisibilityAggregated(visible);
        this.visible = visible;
        updateFrames();
        if (!visible) HubEdge.clear(getContext());
    }

    private void updateFrames() {
        android.view.Choreographer choreographer = android.view.Choreographer.getInstance();
        choreographer.removeFrameCallback(frame);
        powerSaver = powerSaver(getContext());
        reduced = HubMotion.reduced(getContext());
        HubOptics next = HubTheme.optics(getContext());
        if (next != optics) {
            optics = next;
            if (shader != null) shader.configure(basis, dark, optics);
        }
        if (!optics.enabled || !optics.reveal || powerSaver || reduced || videoVisible()) HubEdge.clear(getContext());
        boolean wasRunning = running;
        long now = SystemClock.uptimeMillis();
        boolean pointerActive = optics.reveal && pointerOpacity(now - lastPointer) > 0;
        running = shouldAnimate(Build.VERSION.SDK_INT, isHardwareAccelerated(),
                watching && visible && getWindowVisibility() == VISIBLE,
                hasWindowFocus(), powerSaver, reduced, videoVisible(), optics.enabled, optics.flow,
                now - lastActivity, pointerActive);
        if ((!running || !optics.reveal) && lastPointer >= 0) {
            lastPointer = -POINTER_MS;
            if (lightOpacity > 0) {
                lightOpacity = 0;
                invalidate();
                HubGlass.Backdrop.refresh(getContext());
            }
        }
        if (wasRunning != running) {
            android.util.Log.d("HubAurora", (running ? "resumed" : "paused") + " ticks=" + renderedSteps +
                    " video=" + !videoWindows.isEmpty());
        }
        lastFrame = 0;
        if (running) choreographer.postFrameCallback(frame);
    }

    static boolean shouldAnimate(int sdk, boolean accelerated, boolean visible, boolean focused,
            boolean powerSaver, boolean reduced, boolean videoVisible) {
        return shouldAnimate(sdk, accelerated, visible, focused, powerSaver, reduced, videoVisible, true, 1, 0);
    }

    static boolean shouldAnimate(int sdk, boolean accelerated, boolean visible, boolean focused,
            boolean powerSaver, boolean reduced, boolean videoVisible, boolean enabled, int flow, long idle) {
        return shouldAnimate(sdk, accelerated, visible, focused, powerSaver, reduced, videoVisible, enabled, flow, idle, false);
    }

    static boolean shouldAnimate(int sdk, boolean accelerated, boolean visible, boolean focused,
            boolean powerSaver, boolean reduced, boolean videoVisible, boolean enabled, int flow, long idle, boolean pointerActive) {
        return enabled && (pointerActive || flow == 0 || flow == 1 && idle < IDLE_MS) && sdk >= 33 && accelerated && visible && focused &&
                !powerSaver && !reduced && !videoVisible;
    }

    @Override protected void onDraw(Canvas canvas) {
        if (reduced || powerSaver || !optics.enabled) {
            canvas.drawColor(HubTheme.background(getContext()));
            return;
        }
        if (Build.VERSION.SDK_INT >= 33 && canvas.isHardwareAccelerated()) {
            if (shader == null) { shader = new Api33(); shader.configure(basis, dark, optics); }
            shader.draw(canvas, getWidth(), getHeight(), phase, breath, lightX, lightY, lightOpacity);
        } else {
            fallback.draw(canvas, getWidth(), getHeight(), basis, dark, optics);
        }
    }

    // Coordinates use the desktop's 320x180 reference field, not physical screen size.
    static final class Tracks {
        final float[][] shape = {new float[4], new float[4], new float[4]};
        final float[] angle = new float[3], gain = new float[3];
        void at(float p, boolean dark, float intensity) {
            set(0, 109 + 60*s(p,.35) + 13*s(2*p,1.6), 121 + 27*s(p,1.1), 192 + 23*s(p,.4), 103 + 12*s(2*p,2),
                    -16 + 14*s(p,.9), intensity * (dark ? .96f : .70f) * (.85f + .15f*s(p,.6)));
            set(1, 223 + 54*s(p,2.8) + 14*s(2*p,.2), 67 + 31*s(p,2.1), 178 + 27*s(p,3), 103 + 13*s(2*p,4),
                    18 + 17*s(p,2.2), intensity * (dark ? .88f : .61f) * (.84f + .16f*s(p,2.65)));
            set(2, 225 + 67*s(p,4.4), 139 + 22*s(p,5.3) + 11*s(2*p,.2), 180 + 20*s(p,5), 102 + 12*s(2*p,3.5),
                    -9 + 21*s(p,4.2), intensity * (dark ? .92f : .63f) * (.85f + .15f*s(p,4.7)));
        }
        private static float s(float phase, double offset) { return (float)Math.sin(phase + offset); }
        private void set(int i, float x, float y, float rx, float ry, float degrees, float opacity) {
            float[] t = shape[i];
            t[0] = x; t[1] = y; t[2] = rx; t[3] = ry;
            angle[i] = degrees; gain[i] = opacity;
        }
    }

    static final class StaticField {
        private static final float[] STOPS = {0, .22f, .42f, .62f, .78f, .91f, 1};
        private static final float[] FALLOFF = {1, .89f, .64f, .34f, .13f, .026f, 0};
        private final Paint paint = new Paint();
        private final RadialGradient[] clouds = new RadialGradient[5];
        private final Tracks tracks = new Tracks();
        private HubOptics configured;
        void draw(Canvas canvas, int width, int height, int basis, boolean dark, HubOptics optics) {
            paint.setShader(null);
            paint.setColor(basis);
            canvas.drawRect(0, 0, width, height, paint);
            if (!optics.enabled || width == 0 || height == 0) return;
            if (optics != configured) {
                tracks.at(0, dark, optics.intensity);
                for (int i = 0; i < 3; i++) {
                    float[] t = tracks.shape[i];
                    clouds[i] = cloud(t[0], t[1], t[2], t[3], tracks.angle[i],
                            HubOptics.fieldTint(basis, dark, optics.swatch(i)), tracks.gain[i]);
                }
                int tint = HubOptics.fieldTint(basis, dark, optics.swatch(2));
                float glow = optics.shimmer ? optics.strength * (dark ? .31f : .18f) * .8f : 0;
                clouds[3] = glow == 0 ? null : cloud(optics.anchorX()*320, optics.anchorY()*180, 135, 88, 0, tint, glow);
                clouds[4] = glow == 0 || optics.location != 5 ? null : cloud(243, 135, 135, 88, 0, tint, glow);
                configured = optics;
            }
            int saved = canvas.save();
            canvas.scale(width / 320f, height / 180f);
            for (RadialGradient cloud : clouds) if (cloud != null) {
                paint.setShader(cloud);
                canvas.drawRect(0, 0, 320, 180, paint);
            }
            canvas.restoreToCount(saved);
        }
        private static RadialGradient cloud(float x, float y, float rx, float ry, float angle, int tint, float strength) {
            int[] levels = new int[STOPS.length];
            for (int i = 0; i < levels.length; i++) levels[i] = (Math.round(255 * strength * FALLOFF[i]) << 24) | (tint & 0xffffff);
            RadialGradient gradient = new RadialGradient(0, 0, 1, levels, STOPS, Shader.TileMode.CLAMP);
            android.graphics.Matrix matrix = new android.graphics.Matrix();
            matrix.setScale(rx, ry);
            matrix.postRotate(angle);
            matrix.postTranslate(x, y);
            gradient.setLocalMatrix(matrix);
            return gradient;
        }
    }

    static final class Api33 {
        private static final int WIDTH = 256, HEIGHT = 144;
        private final RenderNode layer = new RenderNode("HubAurora");
        private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        private final Tracks tracks = new Tracks();
        private float intensity;
        private boolean dark;
        private float lastPhase = Float.NaN;
        private float lastBreath, lastX, lastY, lastOpacity;
        private final RuntimeShader shader = new RuntimeShader(
                "uniform float4 iceCloud; uniform float4 mintCloud; uniform float4 violetCloud; uniform float3 angles;" +
                "layout(color) uniform half4 base; layout(color) uniform half4 ice;" +
                "layout(color) uniform half4 mint; layout(color) uniform half4 violet;" +
                "uniform float2 sparkleAnchor; uniform float sparkleStrength; uniform float sparkleBreath; uniform float dual;" +
                "uniform float2 pointer; uniform float pointerStrength; uniform float3 cloudGain;" +
                "layout(color) uniform half4 sparkleColor; layout(color) uniform half4 pointerColor;" +
                "float cloud(float2 p, float2 center, float2 spread) {" +
                "float2 q = (p - center) / spread; return exp(-2.35 * dot(q,q)); }" +
                "float wave(float2 p, float4 band, float a) { float2 d = p - band.xy;" +
                "float2 q = float2(cos(a)*d.x+sin(a)*d.y, cos(a)*d.y-sin(a)*d.x)/band.zw;" +
                "float r = dot(q,q); return exp(-2.05*r)*(1.0-smoothstep(0.45,1.0,r)); }" +
                "half4 main(float2 p) { float2 uv = p / float2(256.0, 144.0); float2 field = p * 1.25;" +
                "half4 c = mix(base, ice, cloudGain.x*wave(field,iceCloud,angles.x));" +
                "c = mix(c, mint, cloudGain.y*wave(field,mintCloud,angles.y));" +
                "c = mix(c, violet, cloudGain.z*wave(field,violetCloud,angles.z));" +
                "float s = cloud(uv,sparkleAnchor,float2(0.43,0.49));" +
                "float d = cloud(uv,float2(0.76,0.75),float2(0.43,0.49));" +
                "c = mix(c, sparkleColor, max(s,d*dual)*sparkleStrength*(0.8+0.2*sin(sparkleBreath)));" +
                "c = mix(c, pointerColor, pointerStrength*cloud(uv,pointer,float2(0.37,0.43)));" +
                "float noise = fract(sin(dot(floor(p), float2(12.9898, 78.233))) * 43758.5453) - 0.5;" +
                "return half4(c.rgb + half3(noise / 255.0), 1.0); }");

        Api33() {
            layer.setPosition(0, 0, WIDTH, HEIGHT);
            // One soft atmospheric layer for all cards and the navigation chrome.
            layer.setUseCompositingLayer(true, new Paint(Paint.FILTER_BITMAP_FLAG));
            layer.setRenderEffect(RenderEffect.createBlurEffect(7f, 7f, Shader.TileMode.CLAMP));
            paint.setShader(shader);
        }

        void configure(int base, boolean dark, HubOptics optics) {
            shader.setColorUniform("base", base);
            shader.setColorUniform("ice", HubOptics.fieldTint(base, dark, optics.swatch(0)));
            shader.setColorUniform("mint", HubOptics.fieldTint(base, dark, optics.swatch(1)));
            shader.setColorUniform("violet", HubOptics.fieldTint(base, dark, optics.swatch(2)));
            shader.setColorUniform("sparkleColor", HubOptics.fieldTint(base, dark, optics.swatch(2)));
            shader.setColorUniform("pointerColor", HubOptics.fieldTint(base, dark, HubOptics.mist(optics.swatch(1), optics.swatch(0), .27f)));
            shader.setFloatUniform("sparkleAnchor", optics.anchorX(), optics.anchorY());
            shader.setFloatUniform("sparkleStrength", optics.enabled && optics.shimmer ? optics.strength * (dark ? .31f : .18f) : 0f);
            intensity = optics.enabled ? optics.intensity : 0f;
            this.dark = dark;
            shader.setFloatUniform("dual", optics.location == 5 ? 1f : 0f);
            pointerGain = optics.enabled && optics.reveal ? dark ? .44f : .24f : 0f;
            lastPhase = Float.NaN;
        }

        void draw(Canvas canvas, int width, int height, float phase, float breath) {
            draw(canvas, width, height, phase, breath, 0, 0, 0);
        }

        private float pointerGain;

        void draw(Canvas canvas, int width, int height, float phase, float breath, float x, float y, float opacity) {
            if (lastPhase != phase || lastBreath != breath || lastX != x || lastY != y || lastOpacity != opacity) {
                if (lastPhase != phase) {
                    tracks.at(phase, dark, intensity);
                    shader.setFloatUniform("iceCloud", tracks.shape[0]);
                    shader.setFloatUniform("mintCloud", tracks.shape[1]);
                    shader.setFloatUniform("violetCloud", tracks.shape[2]);
                    shader.setFloatUniform("angles", (float)Math.toRadians(tracks.angle[0]),
                            (float)Math.toRadians(tracks.angle[1]), (float)Math.toRadians(tracks.angle[2]));
                    shader.setFloatUniform("cloudGain", tracks.gain);
                }
                shader.setFloatUniform("sparkleBreath", breath);
                shader.setFloatUniform("pointer", x, y);
                shader.setFloatUniform("pointerStrength", opacity * pointerGain);
                Canvas recording = layer.beginRecording();
                try { recording.drawRect(0, 0, WIDTH, HEIGHT, paint); }
                finally { layer.endRecording(); }
                lastPhase = phase;
                lastBreath = breath; lastX = x; lastY = y; lastOpacity = opacity;
            }
            int save = canvas.save();
            canvas.scale(width / (float) WIDTH, height / (float) HEIGHT);
            canvas.drawRenderNode(layer);
            canvas.restoreToCount(save);
        }
    }
}
