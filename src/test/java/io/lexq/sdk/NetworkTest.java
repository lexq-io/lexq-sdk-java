package io.lexq.sdk;

import static io.lexq.sdk.FakeLexq.FALLBACK;
import static io.lexq.sdk.FakeLexq.decisionOf;
import static io.lexq.sdk.FakeLexq.errorOf;
import static io.lexq.sdk.FakeNetwork.REFUSED;
import static io.lexq.sdk.FakeNetwork.TOO_LARGE;
import static io.lexq.sdk.FakeNetwork.UNANSWERED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Delayed;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** What calls get while connections are lost, full, or opening, and after an {@code HttpClient} has shut down. */
class NetworkTest {
    /** Longer than the second of silence after which a connection seems lost when an attempt ends without an answer. */
    private static final Duration ATTEMPT = Duration.ofSeconds(2);

    @Test
    void everyCallAfterTheOpenConnectionsAreLostGetsADecision() throws Exception {
        for (boolean http2 : List.of(true, false)) {
            for (FakeNetwork.Loss loss : FakeNetwork.Loss.values()) {
                try (FakeNetwork lexq = new FakeNetwork(http2)) {
                    // On a slow machine, a shorter attempt can take a fiftieth of its time to reach a connection that is
                    // open, and then getting no answer proves nothing.
                    LexqClient client = lexq.client(options -> options.attemptTimeout(Duration.ofSeconds(5)));
                    decisionOf(client.execute("group-1", Map.of(), FALLBACK));
                    for (int round = 0; round < 5; round++) {
                        lexq.answerOnceAllWait(20);
                        decisions(client, 20);
                    }
                    lexq.lose(loss);
                    decisions(client, 10);
                }
            }
        }
    }

    @Test
    void aRetryOverHttp11TakesNoOtherConnectionThatMayBeLost() throws Exception {
        try (FakeNetwork lexq = new FakeNetwork(false)) {
            // This clock stands still, so only the retry itself can show that connections may be lost. On a slow machine,
            // it can take more than a second to open another one.
            LexqClient client = lexq.client(options -> options.attemptTimeout(Duration.ofSeconds(3)).nanoClock(() -> 0));
            lexq.answerOnceAllWait(5);
            decisions(client, 5);
            lexq.lose(FakeNetwork.Loss.SILENCE);
            decisionOf(client.execute("group-1", Map.of(), FALLBACK));
        }
    }

    @Test
    void aCallThatIsNotRetriedLeavesTheNextOneAConnectionThatWorks() throws Exception {
        for (boolean http2 : List.of(true, false)) {
            try (FakeNetwork lexq = new FakeNetwork(http2)) {
                // On a slow machine, a shorter call may have less time than it takes to open another connection.
                LexqClient client = lexq.client(options -> options.deadline(Duration.ofSeconds(5)).retries(false));
                lexq.answerOnceAllWait(5);
                decisions(client, 5);
                lexq.lose(FakeNetwork.Loss.SILENCE);
                assertEquals(Reason.DEADLINE, errorOf(client.execute("group-1", Map.of(), FALLBACK)).reason());
                decisionOf(client.execute("group-1", Map.of(), FALLBACK));
            }
        }
    }

    @Test
    void aCallerThatCancelsEveryCallGetsADecisionSoonAfterALoss() throws Exception {
        for (boolean http2 : List.of(true, false)) {
            try (FakeNetwork lexq = new FakeNetwork(http2)) {
                LexqClient client = lexq.client(options -> options);
                lexq.answerOnceAllWait(20);
                decisions(client, 20);
                lexq.lose(FakeNetwork.Loss.SILENCE);
                for (int canceled = 0; ; canceled++) {
                    assertTrue(canceled < 10, "every call was canceled");
                    CompletableFuture<ExecuteResult<String>> call =
                            client.executeAsync("group-1", Map.of(), FALLBACK);
                    try {
                        decisionOf(call.get(500, TimeUnit.MILLISECONDS));
                        break;
                    } catch (TimeoutException e) {
                        call.cancel(true);
                    }
                }
            }
        }
    }

