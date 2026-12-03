package io.lexq.sdk;

import static io.lexq.sdk.FakeLexq.FALLBACK;
import static io.lexq.sdk.FakeLexq.decision;
import static io.lexq.sdk.FakeLexq.decisionOf;
import static io.lexq.sdk.FakeLexq.error;
import static io.lexq.sdk.FakeLexq.errorOf;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Safeguard 2 in spec/SPEC.md: retry with the same Idempotency-Key and the same bytes. */
class RetryTest {

    private static final FakeLexq.Responder UNAVAILABLE = FakeLexq.text(503, "<html>Service Unavailable</html>");

    /** Calls a server that answers with the responders, and returns the server after the call. */
    private static FakeLexq called(FakeLexq.Responder... responders) throws Exception {
        FakeLexq lexq = FakeLexq.start(responders);
        try {
            lexq.client().attemptTimeout(Duration.ofMillis(200)).breaker(false).build().execute("group-1", Map.of(),
                    FALLBACK);
            return lexq;
        } finally {
            lexq.close();
        }
    }

    private static long millisBetween(FakeLexq.Received first, FakeLexq.Received second) {
        return (second.atNanos() - first.atNanos()) / 1_000_000;
    }

    @Test
    void everyAttemptOfACallSendsTheSameIdempotencyKeyAndTheSameBytes() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(UNAVAILABLE, UNAVAILABLE, decision())) {
            ExecuteRequest request = ExecuteRequest.builder(Map.of("amount", 0.1, "list", List.of(1, 2)))
                    .idempotencyKey("order-12345").build();
            decisionOf(lexq.client().build().execute("group-1", request, FALLBACK));
            assertEquals(3, lexq.received.size());
            for (FakeLexq.Received received : lexq.received) {
                assertEquals("order-12345", received.header("Idempotency-Key"));
                assertArrayEquals(lexq.received.get(0).body(), received.body());
            }
        }
    }

    @Test
    void withoutAKeyTheClientGeneratesOnePerCallAndUsesItForEveryAttempt() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(UNAVAILABLE, decision(), UNAVAILABLE, decision())) {
            LexqClient client = lexq.client().build();
            decisionOf(client.execute("group-1", Map.of(), FALLBACK));
            decisionOf(client.execute("group-1", Map.of(), FALLBACK));
            List<String> keys = lexq.received.stream().map(received -> received.header("Idempotency-Key")).toList();
            assertEquals(keys.get(0), keys.get(1));
            assertEquals(keys.get(2), keys.get(3));
            assertNotEquals(keys.get(0), keys.get(2));
            assertEquals(keys.get(0), UUID.fromString(keys.get(0)).toString());
        }
    }

    @Test
    void aKeyTheClientGeneratesReachesTheFallbacksErrorSoTheCallCanBeRepeatedWithIt() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(error(400, "P-015"))) {
            LexqException error = errorOf(lexq.client().build().execute("group-1", Map.of(), FALLBACK));
            assertEquals(Optional.of(lexq.received.get(0).header("Idempotency-Key")), error.idempotencyKey());
        }
    }

    @Test
    void aCallersKeyIsSentUnchangedEvenPastThe255CharactersLexqAccepts() throws Exception {
        String key = "k".repeat(Contract.IDEMPOTENCY_KEY_MAX_LENGTH + 45) + " ~!";
        try (FakeLexq lexq = FakeLexq.start(error(400, "I-003"))) {
            LexqException error = errorOf(lexq.client().build().execute("group-1",
                    ExecuteRequest.builder(Map.of()).idempotencyKey(key).build(), FALLBACK));
            assertEquals(key, lexq.received.get(0).header("Idempotency-Key"));
            assertEquals(Optional.of("I-003"), error.errorCode());
            assertEquals(Optional.of(key), error.idempotencyKey());
            assertEquals(1, lexq.received.size());
        }
    }

    @Test
    void aTimeoutAConnectionThatBreaksAnd502503And504AreRetried() throws Exception {
        List<FakeLexq.Responder> failures = List.of(FakeLexq.hang(), FakeLexq.drop(), error(502, "X-1"),
                error(503, "X-1"), error(504, "X-1"), UNAVAILABLE);
        for (FakeLexq.Responder failure : failures) {
            FakeLexq lexq = called(failure, decision());
            assertEquals(2, lexq.received.size());
        }
    }

    @Test
    void aConnectionThatFailsIsRetriedOnce() throws Exception {
        LexqClient client = LexqClient.builder(FakeLexq.API_KEY)
                .baseUrl("http://127.0.0.1:" + FakeLexq.closedPort()).breaker(false).build();
        LexqException error = errorOf(client.execute("group-1", Map.of(), FALLBACK));
        assertEquals(Reason.CONNECTION, error.reason());
        assertEquals(2, error.attempts().size());
        assertTrue(error.getMessage().startsWith("Could not reach LexQ: java."), error.getMessage());
    }

    @Test
    void aTimeoutAConnectionThatBreaksA502AndA504ShareOneRetryPerCall() throws Exception {
        List<FakeLexq.Responder> maybeRun = List.of(FakeLexq.hang(), FakeLexq.drop(), error(502, "X-1"),
                error(504, "X-1"));
        for (FakeLexq.Responder first : maybeRun) {
            for (FakeLexq.Responder second : maybeRun) {
                assertEquals(2, called(first, second, decision()).received.size());
            }
        }
    }

    @Test
    void retriesAfterA503A429AndI002DoNotUseTheOneRetry() throws Exception {
        assertEquals(4, called(error(503, "X-1"), error(502, "X-1"), error(503, "X-1"), decision()).received.size());
        assertEquals(3, called(error(429, "C-007", Map.of("Retry-After", "0")), FakeLexq.hang(), decision())
                .received.size());
        assertEquals(3, called(error(409, Call.KEY_IN_USE), error(504, "X-1"), decision()).received.size());
        // Once a timeout has used the one retry, a 503 is still sent again, and a 502 then ends the call.
        try (FakeLexq lexq = FakeLexq.start(FakeLexq.hang(), error(503, "X-1"), error(502, "X-1"), decision())) {
            LexqException error = errorOf(lexq.client().attemptTimeout(Duration.ofMillis(200)).breaker(false).build()
                    .execute("group-1", Map.of(), FALLBACK));
            assertEquals(OptionalInt.of(502), error.status());
            assertEquals(3, error.attempts().size());
        }
    }

    @Test
    void a409WithI002IsRetriedAfterALongerWaitThanABackoff() throws Exception {
        FakeLexq lexq = called(error(409, Call.KEY_IN_USE), decision());
        assertEquals(2, lexq.received.size());
        long waited = millisBetween(lexq.received.get(0), lexq.received.get(1));
        assertTrue(waited >= Contract.KEY_IN_USE_WAIT.minMs(), "waited " + waited + " ms");
    }

    @Test
    void a429IsRetriedAfterRetryAfter() throws Exception {
        FakeLexq seconds = called(error(429, "C-007", Map.of("Retry-After", "1")), decision());
        assertEquals(2, seconds.received.size());
        long waited = millisBetween(seconds.received.get(0), seconds.received.get(1));
        assertTrue(waited >= 1000, "waited " + waited + " ms");

        // A date in the past asks for no wait.
        String past = DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
                .format(ZonedDateTime.now(ZoneOffset.UTC).minusHours(1));
        FakeLexq date = called(error(429, "C-007", Map.of("Retry-After", past)), decision());
        assertEquals(2, date.received.size());
        long dateWaited = millisBetween(date.received.get(0), date.received.get(1));
        assertTrue(dateWaited < Contract.RATE_LIMIT_WAIT.minMs(), "waited " + dateWaited + " ms");
    }

    @Test
    void a429WithoutRetryAfterIsRetriedAfterALongerWaitThanABackoff() throws Exception {
        for (Map<String, String> headers : List.of(Map.<String, String>of(), Map.of("Retry-After", "soon"))) {
            FakeLexq lexq = called(error(429, "C-007", headers), decision());
            assertEquals(2, lexq.received.size());
            long waited = millisBetween(lexq.received.get(0), lexq.received.get(1));
            assertTrue(waited >= Contract.RATE_LIMIT_WAIT.minMs(), "waited " + waited + " ms");
        }
    }

    @Test
    void a429IsNotRetriedWhenRetryAfterAsksForMoreTimeThanTheDeadlineHasLeft() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(error(429, "C-007", Map.of("Retry-After", "30")), decision())) {
            LexqClient client = lexq.client().build();
            long started = System.nanoTime();
            LexqException error = errorOf(client.execute("group-1",
                    ExecuteRequest.builder(Map.of()).deadline(Duration.ofSeconds(2)).build(), FALLBACK));
            long elapsedMillis = (System.nanoTime() - started) / 1_000_000;
            assertEquals(OptionalInt.of(429), error.status());
            assertEquals(1, lexq.received.size());
            assertTrue(elapsedMillis < 1000, "ended after " + elapsedMillis + " ms");
        }
    }

    @Test
    void theCodesThatTheRetryTableNeverRetriesAreNeverRetried() throws Exception {
        Map<String, Integer> never = Map.of(Call.KEY_SPENT, 409, Call.QUOTA_EXCEEDED, 403, Call.ACTION_FAILED, 500);
        for (Map.Entry<String, Integer> entry : never.entrySet()) {
            FakeLexq lexq = called(error(entry.getValue(), entry.getKey()), decision());
            assertEquals(1, lexq.received.size(), entry.getKey());
            // The code decides before the status, so a 503 with the code is not retried either.
            FakeLexq unavailable = called(error(503, entry.getKey()), decision());
            assertEquals(1, unavailable.received.size(), entry.getKey());
        }
    }

    @Test
    void a503WithACodeTheRetryTableDoesNotNameIsRetriedByItsStatus() throws Exception {
        assertEquals(2, called(error(503, "P-001"), decision()).received.size());
    }

    @Test
    void aCodeThatIsRetriedIsRetriedWhateverTheStatus() throws Exception {
        for (int status : List.of(400, 500)) {
            FakeLexq lexq = called(error(status, Call.KEY_IN_USE), decision());
            assertEquals(2, lexq.received.size());
            long waited = millisBetween(lexq.received.get(0), lexq.received.get(1));
            assertTrue(waited >= Contract.KEY_IN_USE_WAIT.minMs(), "waited " + waited + " ms");
        }
    }

    @Test
    void anyOtherAnswerIsNotRetried() throws Exception {
        for (FakeLexq.Responder answer : List.of(error(400, "P-015"), error(401, "A-001"), error(404, "P-001"),
                error(500, "X-1"), FakeLexq.text(500, "<html>Error</html>"), error(501, "X-1"),
                FakeLexq.json(302, "{}", Map.of("Location", "/")), FakeLexq.json(200, "{\"result\":\"ERROR\"}"))) {
            assertEquals(1, called(answer, decision()).received.size());
        }
    }

    @Test
    void retriesStopAfterTheAttemptLimitEvenWhenTheDeadlineHasTimeLeft() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(UNAVAILABLE)) {
            LexqException error = errorOf(lexq.client().build().execute("group-1", Map.of(), FALLBACK));
            assertEquals(Contract.MAX_ATTEMPTS, lexq.received.size());
            assertEquals(Contract.MAX_ATTEMPTS, error.attempts().size());
            assertEquals(Reason.RESPONSE, error.reason());
        }
    }

    @Test
    void theClientOrACallCanTurnRetriesOffAndACallCanTurnThemOn() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(UNAVAILABLE)) {
            errorOf(lexq.client().retries(false).build().execute("group-1", Map.of(), FALLBACK));
            assertEquals(1, lexq.received.size());
            errorOf(lexq.client().build().execute("group-1", ExecuteRequest.builder(Map.of()).retries(false).build(),
                    FALLBACK));
            assertEquals(2, lexq.received.size());
            errorOf(lexq.client().retries(false).build().execute("group-1",
                    ExecuteRequest.builder(Map.of()).retries(true).build(), FALLBACK));
            assertEquals(2 + Contract.MAX_ATTEMPTS, lexq.received.size());
        }
    }

    @Test
    void everyCodeTheClientBranchesOnIsAnErrorCodeOfValuesJson() throws Exception {
        Map<?, ?> values = (Map<?, ?>) JsonReader.read(Files.readAllBytes(Path.of("spec/values.json")));
        Set<Object> codes = new HashSet<>();
        for (Object entry : (List<?>) values.get("errorCodes")) {
            codes.add(((Map<?, ?>) entry).get("code"));
        }
        for (String code : List.of(Call.KEY_IN_USE, Call.KEY_SPENT, Call.QUOTA_EXCEEDED, Call.ACTION_FAILED)) {
            assertTrue(codes.contains(code), code);
        }
    }
}
