package com.limelight.streamhub;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Application;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewTreeObserver;

/** One main-thread handoff per owner. The caller keeps its dismiss listener and action guards. */
final class HubDialogFocus implements ViewTreeObserver.OnWindowFocusChangeListener,
        View.OnAttachStateChangeListener, Application.ActivityLifecycleCallbacks {
    private static final long RETURN_MS = 500;
    private final Activity activity;
    private final View decor;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Runnable pending;

    HubDialogFocus(Activity activity) {
        this.activity = activity;
        decor = activity.getWindow().getDecorView();
    }

    void dismiss(AlertDialog dialog, Runnable action) {
        if (!dialog.isShowing()) return;
        cancel();
        // Only the source dialog may explain a missing player focus at click time.
        if (active() && (activity.hasWindowFocus() || dialog.getWindow().getDecorView().hasWindowFocus())) {
            long deadline = SystemClock.elapsedRealtime() + RETURN_MS;
            pending = () -> {
                cancel();
                if (SystemClock.elapsedRealtime() < deadline && !dialog.isShowing()
                        && active() && activity.hasWindowFocus()) action.run();
            };
            activity.getApplication().registerActivityLifecycleCallbacks(this);
            decor.addOnAttachStateChangeListener(this);
            decor.getViewTreeObserver().addOnWindowFocusChangeListener(this);
            main.postDelayed(this::cancel, RETURN_MS);
        }
        dialog.dismiss();
        // Queue behind the owner's OnDismissListener, even if focus never left the player.
        if (pending != null && activity.hasWindowFocus()) main.post(pending);
    }

    private boolean active() {
        return !activity.isFinishing() && !activity.isDestroyed()
                && decor.isAttachedToWindow() && decor.isShown();
    }

    void cancel() {
        if (pending == null) return;
        pending = null;
        main.removeCallbacksAndMessages(null);
        ViewTreeObserver observer = decor.getViewTreeObserver();
        if (observer.isAlive()) observer.removeOnWindowFocusChangeListener(this);
        decor.removeOnAttachStateChangeListener(this);
        activity.getApplication().unregisterActivityLifecycleCallbacks(this);
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        if (pending == null) return;
        if (focused) main.post(pending);
        else cancel();
    }

    @Override public void onViewDetachedFromWindow(View view) { cancel(); }
    @Override public void onViewAttachedToWindow(View view) {}
    // A queued item click may have arrived after onPause, before this listener was registered.
    @Override public void onActivityResumed(Activity a) { if (a == activity) cancel(); }
    @Override public void onActivityPaused(Activity a) { if (a == activity) cancel(); }
    @Override public void onActivityStopped(Activity a) { if (a == activity) cancel(); }
    @Override public void onActivityDestroyed(Activity a) { if (a == activity) cancel(); }
    @Override public void onActivityCreated(Activity a, Bundle state) {}
    @Override public void onActivityStarted(Activity a) {}
    @Override public void onActivitySaveInstanceState(Activity a, Bundle state) {}
}