    @Test
    void aConnectionThatOpensSlowlyAfterALossServesALaterCall() throws Exception {
        try (FakeNetwork lexq = new FakeNetwork(true)) {
            LexqClient client = lexq.client(options -> options.attemptTimeout(Duration.ofSeconds(1)).breaker(false));
            decisionOf(client.execute("group-1", Map.of(), FALLBACK));
            lexq.lose(FakeNetwork.Loss.SILENCE);
            // An attempt waits for it for three quarters of a second, and then tries the lost one again.
            lexq.opensAfterMillis = 1500;
            assertEquals(Reason.TIMEOUT, errorOf(client.execute("group-1", Map.of(), FALLBACK)).reason());
            // On a slow machine, it can take longer to open, so the next call may miss it.
            int calls = 1;
            while (client.execute("group-1", Map.of(), FALLBACK) instanceof FallbackResult<String>) {
                assertTrue(++calls < 10, "no call got a decision");
            }
        }
    }

    @Test
    void callsStayOnAConnectionThatAnswersAgainWhileNoOtherOpens() throws Exception {
        for (boolean http2 : List.of(true, false)) {
            for (boolean refuses : List.of(true, false)) {
                try (FakeNetwork lexq = new FakeNetwork(http2)) {
                    AtomicLong clock = new AtomicLong();
                    LexqClient client = lexq.client(options -> options.nanoClock(clock::get).retries(false)
                            .deadline(Duration.ofSeconds(2)));
                    // Over HTTP/1.1, each canceled call closes its connection, and the last one stays for the others.
                    lexq.answerOnceAllWait(3);
                    decisions(client, 3);
                    if (refuses) {
                        lexq.refuseConnections();
                    } else {
                        lexq.opensAfterMillis = -1;
                    }
                    int opened = lexq.opened.get();
                    for (int call = 1; call <= 2; call++) {
                        CompletableFuture<ExecuteResult<String>> unanswered =
                                client.executeAsync("group-1", UNANSWERED, FALLBACK);
                        lexq.awaitUnanswered(call);
                        clock.addAndGet(Connections.SILENCE_NANOS);
                        unanswered.cancel(true);
                        decisionOf(client.execute("group-1", Map.of(), FALLBACK));
                        // It tried a new connection first.
                        assertEquals(refuses ? opened : opened + call, lexq.opened.get());
                    }
                }
            }
        }
    }

    @Test
    void oneBrokenConnectionLeavesTheOthersInUseWhileNoOtherOpens() throws Exception {
        for (boolean refuses : List.of(true, false)) {
            try (FakeNetwork lexq = new FakeNetwork(false)) {
                LexqClient client = lexq.client(options -> options.attemptTimeout(ATTEMPT));
                lexq.answerOnceAllWait(5);
                decisions(client, 5);
                if (refuses) {
                    lexq.refuseConnections();
                } else {
                    lexq.opensAfterMillis = -1;
                }
                lexq.loseOne(FakeNetwork.Loss.RESET);
                for (int call = 0; call < 10; call++) {
                    decisionOf(client.execute("group-1", Map.of(), FALLBACK));
                }
            }
        }
    }

    @Test
    void callsMoveToAConnectionThatBringsADecisionAfterASilence() throws Exception {
        for (boolean ends : List.of(true, false)) {
            try (FakeNetwork lexq = new FakeNetwork(true)) {
                AtomicLong clock = new AtomicLong();
                LexqClient client = lexq.client(options -> options.nanoClock(clock::get));
                decisionOf(client.execute("group-1", Map.of(), FALLBACK));
                leaveUnanswered(lexq, client, clock, ends);
                for (int call = 0; call < 3; call++) {
                    decisionOf(client.execute("group-1", Map.of(), FALLBACK));
                    assertEquals(2, lexq.opened.get());
                }
            }
        }
    }

