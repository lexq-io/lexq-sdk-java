package io.lexq.sdk;

import static io.lexq.sdk.FakeLexq.FALLBACK;
import static io.lexq.sdk.FakeLexq.decision;
import static io.lexq.sdk.FakeLexq.decisionOf;
import static io.lexq.sdk.FakeLexq.errorOf;
import static io.lexq.sdk.FakeLexq.hang;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/** Safeguard 1 in spec/SPEC.md: every call has a deadline. */
class DeadlineTest {

    // Timers fire late on a busy CI runner, so upper bounds leave room. A test that times a call
    // builds the client before it starts the clock: the deadline covers the call, not building the
    // client.
    private static final long SLACK_MILLIS = 500;

    private static long millisSince(long started) {
        return (System.nanoTime() - started) / 1_000_000;
    }

    @Test
    void withoutADeadlineACallToAServerThatNeverAnswersEndsAtTheDefaultDeadline() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(hang())) {
            LexqClient client = lexq.client().build();
            long started = System.nanoTime();
            LexqException error = errorOf(client.execute("group-1", Map.of(), FALLBACK));
            long elapsed = millisSince(started);
            assertEquals(Reason.DEADLINE, error.reason());
            assertEquals("LexQ did not answer within the " + Contract.DEADLINE_MS + " ms deadline", error.getMessage());
            assertTrue(elapsed >= Contract.DEADLINE_MS - 20, "ended after " + elapsed + " ms");
            assertTrue(elapsed < Contract.DEADLINE_MS + SLACK_MILLIS, "ended after " + elapsed + " ms");
            // The first attempt ran into the default attempt timeout, which is shorter than the deadline.
            Attempt first = error.attempts().get(0);
            assertEquals(Attempt.Outcome.TIMEOUT, first.outcome());
            long firstMillis = first.duration().toMillis();
            assertTrue(firstMillis >= Contract.ATTEMPT_TIMEOUT_MS - 20, "the first attempt took " + firstMillis + " ms");
            assertTrue(firstMillis < Contract.ATTEMPT_TIMEOUT_MS + SLACK_MILLIS,
                    "the first attempt took " + firstMillis + " ms");
        }
    }

    @Test
    void aCallsDeadlineReplacesTheClients() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(hang())) {
            LexqClient client = lexq.client().deadline(Duration.ofSeconds(5)).build();
            long started = System.nanoTime();
            LexqException error = errorOf(client.execute("group-1",
                    ExecuteRequest.builder(Map.of()).deadline(Duration.ofMillis(200)).build(), FALLBACK));
            long elapsed = millisSince(started);
            assertEquals(Reason.DEADLINE, error.reason());
            assertEquals("LexQ did not answer within the 200 ms deadline", error.getMessage());
            assertTrue(elapsed >= 180 && elapsed < 200 + SLACK_MILLIS, "ended after " + elapsed + " ms");
        }
    }

    @Test
    void neitherTheClientNorACallCanTurnTheDeadlineOff() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(decision())) {
            List<Duration> invalid = List.of(Duration.ZERO, Duration.ofMillis(-1), ChronoUnit.FOREVER.getDuration(),
                    Duration.ofSeconds(Long.MAX_VALUE / 1_000_000_000L + 1));
            for (Duration duration : invalid) {
                assertThrows(IllegalArgumentException.class, () -> lexq.client().deadline(duration), duration::toString);
                assertThrows(IllegalArgumentException.class, () -> lexq.client().attemptTimeout(duration),
                        duration::toString);
                assertThrows(IllegalArgumentException.class, () -> lexq.client().breakerCooldown(duration),
                        duration::toString);
                assertThrows(IllegalArgumentException.class, () -> ExecuteRequest.builder(Map.of()).deadline(duration),
                        duration::toString);
            }
            assertThrows(NullPointerException.class, () -> lexq.client().deadline(null));
            assertThrows(NullPointerException.class, () -> ExecuteRequest.builder(Map.of()).deadline(null));
            // The longest deadline a long count of nanoseconds holds is accepted.
            lexq.client().deadline(Duration.ofNanos(Long.MAX_VALUE)).build();
            assertEquals(0, lexq.received.size());
        }
    }

    @Test
    void theDeadlineCoversEveryAttemptAndEveryWaitBetweenThem() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(FakeLexq.text(503, "<html>Service Unavailable</html>"))) {
            LexqClient client = lexq.client().breaker(false).build();
            long started = System.nanoTime();
            LexqException error = errorOf(client.execute("group-1",
                    ExecuteRequest.builder(Map.of()).deadline(Duration.ofMillis(400)).build(), FALLBACK));
            long elapsed = millisSince(started);
            assertTrue(error.attempts().size() >= 2, error.attempts().size() + " attempts");
            assertTrue(elapsed < 400 + SLACK_MILLIS, "ended after " + elapsed + " ms");
        }
    }

    @Test
    void eachAttemptHasItsOwnTimeoutSoAnAttemptThatHangsLeavesTimeForAnother() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(hang(), decision())) {
            LexqClient client = lexq.client().attemptTimeout(Duration.ofMillis(150)).build();
            DecisionResult<String> decision = decisionOf(client.execute("group-1",
                    ExecuteRequest.builder(Map.of()).deadline(Duration.ofSeconds(2)).build(), FALLBACK));
            assertEquals("trace-1", decision.traceId());
            assertEquals(2, lexq.received.size());
        }
    }

    @Test
    void anAttemptsTimeoutIsCutToTheTimeLeftBeforeTheDeadline() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(hang())) {
            LexqClient client = lexq.client().attemptTimeout(Duration.ofSeconds(1)).build();
            long started = System.nanoTime();
            LexqException error = errorOf(client.execute("group-1",
                    ExecuteRequest.builder(Map.of()).deadline(Duration.ofMillis(200)).build(), FALLBACK));
            long elapsed = millisSince(started);
            assertEquals(Reason.DEADLINE, error.reason());
            assertEquals(1, error.attempts().size());
            assertTrue(elapsed < 200 + SLACK_MILLIS, "ended after " + elapsed + " ms");
        }
    }

    @Test
    void withRetriesOffTheOneAttemptHasTheWholeDeadline() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(FakeLexq.after(300, decision()))) {
            LexqClient client = lexq.client().attemptTimeout(Duration.ofMillis(100)).retries(false).build();
            DecisionResult<String> decision = decisionOf(client.execute("group-1",
                    ExecuteRequest.builder(Map.of()).deadline(Duration.ofSeconds(2)).build(), FALLBACK));
            assertEquals("trace-1", decision.traceId());
            assertEquals(1, lexq.received.size());
        }
    }

    @Test
    void anAttemptsTimeoutCoversTheWholeBodyUpToItsLastByte() throws Exception {
        // The headers arrive at once, and then a byte of body every 50 ms, forever.
        try (FakeLexq lexq = FakeLexq.start(FakeLexq.trickle(50))) {
            LexqClient client = lexq.client().retries(false).build();
            long started = System.nanoTime();
            LexqException error = errorOf(client.execute("group-1",
                    ExecuteRequest.builder(Map.of()).deadline(Duration.ofMillis(500)).build(), FALLBACK));
            long elapsed = millisSince(started);
            assertEquals(Reason.DEADLINE, error.reason());
            assertEquals(Attempt.Outcome.TIMEOUT, error.attempts().get(0).outcome());
            assertTrue(elapsed < 500 + SLACK_MILLIS, "ended after " + elapsed + " ms");
        }
    }

    @Test
    void aCallWhoseLastAttemptTimedOutBeforeTheDeadlineEndsWithTimeout() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(hang())) {
            LexqException error = errorOf(lexq.client().attemptTimeout(Duration.ofMillis(100)).breaker(false).build()
                    .execute("group-1", Map.of(), FALLBACK));
            assertEquals(Reason.TIMEOUT, error.reason());
            assertEquals("LexQ did not answer within the 100 ms attempt timeout", error.getMessage());
            // LexQ may have run an attempt that timed out, so the call sends it again only once.
            assertEquals(2, error.attempts().size());
            for (Attempt attempt : error.attempts()) {
                assertEquals(Attempt.Outcome.TIMEOUT, attempt.outcome());
            }
        }
    }

    @Test
    void theDeadlineCoversTheAttemptsToReachLexqNotTheFallback() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(hang())) {
            AtomicBoolean ran = new AtomicBoolean();
            ExecuteResult<String> result = lexq.client().build().execute("group-1",
                    ExecuteRequest.builder(Map.of()).deadline(Duration.ofMillis(100)).build(), error -> {
                        try {
                            Thread.sleep(300);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        ran.set(true);
                        return "slow fallback";
                    });
            assertTrue(ran.get());
            assertEquals("slow fallback", ((FallbackResult<String>) result).value());
        }
    }
}
