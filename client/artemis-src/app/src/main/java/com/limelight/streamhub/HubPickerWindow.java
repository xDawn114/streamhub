package com.limelight.streamhub;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.widget.Toast;
import java.util.function.BooleanSupplier;

/** One bounded excursion to a user-requested picker, never a general background-stream mode. */
public final class HubPickerWindow {
    static final long LIMIT_MS = 5 * 60_000L;
    private static final String RETURN_NOTICE = "pickerStopNotice";
    private final Activity activity;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable warn = this::warn;
    private final Runnable expire = () -> abort(false);
    private final Runnable stop;
    private final Runnable updatePip;
    private BooleanSupplier currentStream;
    private Toast warning;
    private int request = -1;
    private long started;
    private boolean returning;
    private final BroadcastReceiver screen = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) abort(true);
        }
    };

    public HubPickerWindow(Activity activity, Runnable updatePip, Runnable stop) {
        this.activity = activity;
        this.updatePip = updatePip;
        this.stop = stop;
    }

    public boolean pending() { return request >= 0; }

    public boolean unlocked() { return unlocked(activity); }

    private static boolean unlocked(Context context) {
        KeyguardManager manager = context.getSystemService(KeyguardManager.class);
        return manager != null && !manager.isDeviceLocked() && !manager.isKeyguardLocked();
    }

    public boolean launch(Intent intent, int code, BooleanSupplier currentStream) {
        if (pending() || code < 0 || !unlocked() || activity.isFinishing() || activity.isDestroyed()) return false;
        request = code;
        this.currentStream = currentStream;
        started = SystemClock.elapsedRealtime();
        updatePip.run();
        activity.registerReceiver(screen, new IntentFilter(Intent.ACTION_SCREEN_OFF));
        main.postDelayed(warn, remainingMs() - 30_000L);
        main.postDelayed(expire, remainingMs());
        try {
            activity.startActivityForResult(intent, code);
        } catch (ActivityNotFoundException | SecurityException e) {
            close();
            Toast.makeText(activity, "无法打开系统选择器或相机，请检查可用应用及授权", Toast.LENGTH_LONG).show();
            return false;
        }
        Log.i("HubConnection", "picker-open code=" + code);
        return true;
    }

    private long remainingMs() { return LIMIT_MS - (SystemClock.elapsedRealtime() - started); }

    private void warn() {
        if (!retain() || !currentStream.getAsBoolean()) return;
        long seconds = (remainingMs() + 999) / 1000;
        if (seconds <= 0) return;
        warning = Toast.makeText(activity.getApplicationContext(),
                "请在 " + seconds + " 秒内完成选择。满 5 分钟将断开远控。", Toast.LENGTH_LONG);
        warning.show();
    }

    private void abort(boolean screenOff) {
        if (!pending()) return;
        String reason = "aborted";
        if (!activity.isFinishing() && !activity.isDestroyed() && currentStream.getAsBoolean()) {
            if (screenOff || !unlocked()) reason = "locked";
            else if (remainingMs() <= 0) reason = "expired";
        }
        close();
        Log.i("HubConnection", "picker-" + reason);
        // The system picker may outlive Game. Keep only the reason, never a result or a URI.
        if (!"aborted".equals(reason)) new HubStore(activity).put(RETURN_NOTICE, reason);
        stop.run();
    }

    static String consumeStopNotice(Context context, HubStore store) {
        String reason = store.get(RETURN_NOTICE, "");
        if (reason.isEmpty() || !unlocked(context)) return null;
        store.put(RETURN_NOTICE, null);
        if ("expired".equals(reason)) return "选择超时（上限 5 分钟）。本次选择未提交，请重新连接后再试。";
        if ("locked".equals(reason)) return "选择期间设备熄屏或锁定。本次选择未提交，请重新连接后再试。";
        return null;
    }

    private boolean withinWindow() {
        return !activity.isFinishing() && !activity.isDestroyed() && unlocked() && remainingMs() > 0;
    }

    public boolean retain() { return pending() && withinWindow(); }

    public boolean retainOnSurfaceLoss() { return (pending() || returning) && withinWindow(); }

    public void finishReturn() { returning = false; }

    public boolean complete(int code) {
        if (!pending() || code != request) return false;
        if (!retain()) {
            abort(false);
            return false;
        }
        close();
        // The old SurfaceView can be torn down after the result, before the window regains focus.
        returning = !activity.hasWindowFocus();
        Log.i("HubConnection", "picker-return code=" + code + " elapsedMs=" + (SystemClock.elapsedRealtime() - started));
        return true;
    }

    public void close() {
        returning = false;
        if (!pending()) return;
        request = -1;
        currentStream = null;
        main.removeCallbacks(warn);
        main.removeCallbacks(expire);
        if (warning != null) {
            warning.cancel();
            warning = null;
        }
        activity.unregisterReceiver(screen);
        if (!activity.isFinishing() && !activity.isDestroyed()) updatePip.run();
    }
}