    @Test
    void callsGoBackFromAConnectionThatBringsAnError() throws Exception {
        try (FakeNetwork lexq = new FakeNetwork(true)) {
            AtomicLong clock = new AtomicLong();
            LexqClient client = lexq.client(options -> options.nanoClock(clock::get));
            decisionOf(client.execute("group-1", Map.of(), FALLBACK));
            leaveUnanswered(lexq, client, clock, true);
            lexq.newOnesBringErrors = true;
            assertEquals(Reason.RESPONSE, errorOf(client.execute("group-1", Map.of(), FALLBACK)).reason());
            for (int call = 0; call < 3; call++) {
                decisionOf(client.execute("group-1", Map.of(), FALLBACK));
            }
            assertEquals(2, lexq.opened.get());
        }
    }

    /** Lets the open connection seem lost: a call waits there for a second, or for longer when it does not end. */
    private static void leaveUnanswered(FakeNetwork lexq, LexqClient client, AtomicLong clock, boolean ends)
            throws Exception {
        CompletableFuture<ExecuteResult<String>> unanswered = client.executeAsync("group-1", UNANSWERED, FALLBACK);
        lexq.awaitUnanswered(1);
        clock.addAndGet(ends ? Connections.SILENCE_NANOS : Connections.LONG_SILENCE_NANOS);
        if (ends) {
            unanswered.cancel(true);
        }
    }

    @Test
    void anErrorFromLexqIsAnAnswerToo() throws Exception {
        try (FakeNetwork lexq = new FakeNetwork(true)) {
            // The clock moves by a second whenever the client reads it, so every attempt seems to wait that long. An attempt
            // with less time than a minute would seem to have waited for a connection.
            AtomicLong clock = new AtomicLong();
            LexqClient client = lexq.client(options -> options.deadline(Duration.ofMinutes(1)).retries(false)
                    .nanoClock(() -> clock.addAndGet(Connections.SILENCE_NANOS)));
            for (int call = 0; call < 10; call++) {
                assertEquals(400, errorOf(client.execute("group-1", REFUSED, FALLBACK)).status().orElseThrow());
            }
            assertEquals(1, lexq.opened.get());
        }
    }

    @Test
    void callsPastWhatOneConnectionTakesUseTwo() throws Exception {
        for (boolean retries : List.of(true, false)) {
            try (FakeNetwork lexq = new FakeNetwork(true)) {
                // On a slow machine, it can take a while until all requests have arrived. This clock stands still.
                LexqClient client = lexq.client(options -> options.retries(retries).nanoClock(() -> 0));
                decisionOf(client.execute("group-1", Map.of(), FALLBACK));
                // At first, one call opens the second connection, and one more waits for a place on the first.
                lexq.answerOnceAllWait(FakeNetwork.AT_ONCE + 1);
                decisions(client, FakeNetwork.AT_ONCE + 2);
                for (int more : new int[] {Connections.MAX_BEFORE_ANSWER, FakeNetwork.AT_ONCE}) {
                    lexq.answerOnceAllWait(FakeNetwork.AT_ONCE + more);
                    decisions(client, FakeNetwork.AT_ONCE + more);
                }
                assertEquals(2, lexq.opened.get());
            }
        }
    }

    @Test
    void callsPastWhatTwoConnectionsTakeWaitForTheirTurn() throws Exception {
        for (boolean retries : List.of(true, false)) {
            try (FakeNetwork lexq = new FakeNetwork(true)) {
                LexqClient client = lexq.client(options -> options.retries(retries).nanoClock(() -> 0));
                decisionOf(client.execute("group-1", Map.of(), FALLBACK));
                for (int wave = 0; wave < 2; wave++) {
                    decisions(client, 1000);
                }
                assertTrue(lexq.opened.get() <= 2, lexq.opened.get() + " connections");
            }
        }
    }

