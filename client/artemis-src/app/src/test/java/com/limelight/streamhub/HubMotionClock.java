package com.limelight.streamhub;

import android.os.Looper;
import java.time.Duration;
import org.robolectric.Shadows;
import org.robolectric.shadows.ShadowChoreographer;
import org.robolectric.util.ReflectionHelpers;

/** Advance individual vsyncs so Robolectric does not jump straight to the rest frame. */
final class HubMotionClock {
    private static final Duration FRAME = Duration.ofMillis(16);

    static void start() {
        // Robolectric resets Choreographer between tests, but AndroidX retains its old frame queue.
        Class<?> handler = ReflectionHelpers.loadClass(HubMotionClock.class.getClassLoader(),
                "androidx.dynamicanimation.animation.AnimationHandler");
        ThreadLocal<?> queue = ReflectionHelpers.getStaticField(handler, "sAnimatorHandler");
        queue.remove();
        ShadowChoreographer.setPaused(true);
        ShadowChoreographer.setFrameDelay(FRAME);
    }

    static void frames(int count) {
        for (int i = 0; i < count; i++) Shadows.shadowOf(Looper.getMainLooper()).idleFor(FRAME);
    }
}
