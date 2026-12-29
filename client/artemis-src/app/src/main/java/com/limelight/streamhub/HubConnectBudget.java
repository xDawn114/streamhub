package com.limelight.streamhub;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** One monotonic deadline shared by discovery, VPN startup and remote discovery. */
public final class HubConnectBudget {
    private final long until;
    private final BooleanSupplier cancelled;
    public HubConnectBudget(long milliseconds, BooleanSupplier cancelled) {
        until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(milliseconds);
        this.cancelled = cancelled;
    }

    private HubConnectBudget(HubConnectBudget parent, long maximumMs) throws IOException {
        cancelled = parent.cancelled;
        until = Math.min(parent.until, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(maximumMs));
        check();
    }

    HubConnectBudget slice(long maximumMs) throws IOException {
        return new HubConnectBudget(this, maximumMs);
    }

    boolean cancelled() {
        return cancelled.getAsBoolean() || Thread.currentThread().isInterrupted();
    }

    public void check() throws IOException {
        remaining(Long.MAX_VALUE);
    }

    public long remaining(long maximumMs) throws IOException {
        if (cancelled()) throw new CancellationException("已取消连接。");
        long left = until - System.nanoTime();
        if (left <= 0 || maximumMs <= 0)
            throw new SocketTimeoutException("连接检测超时，请重试或查看连接诊断。");
        return Math.max(1, Math.min(maximumMs, TimeUnit.NANOSECONDS.toMillis(left)));
    }

    void waitForRetry(long delayMs) throws IOException, InterruptedException {
        long resume = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(delayMs);
        while (true) {
            long left = remaining(50);
            long delay = resume - System.nanoTime();
            if (delay <= 0) return;
            TimeUnit.NANOSECONDS.sleep(Math.min(delay, TimeUnit.MILLISECONDS.toNanos(left)));
        }
    }
}