    @Test
    void aCallWaitsForAPlaceOnAFullConnectionWhileLexqIsLate() throws Exception {
        try (FakeNetwork lexq = new FakeNetwork(true)) {
            AtomicLong clock = new AtomicLong();
            LexqClient client = lexq.client(options -> options.retries(false).nanoClock(clock::get));
            decisionOf(client.execute("group-1", Map.of(), FALLBACK));
            List<CompletableFuture<ExecuteResult<String>>> unanswered = new ArrayList<>();
            for (int call = 0; call < FakeNetwork.AT_ONCE; call++) {
                unanswered.add(client.executeAsync("group-1", UNANSWERED, FALLBACK));
            }
            lexq.awaitUnanswered(FakeNetwork.AT_ONCE);
            clock.addAndGet(Connections.ANSWERING_NANOS);
            CompletableFuture<ExecuteResult<String>> call = client.executeAsync("group-1", Map.of(), FALLBACK);
            // It asks whether a place is free at least twice in this time.
            assertThrows(TimeoutException.class, () -> call.get(500, TimeUnit.MILLISECONDS));
            unanswered.get(0).cancel(true);
            decisionOf(call.join());
            assertEquals(1, lexq.opened.get());
        }
    }

    @Test
    void asManyCallsAsOneConnectionTakesShareIt() throws Exception {
        try (FakeNetwork lexq = new FakeNetwork(true)) {
            LexqClient client = lexq.client(options -> options.retries(false));
            decisionOf(client.execute("group-1", Map.of(), FALLBACK));
            lexq.answerOnceAllWait(FakeNetwork.AT_ONCE);
            decisions(client, FakeNetwork.AT_ONCE);
            assertEquals(1, lexq.opened.get());
        }
    }

    @Test
    void callsOneAfterAnotherShareOneConnection() throws Exception {
        for (boolean http2 : List.of(true, false)) {
            try (FakeNetwork lexq = new FakeNetwork(http2)) {
                LexqClient client = lexq.client(options -> options);
                for (int call = 0; call < 120; call++) {
                    decisionOf(client.execute("group-1", Map.of(), FALLBACK));
                }
                assertEquals(1, lexq.opened.get());
            }
        }
    }

    @Test
    void theBreakerOpensWhileTheFirstCallsStillWaitForALexqThatHangs() throws Exception {
        try (FakeNetwork lexq = new FakeNetwork(true)) {
            AtomicLong clock = new AtomicLong();
            LexqClient client = lexq.client(options -> options.nanoClock(clock::get));
            decisionOf(client.execute("group-1", Map.of(), FALLBACK));
            List<CompletableFuture<ExecuteResult<String>>> first = new ArrayList<>();
            for (int call = 0; call < FakeNetwork.AT_ONCE; call++) {
                first.add(client.executeAsync("group-1", UNANSWERED, FALLBACK));
            }
            lexq.awaitUnanswered(FakeNetwork.AT_ONCE);
            clock.addAndGet(Connections.SILENCE_NANOS);
            for (int call = 0; call < Connections.MAX_TRIALS; call++) {
                first.add(client.executeAsync("group-1", UNANSWERED, FALLBACK));
            }
            lexq.awaitUnanswered(FakeNetwork.AT_ONCE + Connections.MAX_TRIALS);
            for (int call = 0; call < Contract.BREAKER_THRESHOLD; call++) {
                assertEquals(Reason.CONNECTION, errorOf(client.execute("group-1", UNANSWERED, FALLBACK)).reason());
            }
            assertEquals(Reason.BREAKER_OPEN, errorOf(client.execute("group-1", UNANSWERED, FALLBACK)).reason());
            assertTrue(first.stream().noneMatch(CompletableFuture::isDone));
        }
    }

