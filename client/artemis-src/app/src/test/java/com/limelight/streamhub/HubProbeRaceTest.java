package com.limelight.streamhub;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

import static org.junit.Assert.*;

public class HubProbeRaceTest {
    @Test public void winnerCancelsOutstandingProbesWithoutReportingFailure() throws Exception {
        for (Exception error : Arrays.asList(new CancellationException(), new InterruptedIOException(),
                new SocketException("private"), new IOException("private"))) {
            assertEquals("event=control-probe-cancelled route=lan reason=winner-selected",
                    eventAfterWinner(error));
        }
    }

    @Test public void winnerDoesNotEraseTimeoutTrustOrServerEvidence() throws Exception {
        assertFailure(eventAfterWinner(new SocketTimeoutException("private")), "timeout=true");
        assertFailure(eventAfterWinner(new HubTransportProbe.WrongComputer()), "peerUnverified=true");
        assertFailure(eventAfterWinner(new HubFileRetryPolicy.HttpFailure(403, "private")), "denied=true");
    }

    @Test public void winnerDoesNotHideSpecificNetworkFailures() throws Exception {
        assertFailure(eventAfterWinner(new IOException(new SocketTimeoutException("private"))), "timeout=true");
        assertFailure(eventAfterWinner(new java.net.ConnectException("private")), "socket=true");
        assertFailure(eventAfterWinner(new java.net.NoRouteToHostException("private")), "socket=true");
        assertFailure(eventAfterWinner(new java.io.EOFException("private")), "eof=true");
    }

    @Test public void failureBeforeWinnerSurvivesSlowRouteLookup() throws Exception {
        CountDownLatch resolving = new CountDownLatch(1);
        CompletableFuture<String> event = new CompletableFuture<>();
        HubProbeRace.Match<String> match = HubProbeRace.first(Arrays.asList("bad", "live"), host -> {
            if (host.equals("live")) {
                assertTrue(resolving.await(2, TimeUnit.SECONDS));
                return host;
            }
            IOException failure = new SocketException("private");
            event.complete(HubSessionCoordinator.controlProbeEvent(failure, () -> {
                resolving.countDown();
                awaitInterrupt();
                return "lan";
            }));
            throw failure;
        }, () -> false, 3000);

        assertEquals("live", match.host);
        assertFailure(event.get(2, TimeUnit.SECONDS), "socket=true");
    }

    @Test public void raceDeadlineIsNotWinnerCancellation() throws Exception {
        CompletableFuture<String> event = new CompletableFuture<>();
        HubProbeRace.ProbeFailure failure = assertThrows(HubProbeRace.ProbeFailure.class,
                () -> HubProbeRace.first(Collections.singletonList("slow"),
                        host -> untilInterrupted(new InterruptedIOException(), event), () -> false, 500));
        assertTrue(failure.getSuppressed()[0] instanceof SocketTimeoutException);
        assertFailure(event.get(2, TimeUnit.SECONDS), "timeout=true");
    }

    @Test public void authorizationDenialStopsNewCandidatesButDrainsStartedProbes() throws Exception {
        for (Exception denial : Arrays.asList(
                new HubFileRetryPolicy.HttpFailure(403, "private"),
                new com.limelight.nvstream.http.HostHttpResponseException(401, "private"))) {
            CountDownLatch started = new CountDownLatch(3);
            AtomicInteger lateCandidates = new AtomicInteger();
            AtomicInteger prepareJobs = new AtomicInteger();

            HubProbeRace.ProbeFailure failure = assertThrows(HubProbeRace.ProbeFailure.class, () -> {
                HubProbeRace.Match<String> match = HubProbeRace.first(
                        Arrays.asList("denied", "pending-1", "pending-2", "late"), host -> {
                            if (host.equals("denied")) {
                                started.countDown();
                                assertTrue(started.await(2, TimeUnit.SECONDS));
                                throw denial;
                            }
                            if (host.equals("late")) {
                                lateCandidates.incrementAndGet();
                                return host;
                            }
                            started.countDown();
                            Thread.sleep(100);
                            throw new java.net.SocketTimeoutException(host);
                        }, () -> false, 3000);
                if (match != null) prepareJobs.incrementAndGet();
            });

            assertTrue(Arrays.asList(failure.getSuppressed()).contains(denial));
            assertEquals(0, lateCandidates.get());
            assertEquals(0, prepareJobs.get());
        }
    }

    private static void assertFailure(String diagnostic, String evidence) {
        assertTrue(diagnostic.startsWith("event=control-probe-failed route=lan "));
        assertTrue(diagnostic.contains(evidence));
        assertFalse(diagnostic.contains("private"));
    }

