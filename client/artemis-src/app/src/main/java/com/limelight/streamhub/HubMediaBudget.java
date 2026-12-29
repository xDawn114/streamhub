package com.limelight.streamhub;

/** The single file worker shares the link with the live decoder, never with a retired generation. */
public final class HubMediaBudget {
    public static final HubMediaBudget SHARED = new HubMediaBudget();
    private static final long SAMPLE_TTL_MS = 8_000, ROUTE_TTL_MS = 120_000;
    private HubNetworkLadder active;
    private int pressure, healthy, suggested, configured;
    private long sampledAt, advisedAt, nextBlock, pressureAt, waitingStart;
    private String route = "";

    public synchronized HubNetworkLadder start(String key, int ceiling, long now) {
        boolean reuse = !key.isEmpty() && key.equals(route) && ceiling == configured && suggested > 0
                && now >= advisedAt && now - advisedAt < ROUTE_TTL_MS;
        route = key;
        configured = ceiling;
        active = new HubNetworkLadder(ceiling, reuse ? suggested : ceiling);
        // One impaired session can lower one launch. The replacement must earn fresh advice.
        suggested = 0;
        resetPacing();
        return active;
    }

    public synchronized void stop(HubNetworkLadder source) {
        if (source != active) return;
        active = null;
        resetPacing();
    }

    private void resetPacing() {
        pressure = healthy = 0;
        sampledAt = pressureAt = 0;
        clearFileWait();
    }

    public synchronized void sample(HubNetworkLadder source, long now, int lost, int frames, int rtt) {
        if (active == null || source != active) return;
        boolean degraded = active.isNetworkDegraded();
        int previous = active.recommendationKbps();
        int recommendation = active.sample(now, lost, frames, rtt);
        if (now < sampledAt || now - sampledAt > SAMPLE_TTL_MS) resetPacing();
        double loss = frames == 0 ? 0 : (double) lost / frames;
        boolean bad = loss >= .02 || rtt >= 150;
        if (recommendation < previous || (active.isNetworkDegraded() && (!degraded || bad))) {
            suggested = recommendation < configured ? recommendation : 0;
            advisedAt = now;
        } else if (recommendation > previous && suggested != 0) {
            // Recovery may relax an outstanding limit, never issue or extend one.
            suggested = recommendation < configured ? recommendation : 0;
        }
        // Incomplete feedback can prove congestion, but cannot renew old pressure on its own.
        if (!bad && (frames == 0 || rtt == 0)) {
            if (lost > 0 && pressure > 0) {
                // Observed loss breaks recovery even when RTT is unavailable.
                pressureAt = now;
                healthy = 0;
            }
            return;
        }
        sampledAt = now;
        if (bad) {
            pressureAt = now;
            int step = loss >= .08 || rtt >= 300 ? 2 : 1;
            pressure = Math.min(3, pressure + step);
            healthy = 0;
        } else if (pressure > 0) {
            if (lost > 0) pressureAt = now;
            healthy = loss < .005 && rtt < 80 ? healthy + 1 : 0;
            // Loss-free links with a higher normal RTT must not keep a reservation forever.
            if (healthy >= 3 || (lost == 0 && now - pressureAt >= SAMPLE_TTL_MS)) {
                pressure--;
                healthy = 0;
                pressureAt = now;
                if (pressure == 0) clearFileWait();
            }
        }
    }

    /** Reserve one chunk. Time spent on the preceding request counts towards the spacing. */
    synchronized long fileDelay(long now, long bytes) {
        if (pressure == 0 || now < sampledAt || now - sampledAt > SAMPLE_TTL_MS || bytes <= 0) return 0;
        long delay = Math.max(0, nextBlock - now);
        waitingStart = delay > 0 ? nextBlock : 0;
        long bytesPerSecond = (4L * 1024 * 1024) >> pressure;
        nextBlock = now + delay + (bytes * 1000 + bytesPerSecond - 1) / bytesPerSecond;
        return delay;
    }

    private void clearFileWait() {
        nextBlock = 0;
        if (waitingStart != 0) {
            waitingStart = 0;
            notifyAll();
        }
    }

    synchronized void awaitFileSlot(long now) throws InterruptedException {
        long remaining = Math.min(waitingStart - now, SAMPLE_TTL_MS + 1 - (now - sampledAt));
        if (remaining > 0) wait(Math.min(200, remaining));
    }

    synchronized boolean fileSlotReady(long now, long bytes) {
        // A replacement stream may have acquired its own pressure while the worker slept.
        if (waitingStart == 0) return fileDelay(Math.max(now, sampledAt), bytes) == 0;
        if (now - sampledAt > SAMPLE_TTL_MS) {
            clearFileWait();
            return true;
        }
        if (now < waitingStart) return false;
        waitingStart = 0;
        return true;
    }

    synchronized void cancelFileWait() {
        // The single file worker has not sent this block. Keep the preceding block's deadline.
        if (waitingStart != 0) nextBlock = waitingStart;
        waitingStart = 0;
    }
}