    @Test
    void aConnectionGoesOnOpeningForTheNextCallAfterItsOwnHasEnded() throws Exception {
        try (FakeNetwork lexq = new FakeNetwork(true)) {
            lexq.opensAfterMillis = 500;
            LexqClient client = lexq.client(options -> options.deadline(Duration.ofMillis(100)));
            assertEquals(Reason.DEADLINE, errorOf(client.execute("group-1", Map.of(), FALLBACK)).reason());
            assertTrue(lexq.resets.tryAcquire(10, TimeUnit.SECONDS), "the connection did not open");
            // The body of a call that has ended is not sent, so LexQ runs no decision that no one waits for.
            assertEquals(0, lexq.asked.get());
            ExecuteRequest patient = ExecuteRequest.builder(Map.of()).deadline(Duration.ofSeconds(10)).build();
            decisionOf(client.execute("group-1", patient, FALLBACK));
            assertEquals(1, lexq.opened.get());
        }
    }

    @Test
    void aConnectionThatDoesNotOpenIsGivenUpTenSecondsAfterItsCallHasEnded() throws Exception {
        try (FakeNetwork lexq = new FakeNetwork(true)) {
            lexq.opensAfterMillis = -1;
            LexqClient client = lexq.client(options -> options.deadline(Duration.ofMillis(100)));
            long start = System.nanoTime();
            assertEquals(Reason.DEADLINE, errorOf(client.execute("group-1", Map.of(), FALLBACK)).reason());
            assertEquals(0, lexq.givenUp.availablePermits());
            // Runs what is due ten seconds after the call has ended now, however long it took to get here.
            long tenSeconds = TimeUnit.SECONDS.toNanos(10);
            Call.TIMERS.getQueue().stream().filter(task -> {
                long delay = ((Delayed) task).getDelay(TimeUnit.NANOSECONDS);
                return delay <= tenSeconds && System.nanoTime() + delay - start >= tenSeconds;
            }).toList().forEach(Runnable::run);
            assertTrue(lexq.givenUp.tryAcquire(5, TimeUnit.SECONDS), "the connection is still open");
        }
    }

    @Test
    void aLaterHttpClientUsesTheProxiesThatTheJvmHadAtTheStart() throws Exception {
        ProxySelector before = ProxySelector.getDefault();
        try (FakeNetwork lexq = new FakeNetwork(true)) {
            AtomicLong clock = new AtomicLong();
            LexqClient client = lexq.client(options -> options.nanoClock(clock::get).retries(false));
            decisionOf(client.execute("group-1", Map.of(), FALLBACK));
            leaveUnanswered(lexq, client, clock, true);
            ProxySelector.setDefault(ProxySelector.of(new InetSocketAddress("127.0.0.1", FakeLexq.closedPort())));
            decisionOf(client.execute("group-1", Map.of(), FALLBACK));
            assertEquals(2, lexq.opened.get());
        } finally {
            ProxySelector.setDefault(before);
        }
    }

    @Test
    void aClientStartsInAJvmWithoutAProxySelector() throws Exception {
        ProxySelector before = ProxySelector.getDefault();
        try (FakeNetwork lexq = new FakeNetwork(true)) {
            ProxySelector.setDefault(null);
            decisionOf(lexq.client(options -> options).execute("group-1", Map.of(), FALLBACK));
        } finally {
            ProxySelector.setDefault(before);
        }
    }

    @Test
    void callsGetADecisionAfterTheHttpClientHasShutDown() throws Exception {
        for (boolean http2 : List.of(true, false)) {
            try (FakeNetwork lexq = new FakeNetwork(http2)) {
                AtomicBoolean full = new AtomicBoolean();
                AtomicInteger clients = new AtomicInteger();
                Connections connections = new Connections(() -> {
                    boolean first = clients.incrementAndGet() == 1;
                    return HttpClient.newBuilder().sslContext(FakeNetwork.TLS).executor(task -> {
                        // An error on the thread of the HttpClient itself shuts the HttpClient down.
                        if (first && full.get() && Thread.currentThread().getName().endsWith("SelectorManager")) {
                            throw new OutOfMemoryError("Java heap space");
                        }
                        Call.onWorker(task);
                    }).build();
                }, System::nanoTime, Call::startAttempt, Call::afterALook);
                assertInstanceOf(DecisionResult.class, call(connections, lexq.baseUrl()));
                full.set(true);
                // Both attempts of this call may use the HttpClient that shuts down.
                call(connections, lexq.baseUrl());
                for (int call = 0; call < 3; call++) {
                    assertInstanceOf(DecisionResult.class, call(connections, lexq.baseUrl()));
                }
                assertEquals(2, clients.get());
            }
        }
    }

