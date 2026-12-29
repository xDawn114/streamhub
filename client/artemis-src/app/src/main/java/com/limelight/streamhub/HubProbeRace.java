package com.limelight.streamhub;

import com.limelight.nvstream.http.HostHttpResponseException;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/** Bounded discovery only: preparation and pairing never race across routes. */
public final class HubProbeRace {
    public interface Probe<T> { T check(String host) throws Exception; }
    public static final class Match<T> {
        public final String host;
        public final T value;
        Match(String host, T value) { this.host = host; this.value = value; }
    }
    public static final class ProbeFailure extends IOException {
        private ProbeFailure(String message, List<Exception> failures) {
            super(message);
            for (Exception failure : failures) addSuppressed(failure);
        }
    }
    private static final class Worker extends Thread {
        final AtomicBoolean winnerSelected;

        Worker(Runnable task, AtomicBoolean winnerSelected) {
            super(task, "Hub-AddressProbe");
            this.winnerSelected = winnerSelected;
            setDaemon(true);
        }
    }

    static boolean cancelledByWinner() {
        Thread current = Thread.currentThread();
        return current instanceof Worker && ((Worker) current).winnerSelected.get();
    }

    private static boolean authorizationDenied(Throwable error) {
        ArrayDeque<Throwable> pending = new ArrayDeque<>();
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        pending.add(error);
        while (!pending.isEmpty() && visited.size() < 64) {
            Throwable cause = pending.removeFirst();
            while (cause != null && visited.size() < 64 && visited.add(cause)) {
                if (cause instanceof HubFileRetryPolicy.HttpFailure) {
                    int status = ((HubFileRetryPolicy.HttpFailure) cause).status;
                    if (status == 401 || status == 403) return true;
                }
                if (cause instanceof HostHttpResponseException) {
                    int status = ((HostHttpResponseException) cause).getErrorCode();
                    if (status == 401 || status == 403) return true;
                }
                for (Throwable suppressed : cause.getSuppressed()) pending.addLast(suppressed);
                cause = cause.getCause();
            }
        }
        return false;
    }

    private HubProbeRace() { }
    public static <T> Match<T> first(List<String> hosts, Probe<T> probe,
                                    BooleanSupplier cancelled, long budgetMs) throws Exception {
        return first(hosts, probe, cancelled, budgetMs, 0, false);
    }

    static <T> Match<T> first(List<String> hosts, Probe<T> probe,
            BooleanSupplier cancelled, long budgetMs, long headStartMs, boolean fourWorkers) throws Exception {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted())
            throw new CancellationException("已取消连接。");
        long start = System.nanoTime();
        long until = start + TimeUnit.MILLISECONDS.toNanos(budgetMs);
        long raceAt = start + TimeUnit.MILLISECONDS.toNanos(Math.min(headStartMs, budgetMs / 4));
        List<String> unique = new ArrayList<>(new LinkedHashSet<>(hosts));
        if (unique.isEmpty()) throw new IOException("没有可用的连接地址。");
        int count = Math.min(8, unique.size()), parallel = Math.min(fourWorkers ? 4 : 3, count);
        // During recovery the fourth result may compete only when the normal queue would admit it.
        boolean deferFourth = parallel == 4 && count == 4 && headStartMs > 0;
        Future<Match<T>> held = null;
        AtomicBoolean winnerSelected = new AtomicBoolean();
        ExecutorService workers = Executors.newFixedThreadPool(parallel, task -> new Worker(task, winnerSelected));
        ExecutorCompletionService<Match<T>> results = new ExecutorCompletionService<>(workers);
        List<Future<Match<T>>> pending = new ArrayList<>();
        List<Exception> failures = new ArrayList<>();
        int submitted = 0, completed = 0;
        boolean authorizationDeniedSeen = false;
        int expected = count;
        try {
            while (completed < expected) {
                if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) throw new CancellationException("已取消连接。");
                long remaining = until - System.nanoTime();
                if (remaining <= 0) {
                    failures.add(new java.net.SocketTimeoutException("地址检测超时。"));
                    throw new ProbeFailure("地址检测超时，请检查电脑在线状态后重试。", failures);
                }
                Future<Match<T>> result = results.poll();
                if (result == null && deferFourth && completed > 0 && !authorizationDeniedSeen) {
                    deferFourth = false;
                    result = held;
                }
                if (result == null) {
                    // Give the verified peer a short lead, not an exclusive timeout or a second probe.
                    boolean lead = completed == 0 && count > 1 && System.nanoTime() < raceAt;
                    while (!authorizationDeniedSeen && submitted < count
                            && submitted - completed < (lead ? 1 : parallel)) {
                        final String host = unique.get(submitted++);
                        pending.add(results.submit(() -> {
                            if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted())
                                throw new CancellationException("已取消连接。");
                            if (System.nanoTime() >= until) throw new java.net.SocketTimeoutException();
                            return new Match<>(host, probe.check(host));
                        }));
                    }
                    long wait = (lead ? raceAt : until) - System.nanoTime();
                    result = results.poll(Math.min(wait, TimeUnit.MILLISECONDS.toNanos(50)), TimeUnit.NANOSECONDS);
                }
                if (result == null) continue;
                if (deferFourth && submitted == 4 && result == pending.get(3)) {
                    held = result;
                    continue;
                }
                if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) throw new CancellationException("已取消连接。");
                completed++;
                try {
                    Match<T> match = result.get();
                    if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted())
                        throw new CancellationException("已取消连接。");
                    if (System.nanoTime() >= until) {
                        failures.add(new java.net.SocketTimeoutException("地址检测超时。"));
                        break;
                    }
                    // Publish before cancel(true): blocking I/O may consume the interrupt.
                    winnerSelected.set(true);
                    return match;
                } catch (java.util.concurrent.ExecutionException failure) {
                    Throwable cause = failure.getCause();
                    if (cause instanceof CancellationException) throw (CancellationException)cause;
                    Exception probeError = cause instanceof Exception ? (Exception)cause
                            : new IOException("地址检测失败。", cause);
                    failures.add(probeError);
                    if (!authorizationDeniedSeen && authorizationDenied(probeError)) {
                        authorizationDeniedSeen = true;
                        expected = submitted;
                        if (deferFourth && submitted == 4) {
                            pending.get(3).cancel(true);
                            expected--;
                        }
                    }
                }
            }
            throw new ProbeFailure("电脑暂不可达，请检查连接后重试。", failures);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException("已取消连接。");
        } finally {
            for (Future<?> task : pending) task.cancel(true);
            workers.shutdownNow();
        }
    }
}
