package io.lexq.sdk;

import static io.lexq.sdk.FakeLexq.FALLBACK;
import static io.lexq.sdk.FakeLexq.decision;
import static io.lexq.sdk.FakeLexq.decisionOf;
import static io.lexq.sdk.FakeLexq.errorOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/** Cancellation in spec/SPEC.md. */
class CancellationTest {

    private final AtomicBoolean fallbackRan = new AtomicBoolean();
    private final Function<LexqException, String> fallback = error -> {
        fallbackRan.set(true);
        return "fallback";
    };

    /** Waits until a write of the server's slow body has failed, because the client closed the connection. */
    private static void awaitClosedByClient(FakeLexq lexq) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (lexq.writeFailures.isEmpty() && System.nanoTime() < until) {
            Thread.sleep(10);
        }
        assertFalse(lexq.writeFailures.isEmpty(), "the client kept the connection open");
    }

    @Test
    void interruptingTheWaitingThreadCancelsTheCallAndStopsTheAttemptInFlight() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(FakeLexq.trickle(5))) {
            LexqClient client = lexq.client().build();
            AtomicReference<Throwable> thrown = new AtomicReference<>();
            AtomicBoolean interruptedAfter = new AtomicBoolean();
            Thread caller = new Thread(() -> {
                try {
                    client.execute("group-1", Map.of(), fallback);
                } catch (Throwable t) {
                    thrown.set(t);
                }
                interruptedAfter.set(Thread.currentThread().isInterrupted());
            });
            caller.start();
            lexq.awaitRequests(1);
            caller.interrupt();
            caller.join(5_000);
            assertFalse(caller.isAlive());
            assertInstanceOf(CancellationException.class, thrown.get());
            assertTrue(interruptedAfter.get(), "the interrupt status was cleared");
            assertFalse(fallbackRan.get());
            awaitClosedByClient(lexq);
            Thread.sleep(300);
            assertEquals(1, lexq.received.size());
        }
    }

    @Test
    void cancelingTheFutureCancelsTheCallAndStopsTheAttemptInFlight() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(FakeLexq.trickle(5))) {
            CompletableFuture<ExecuteResult<String>> future =
                    lexq.client().build().executeAsync("group-1", Map.of(), fallback);
            lexq.awaitRequests(1);
            assertTrue(future.cancel(true));
            assertTrue(future.isCancelled());
            assertThrows(CancellationException.class, future::join);
            awaitClosedByClient(lexq);
            Thread.sleep(300);
            assertFalse(fallbackRan.get());
            assertEquals(1, lexq.received.size());
        }
    }

    @Test
    void cancelingDuringTheWaitBeforeARetrySendsNoMoreAttempts() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(FakeLexq.error(409, Call.KEY_IN_USE), decision())) {
            CompletableFuture<ExecuteResult<String>> future =
                    lexq.client().build().executeAsync("group-1", Map.of(), fallback);
            lexq.awaitRequests(1);
            Thread.sleep(100);
            future.cancel(true);
            Thread.sleep(Contract.KEY_IN_USE_WAIT.maxMs() + 300);
            assertEquals(1, lexq.received.size());
            assertFalse(fallbackRan.get());
        }
    }

    @Test
    void aThreadThatIsAlreadyInterruptedSendsNothing() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(decision())) {
            LexqClient client = lexq.client().build();
            Thread.currentThread().interrupt();
            try {
                assertThrows(CancellationException.class, () -> client.execute("group-1", Map.of(), fallback));
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
            assertEquals(0, lexq.received.size());
            assertFalse(fallbackRan.get());
        }
    }

    @Test
    void cancelingTheBreakersTrialFreesTheTrialForALaterCallAndLeavesTheCountAlone() throws Exception {
        AtomicLong now = new AtomicLong();
        CountDownLatch trialStarted = new CountDownLatch(1);
        FakeLexq.Responder unavailable = FakeLexq.text(503, "<html>Service Unavailable</html>");
        FakeLexq.Responder held = (exchange, server) -> {
            trialStarted.countDown();
            server.awaitClose();
        };
        try (FakeLexq lexq = FakeLexq.start(unavailable, unavailable, held, decision())) {
            LexqClient client = lexq.client().retries(false).breakerThreshold(2).nanoClock(now::get).build();
            errorOf(client.execute("group-1", Map.of(), fallback));
            errorOf(client.execute("group-1", Map.of(), fallback));
            assertEquals(Reason.BREAKER_OPEN, errorOf(client.execute("group-1", Map.of(), FALLBACK)).reason());
            now.addAndGet(TimeUnit.MILLISECONDS.toNanos(Contract.BREAKER_COOLDOWN_MS));
            CompletableFuture<ExecuteResult<String>> trial = client.executeAsync("group-1", Map.of(), fallback);
            assertTrue(trialStarted.await(5, TimeUnit.SECONDS));
            assertEquals(Reason.BREAKER_OPEN, errorOf(client.execute("group-1", Map.of(), FALLBACK)).reason());
            trial.cancel(true);
            // The next call is the trial, and its decision closes the breaker.
            decisionOf(client.execute("group-1", Map.of(), FALLBACK));
            assertEquals(4, lexq.received.size());
        }
    }

    @Test
    void cancelingAFutureMadeFromTheReturnedOneDoesNotCancelTheCall() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(FakeLexq.after(200, decision()))) {
            CompletableFuture<ExecuteResult<String>> future =
                    lexq.client().build().executeAsync("group-1", Map.of(), fallback);
            CompletableFuture<String> traceId = future.thenApply(result -> ((DecisionResult<String>) result).traceId());
            traceId.cancel(true);
            assertEquals("trace-1", ((DecisionResult<String>) future.get(5, TimeUnit.SECONDS)).traceId());
        }
    }

    @Test
    void aCallCanceledAfterItEndedKeepsItsResult() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(decision())) {
            CompletableFuture<ExecuteResult<String>> future = lexq.client().deadline(Duration.ofSeconds(5)).build()
                    .executeAsync("group-1", Map.of(), fallback);
            decisionOf(future.get(5, TimeUnit.SECONDS));
            assertFalse(future.cancel(true));
            decisionOf(future.join());
        }
    }
}