    private static String eventAfterWinner(Exception error) throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CompletableFuture<String> event = new CompletableFuture<>();
        HubProbeRace.Match<String> match = HubProbeRace.first(Arrays.asList("slow", "live"), host -> {
            if (host.equals("live")) {
                assertTrue(started.await(2, TimeUnit.SECONDS));
                return host;
            }
            started.countDown();
            return untilInterrupted(error, event);
        }, () -> false, 3000);
        assertEquals("live", match.host);
        return event.get(2, TimeUnit.SECONDS);
    }

    private static String untilInterrupted(Exception error, CompletableFuture<String> event) throws Exception {
        awaitInterrupt();
        event.complete(HubSessionCoordinator.controlProbeEvent(error, () -> "lan"));
        throw error;
    }

    private static void awaitInterrupt() {
        try {
            new CountDownLatch(1).await(4, TimeUnit.SECONDS);
            fail("probe was not interrupted");
        } catch (InterruptedException interrupted) {
            // Blocking I/O can consume the interrupt and surface a different exception.
        }
    }

    @Test public void earlierFourthSuccessCannotWinBeforeARecoverySlotOpens() throws Exception {
        CountDownLatch responded = new CountDownLatch(1);
        HubProbeRace.Match<String> result = recovery((host) -> {
            if (host.equals("fourth")) {
                responded.countDown();
                return host;
            }
            if (host.equals("primary")) {
                assertTrue(responded.await(2, TimeUnit.SECONDS));
                Thread.sleep(50);
                return host;
            }
            Thread.sleep(2000);
            throw new SocketTimeoutException();
        }, () -> false);
        assertEquals("primary", result.host);
    }

    @Test public void deferredFourthSuccessIsDiscardedIfTheFirstSlotIsDenied() throws Exception {
        for (int status : new int[]{401, 403}) {
            CountDownLatch responded = new CountDownLatch(1);
            var failure = assertThrows(HubProbeRace.ProbeFailure.class, () -> recovery(host -> {
                if (host.equals("fourth")) {
                    responded.countDown();
                    return host;
                }
                if (!responded.await(2, TimeUnit.SECONDS)) throw new AssertionError();
                if (host.equals("primary")) {
                    Thread.sleep(50);
                    throw new HubFileRetryPolicy.HttpFailure(status, "denied");
                }
                Thread.sleep(150);
                throw new SocketTimeoutException();
            }, () -> false));
            assertTrue(Arrays.stream(failure.getSuppressed())
                    .anyMatch(x -> x instanceof HubFileRetryPolicy.HttpFailure));
            assertEquals(3, failure.getSuppressed().length);
        }
    }

    @Test public void recoveryCanUseFourthSuccessAfterAnOrdinaryTimeout() throws Exception {
        CountDownLatch responded = new CountDownLatch(1);
        var result = recovery(host -> {
            if (host.equals("fourth")) {
                responded.countDown();
                return host;
            }
            assertTrue(responded.await(2, TimeUnit.SECONDS));
            if (!host.equals("primary")) Thread.sleep(1500);
            throw new SocketTimeoutException();
        }, () -> false);
        assertEquals("fourth", result.host);
    }

    @Test public void cancellationDiscardsDeferredFourthSuccess() throws Exception {
        CountDownLatch responded = new CountDownLatch(1);
        assertThrows(CancellationException.class, () -> recovery(host -> {
            if (host.equals("fourth")) {
                responded.countDown();
                return host;
            }
            Thread.sleep(2000);
            throw new SocketTimeoutException();
        }, () -> responded.getCount() == 0));
    }

    @Test public void denialInRecoveryStillDrainsAlreadyEligiblePeers() throws Exception {
        CountDownLatch responded = new CountDownLatch(1);
        var result = recovery(host -> {
            if (host.equals("fourth")) {
                responded.countDown();
                return host;
            }
            assertTrue(responded.await(2, TimeUnit.SECONDS));
            if (host.equals("primary")) throw new HubFileRetryPolicy.HttpFailure(403, "denied");
            if (host.equals("secondary")) {
                Thread.sleep(100);
                return host;
            }
            Thread.sleep(2000);
            throw new SocketTimeoutException();
        }, () -> false);
        assertEquals("secondary", result.host);
    }

    private static HubProbeRace.Match<String> recovery(HubProbeRace.Probe<String> probe,
            java.util.function.BooleanSupplier cancelled) throws Exception {
        return HubProbeRace.first(Arrays.asList("primary", "secondary", "third", "fourth"),
                probe, cancelled, 3000, 200, true);
    }
}
