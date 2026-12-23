package io.lexq.sdk;

import static io.lexq.sdk.FakeLexq.FALLBACK;
import static io.lexq.sdk.FakeLexq.decision;
import static io.lexq.sdk.FakeLexq.decisionOf;
import static io.lexq.sdk.FakeLexq.error;
import static io.lexq.sdk.FakeLexq.errorOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** Safeguard 3 in spec/SPEC.md: a circuit breaker, on by default. */
class BreakerTest {

    private static final FakeLexq.Responder UNAVAILABLE = FakeLexq.text(503, "<html>Service Unavailable</html>");

    /** A clock the test moves by hand, so a cool-down passes without waiting for it. */
    private final AtomicLong now = new AtomicLong();

    private LexqClient.Builder client(FakeLexq lexq) {
        return lexq.client().nanoClock(now::get);
    }

    private static Reason reasonOf(LexqClient client) {
        return errorOf(client.execute("group-1", Map.of(), FALLBACK)).reason();
    }

    @Test
    void theBreakerIsOnByDefaultAndOpensAtItsThresholdSoCallsSkipTheNetwork() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(UNAVAILABLE)) {
            LexqClient client = client(lexq).retries(false).build();
            for (int call = 0; call < Contract.BREAKER_THRESHOLD; call++) {
                assertEquals(Reason.RESPONSE, reasonOf(client));
            }
            LexqException open = errorOf(client.execute("group-1", Map.of(), FALLBACK));
            assertEquals(Reason.BREAKER_OPEN, open.reason());
            assertEquals("The circuit breaker is open, so the call did not reach LexQ", open.getMessage());
            assertEquals(List.of(), open.attempts());
            assertTrue(open.idempotencyKey().isPresent());
            assertEquals(Contract.BREAKER_THRESHOLD, lexq.received.size());
        }
    }

    @Test
    void theBreakerCountsCallsNotAttempts() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(UNAVAILABLE)) {
            LexqClient client = client(lexq).build();
            for (int call = 0; call < Contract.BREAKER_THRESHOLD - 1; call++) {
                assertEquals(Reason.RESPONSE, reasonOf(client));
            }
            assertEquals((Contract.BREAKER_THRESHOLD - 1) * Contract.MAX_ATTEMPTS, lexq.received.size());
            assertEquals(Reason.RESPONSE, reasonOf(client));
            assertEquals(Reason.BREAKER_OPEN, reasonOf(client));
        }
    }

    @Test
    void aCallThatEndsWithTheDeadlineATimeoutAFailedConnectionOrA5xxAddsOne() throws Exception {
        try (FakeLexq hanging = FakeLexq.start(FakeLexq.hang())) {
            LexqClient deadline = client(hanging).deadline(Duration.ofMillis(50)).breakerThreshold(2).build();
            assertEquals(Reason.DEADLINE, reasonOf(deadline));
            assertEquals(Reason.DEADLINE, reasonOf(deadline));
            assertEquals(Reason.BREAKER_OPEN, reasonOf(deadline));
        }
        try (FakeLexq hanging = FakeLexq.start(FakeLexq.hang())) {
            LexqClient timeout = client(hanging).attemptTimeout(Duration.ofMillis(20)).breakerThreshold(2).build();
            assertEquals(Reason.TIMEOUT, reasonOf(timeout));
            assertEquals(Reason.TIMEOUT, reasonOf(timeout));
            assertEquals(Reason.BREAKER_OPEN, reasonOf(timeout));
        }
        LexqClient unreachable = LexqClient.builder(FakeLexq.API_KEY)
                .baseUrl("http://127.0.0.1:" + FakeLexq.closedPort()).retries(false).breakerThreshold(2)
                .nanoClock(now::get).build();
        assertEquals(Reason.CONNECTION, reasonOf(unreachable));
        assertEquals(Reason.CONNECTION, reasonOf(unreachable));
        assertEquals(Reason.BREAKER_OPEN, reasonOf(unreachable));
        for (FakeLexq.Responder answer : List.of(error(500, "X-1"), error(501, "X-1"), UNAVAILABLE,
                FakeLexq.text(500, "<html>Error</html>"))) {
            try (FakeLexq lexq = FakeLexq.start(answer)) {
                LexqClient client = client(lexq).retries(false).breakerThreshold(2).build();
                assertEquals(Reason.RESPONSE, reasonOf(client));
                assertEquals(Reason.RESPONSE, reasonOf(client));
                assertEquals(Reason.BREAKER_OPEN, reasonOf(client));
            }
        }
    }

    @Test
    void aCallWithAnAnswerTheBreakerDoesNotCountResetsTheCount() throws Exception {
        List<FakeLexq.Responder> resets = List.of(decision(), error(400, "P-015"), error(404, "P-001"),
                error(500, Call.ACTION_FAILED), error(503, Call.ACTION_FAILED),
                FakeLexq.json(302, "{}", Map.of("Location", "/")), FakeLexq.json(200, "{\"result\":\"ERROR\"}"));
        for (FakeLexq.Responder reset : resets) {
            FakeLexq.Responder[] answers = new FakeLexq.Responder[2 * Contract.BREAKER_THRESHOLD];
            for (int i = 0; i < answers.length; i++) {
                answers[i] = i == Contract.BREAKER_THRESHOLD - 1 ? reset : UNAVAILABLE;
            }
            try (FakeLexq lexq = FakeLexq.start(answers)) {
                LexqClient client = client(lexq).retries(false).build();
                for (int call = 0; call < 2 * Contract.BREAKER_THRESHOLD - 1; call++) {
                    client.execute("group-1", Map.of(), FALLBACK);
                }
                assertEquals(2 * Contract.BREAKER_THRESHOLD - 1, lexq.received.size());
                // This call is the fifth counted one since the reset, so it opens the breaker.
                client.execute("group-1", Map.of(), FALLBACK);
                assertEquals(Reason.BREAKER_OPEN, reasonOf(client));
            }
        }
    }

    @Test
    void aCallThatSendsNothingLeavesTheCountAlone() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(UNAVAILABLE)) {
            LexqClient client = client(lexq).retries(false).build();
            for (int call = 0; call < Contract.BREAKER_THRESHOLD - 1; call++) {
                assertEquals(Reason.RESPONSE, reasonOf(client));
            }
            assertEquals(Reason.INVALID_INPUT,
                    errorOf(client.execute("group-1", Map.of("a", Double.NaN), FALLBACK)).reason());
            assertEquals(Reason.INVALID_INPUT, errorOf(client.execute("group-1",
                    ExecuteRequest.builder(Map.of()).idempotencyKey("").build(), FALLBACK)).reason());
            assertEquals(Reason.RESPONSE, reasonOf(client));
            assertEquals(Reason.BREAKER_OPEN, reasonOf(client));
        }
    }

    @Test
    void afterTheDefaultCooldownOneTrialGoesThroughWithItsRetriesWhileOtherCallsGetTheFallback() throws Exception {
        CountDownLatch trialStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        FakeLexq.Responder held = (exchange, server) -> {
            trialStarted.countDown();
            release.await(10, TimeUnit.SECONDS);
            UNAVAILABLE.respond(exchange, server);
        };
        FakeLexq.Responder[] answers = new FakeLexq.Responder[Contract.BREAKER_THRESHOLD + 2];
        for (int i = 0; i < Contract.BREAKER_THRESHOLD; i++) {
            answers[i] = UNAVAILABLE;
        }
        answers[Contract.BREAKER_THRESHOLD] = held;
        answers[Contract.BREAKER_THRESHOLD + 1] = decision();
        try (FakeLexq lexq = FakeLexq.start(answers)) {
            LexqClient client = client(lexq).build();
            for (int call = 0; call < Contract.BREAKER_THRESHOLD; call++) {
                client.execute("group-1", ExecuteRequest.builder(Map.of()).retries(false).build(), FALLBACK);
            }
            assertEquals(Reason.BREAKER_OPEN, reasonOf(client));
            now.addAndGet(TimeUnit.MILLISECONDS.toNanos(Contract.BREAKER_COOLDOWN_MS) - 1);
            assertEquals(Reason.BREAKER_OPEN, reasonOf(client));
            now.addAndGet(1);
            CompletableFuture<ExecuteResult<String>> trial = client.executeAsync("group-1", Map.of(), FALLBACK);
            assertTrue(trialStarted.await(5, TimeUnit.SECONDS));
            // While the trial runs, other calls still get the fallback.
            assertEquals(Reason.BREAKER_OPEN, reasonOf(client));
            release.countDown();
            // The trial's first attempt got a 503, and its retry got the decision.
            decisionOf(trial.get(5, TimeUnit.SECONDS));
            assertEquals(Contract.BREAKER_THRESHOLD + 2, lexq.received.size());
            // The trial closed the breaker.
            decisionOf(client.execute("group-1", Map.of(), FALLBACK));
        }
    }

    @Test
    void aTrialThatFailsOpensTheBreakerAgainAndACallThatFailsBeforeSendingLeavesTheTrialToTheNext() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(UNAVAILABLE)) {
            LexqClient client = client(lexq).retries(false).breakerCooldown(Duration.ofSeconds(1)).build();
            for (int call = 0; call < Contract.BREAKER_THRESHOLD; call++) {
                client.execute("group-1", Map.of(), FALLBACK);
            }
            now.addAndGet(TimeUnit.SECONDS.toNanos(1));
            // This call sends nothing, so the trial is still free.
            assertEquals(Reason.INVALID_INPUT,
                    errorOf(client.execute("group-1", Map.of("a", Double.NaN), FALLBACK)).reason());
            assertEquals(Reason.RESPONSE, reasonOf(client));
            assertEquals(Contract.BREAKER_THRESHOLD + 1, lexq.received.size());
            // The trial failed, so the breaker is open for another cool-down.
            assertEquals(Reason.BREAKER_OPEN, reasonOf(client));
            now.addAndGet(TimeUnit.SECONDS.toNanos(1) - 1);
            assertEquals(Reason.BREAKER_OPEN, reasonOf(client));
            now.addAndGet(1);
            assertEquals(Reason.RESPONSE, reasonOf(client));
        }
    }

    @Test
    void aCallWhoseDeadlineRunsOutBeforeItsFirstAttemptLeavesTheCountAndTheTrialToTheNextCall() throws Exception {
        Connections connections = new Connections(HttpClient::newHttpClient, now::get, Runnable::run, Runnable::run);
        Breaker breaker = new Breaker(1, 1, now::get);
        LexqException early = endedBeforeItsFirstAttempt(connections, breaker, breaker.admit());
        assertEquals(Reason.DEADLINE, early.reason());
        assertEquals(List.of(), early.attempts());
        // With a threshold of 1, a counted call would have opened the breaker.
        assertEquals(Breaker.Permit.CLOSED, breaker.admit());
        breaker.record(Breaker.Permit.CLOSED, true);
        now.addAndGet(1);
        Breaker.Permit trial = breaker.admit();
        assertEquals(Breaker.Permit.TRIAL, trial);
        endedBeforeItsFirstAttempt(connections, breaker, trial);
        // The breaker did not open again, so the next call is the trial.
        assertEquals(Breaker.Permit.TRIAL, breaker.admit());
    }

    /**
     * Runs a call that has no time for its first attempt. A 1 ns deadline through the client does
     * not always do that: when the clock has not moved since the call began, the first attempt still
     * gets that nanosecond.
     */
    private static LexqException endedBeforeItsFirstAttempt(Connections connections, Breaker breaker,
            Breaker.Permit permit) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:1/"));
        Call call = new Call(connections, request, new byte[0], "key-1", Duration.ZERO, 0, 1, true, breaker, permit);
        call.start();
        return (LexqException) call.ending.get(5, TimeUnit.SECONDS);
    }

    @Test
    void eachClientHasItsOwnBreaker() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(UNAVAILABLE)) {
            LexqClient first = client(lexq).retries(false).build();
            LexqClient second = client(lexq).retries(false).build();
            for (int call = 0; call < Contract.BREAKER_THRESHOLD; call++) {
                first.execute("group-1", Map.of(), FALLBACK);
            }
            assertEquals(Reason.BREAKER_OPEN, reasonOf(first));
            assertEquals(Reason.RESPONSE, reasonOf(second));
        }
    }

    @Test
    void theClientCanTurnTheBreakerOff() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(UNAVAILABLE)) {
            LexqClient client = client(lexq).retries(false).breaker(false).build();
            for (int call = 0; call < 3 * Contract.BREAKER_THRESHOLD; call++) {
                assertEquals(Reason.RESPONSE, reasonOf(client));
            }
        }
    }

    @Test
    void aThresholdBelowOneThrows() {
        for (int threshold : List.of(0, -1, Integer.MIN_VALUE)) {
            assertThrows(IllegalArgumentException.class,
                    () -> LexqClient.builder(FakeLexq.API_KEY).breakerThreshold(threshold));
        }
    }
}