    @Test
    void aBodyThatIsTooLargeKeepsItsStatusAndTheConnectionOverHttp2() throws Exception {
        try (FakeNetwork lexq = new FakeNetwork(true)) {
            LexqClient client = lexq.client(options -> options);
            for (int call = 0; call < 5; call++) {
                LexqException error = errorOf(client.execute("group-1", TOO_LARGE, FALLBACK));
                assertEquals("LexQ answered 200 with a body larger than " + Contract.MAX_RESPONSE_BYTES + " bytes",
                        error.getMessage());
                assertEquals(1, error.attempts().size());
            }
            assertTrue(lexq.resets.tryAcquire(5, 10, TimeUnit.SECONDS), "the client left a request open");
            decisionOf(client.execute("group-1", Map.of(), FALLBACK));
            assertEquals(1, lexq.opened.get());
        }
    }

    @Test
    void theRestOfABodyThatIsTooLargeEndsOnlyAfterTheResponseHasArrived() {
        for (boolean declared : List.of(true, false)) {
            BoundedBody reader = new BoundedBody();
            HttpResponse.BodySubscriber<byte[]> body = reader.apply(new HttpResponse.ResponseInfo() {
                @Override
                public int statusCode() {
                    return 200;
                }

                @Override
                public HttpHeaders headers() {
                    String length = String.valueOf(Contract.MAX_RESPONSE_BYTES + 1);
                    return HttpHeaders.of(declared ? Map.of("content-length", List.of(length)) : Map.of(),
                            (name, value) -> true);
                }

                @Override
                public HttpClient.Version version() {
                    return HttpClient.Version.HTTP_2;
                }
            });
            AtomicBoolean canceled = new AtomicBoolean();
            body.onSubscribe(new Flow.Subscription() {
                @Override
                public void request(long items) {
                }

                @Override
                public void cancel() {
                    canceled.set(true);
                }
            });
            if (!declared) {
                body.onNext(List.of(ByteBuffer.allocate(Contract.MAX_RESPONSE_BYTES + 1)));
            }
            assertNull(body.getBody().toCompletableFuture().getNow(new byte[0]));
            assertFalse(canceled.get());
            reader.stop();
            assertTrue(canceled.get());
        }
    }

    /** Makes the calls at the same time and checks that every one gets a decision. */
    private static void decisions(LexqClient client, int calls) {
        List<CompletableFuture<ExecuteResult<String>>> results = new ArrayList<>();
        for (int call = 0; call < calls; call++) {
            results.add(client.executeAsync("group-1", Map.of(), FALLBACK));
        }
        for (CompletableFuture<ExecuteResult<String>> result : results) {
            decisionOf(result.join());
        }
    }

    /** Makes one call over the connections, without a breaker, and returns how it ended. */
    private static Object call(Connections connections, String baseUrl) throws Exception {
        long deadline = Duration.ofSeconds(15).toNanos();
        Call call = new Call(connections, HttpRequest.newBuilder(URI.create(baseUrl)), JsonWriter.body(Map.of(), null),
                "key-1", Duration.ofNanos(deadline), deadline, ATTEMPT.toNanos(), true, null, Breaker.Permit.CLOSED);
        call.start();
        return call.ending.get(20, TimeUnit.SECONDS);
    }
}
