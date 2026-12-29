package com.limelight.streamhub;

import android.app.Activity;
import android.os.Handler;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import org.json.JSONObject;

/** Runs presence checks and deferred session cleanup off the connection and UI threads. */
final class HubPresenceProbe {
    private final ExecutorService worker = Executors.newSingleThreadExecutor();

    HubSessionCoordinator create(Activity activity) {
        return new HubSessionCoordinator(activity, ignored -> {});
    }

    void check(HubSessionCoordinator checker, Handler main, Consumer<JSONObject> callback) {
        worker.execute(
                () -> {
                    JSONObject info = null;
                    try {
                        info = checker.check();
                        checker.retryDeferredEnd();
                    } catch (Exception ignored) {
                        // A missing end receipt must not discard a verified presence.
                        if (info != null) android.util.Log.w("HubConnection", "remote-end pending after presence");
                    }
                    JSONObject checked = info;
                    main.post(() -> callback.accept(checked));
                });
    }

    void close() {
        worker.shutdownNow();
    }
}
