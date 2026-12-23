package io.lexq.sdk;

import static io.lexq.sdk.FakeLexq.FALLBACK;
import static io.lexq.sdk.FakeLexq.decision;
import static io.lexq.sdk.FakeLexq.decisionOf;
import static io.lexq.sdk.FakeLexq.error;
import static io.lexq.sdk.FakeLexq.errorOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/** Safeguard 4 and Errors in spec/SPEC.md: every call requires a fallback and uses it on every failure. */
class FallbackTest {

    /** Whether the source compiles against the client's classes. */
    private static boolean compiles(String body) throws Exception {
        String source = "import io.lexq.sdk.*;\nimport java.util.Map;\nclass Caller {\n"
                + "    void call(LexqClient lexq) {\n        " + body + "\n    }\n}\n";
        return TestCompiler.errors("Caller", source).isEmpty();
    }

    @Test
    void aCallWithoutAFallbackDoesNotCompile() throws Exception {
        // Each call compiles with a fallback, so the calls without one fail for that reason alone.
        for (String call : List.of("lexq.execute(\"group-1\", Map.of()%s);",
                "lexq.executeAsync(\"group-1\", Map.of()%s);",
                "lexq.execute(\"group-1\", ExecuteRequest.builder(Map.of()).build()%s);",
                "lexq.executeAsync(\"group-1\", ExecuteRequest.builder(Map.of()).build()%s);")) {
            assertTrue(compiles(String.format(call, ", error -> \"fallback\"")), call);
            assertFalse(compiles(String.format(call, "")), call);
        }
    }

    @Test
    void aCallGetsADecisionWhileNoWorkerCanStartAndAfterwards() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(decision())) {
            LexqClient client = lexq.client().build();
            decisionOf(client.execute("group-1", Map.of(), FALLBACK));
            withoutNewThreads((ThreadPoolExecutor) Call.WORKERS, () -> {
                decisionOf(client.execute("group-1", Map.of(), FALLBACK));
                decisionOf(client.executeAsync("group-1", Map.of(), FALLBACK).join());
                Call.onWorker(() -> {
                    throw new IllegalStateException("The JDK's HTTP client must not see this");
                });
            });
            decisionOf(client.execute("group-1", Map.of(), FALLBACK));
        }
    }

    @Test
    void attemptsThatNoWorkerCanStartDoNotStartInsideEachOther() throws Exception {
        List<String> steps = new ArrayList<>();
        withoutNewThreads((ThreadPoolExecutor) Call.WORKERS, () -> {
            for (String name : List.of("a", "b")) {
                Call.startAttempt(() -> {
                    Call.startAttempt(() -> steps.add(name + "2"));
                    Call.startAttempt(() -> steps.add(name + "3"));
                    steps.add(name + "1");
                });
            }
        });
        assertEquals(List.of("a1", "a2", "a3", "b1", "b2", "b3"), steps);
    }

    @Test
    void aCallUsesItsFallbackAndSendsNothingWhenNoTimerCanStart() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(decision())) {
            LexqClient client = lexq.client().breakerThreshold(1).build();
            withoutNewThreads(Call.TIMERS, () -> {
                for (ExecuteResult<String> result : List.of(client.execute("group-1", Map.of(), FALLBACK),
                        client.executeAsync("group-1", Map.of(), FALLBACK).join())) {
                    LexqException error = errorOf(result);
                    assertEquals(Reason.CONNECTION, error.reason());
                    assertEquals("Could not reach LexQ: java.lang.OutOfMemoryError", error.getMessage());
                    assertEquals(List.of(), error.attempts());
                }
            });
            assertEquals(List.of(), lexq.received);
            decisionOf(client.execute("group-1", Map.of(), FALLBACK));
        }
    }

    @Test
    void aCallThatMeetsADefectInTheClientThrowsItInsteadOfWaiting() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(decision())) {
            AtomicBoolean broken = new AtomicBoolean();
            LexqClient client = lexq.client().breaker(false).nanoClock(() -> {
                if (broken.get()) {
                    throw new IllegalStateException("no clock");
                }
                return System.nanoTime();
            }).build();
            broken.set(true);
            assertEquals("no clock", assertThrows(IllegalStateException.class,
                    () -> client.execute("group-1", Map.of(), FALLBACK)).getMessage());
            CompletableFuture<ExecuteResult<String>> result = client.executeAsync("group-1", Map.of(), FALLBACK);
            ExecutionException thrown = assertThrows(ExecutionException.class, () -> result.get(10, TimeUnit.SECONDS));
            assertEquals("no clock", assertInstanceOf(IllegalStateException.class, thrown.getCause()).getMessage());
            assertEquals(List.of(), lexq.received);
        }
    }

    @Test
    void aFutureThatCannotBeFailedForLackOfMemoryIsFailedLater() {
        AtomicInteger tries = new AtomicInteger();
        CompletableFuture<Object> result = new CompletableFuture<>() {
            @Override
            public boolean completeExceptionally(Throwable thrown) {
                if (tries.incrementAndGet() < 3) {
                    throw new OutOfMemoryError("Java heap space");
                }
                return super.completeExceptionally(thrown);
            }
        };
        LexqClient.fail(result, new IllegalStateException("the fallback failed"));
        assertTrue(result.isCompletedExceptionally());
        assertEquals(3, tries.get());
    }

    /** Makes the calls while the pool cannot start a thread, as when the process has all it may have. */
    private static void withoutNewThreads(ThreadPoolExecutor pool, Runnable calls) throws Exception {
        ThreadFactory threads = pool.getThreadFactory();
        long idle = pool.getKeepAliveTime(TimeUnit.NANOSECONDS);
        pool.setKeepAliveTime(1, TimeUnit.MILLISECONDS);
        try {
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (pool.getPoolSize() > 0) {
                assertTrue(System.nanoTime() < until, "a thread of the pool did not end");
                // Calls of other tests may have left timers, and the pool keeps a thread until the last one is due.
                pool.getQueue().clear();
                Thread.sleep(1);
            }
            pool.setThreadFactory(task -> {
                throw new OutOfMemoryError("unable to create native thread");
            });
            calls.run();
        } catch (OutOfMemoryError thrown) {
            // JUnit stops the whole run when a test throws this error.
            throw new AssertionError("a call threw the error instead of handling it");
        } finally {
            pool.setThreadFactory(threads);
            pool.setKeepAliveTime(idle, TimeUnit.NANOSECONDS);
        }
    }

    @Test
    void aLexqErrorThatIsNotRetriedUsesTheFallbackToo() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(error(400, "P-015"))) {
            ExecuteResult<String> result = lexq.client().build().execute("group-1", Map.of(), FALLBACK);
            FallbackResult<String> fallback = assertInstanceOf(FallbackResult.class, result);
            assertEquals(Source.FALLBACK, fallback.source());
            assertEquals("fallback", fallback.value());
            assertEquals(Optional.of("P-015"), fallback.error().errorCode());
        }
    }

    @Test
    void theErrorNamesTheReasonListsEveryAttemptAndCarriesTheKeyTheCallUsed() throws Exception {
        FakeLexq.Responder unavailable = FakeLexq.text(503, "<html>Service Unavailable</html>");
        try (FakeLexq lexq = FakeLexq.start(unavailable, error(503, "X-1"), error(400, "P-015"))) {
            LexqException error = errorOf(lexq.client().build().execute("group-1",
                    ExecuteRequest.builder(Map.of()).idempotencyKey("order-1").build(), FALLBACK));
            assertEquals(Reason.RESPONSE, error.reason());
            assertEquals(OptionalInt.of(400), error.status());
            assertEquals(Optional.of("P-015"), error.errorCode());
            assertEquals(Optional.of("order-1"), error.idempotencyKey());
            List<Attempt> attempts = error.attempts();
            assertEquals(3, attempts.size());
            assertEquals(OptionalInt.of(503), attempts.get(0).status());
            assertEquals(Optional.empty(), attempts.get(0).errorCode());
            assertEquals(Optional.of("X-1"), attempts.get(1).errorCode());
            assertEquals(Optional.of("P-015"), attempts.get(2).errorCode());
            for (Attempt attempt : attempts) {
                assertEquals(Attempt.Outcome.RESPONSE, attempt.outcome());
                assertFalse(attempt.duration().isNegative());
            }
            assertThrows(UnsupportedOperationException.class, () -> error.attempts().clear());
        }
    }

    @Test
    void whenTheFallbackThrowsTheCallThrowsThatException() throws Exception {
        IllegalStateException thrown = new IllegalStateException("from the fallback");
        Function<LexqException, String> failing = error -> {
            throw thrown;
        };
        try (FakeLexq lexq = FakeLexq.start(error(400, "P-015"))) {
            LexqClient client = lexq.client().build();
            assertSame(thrown, assertThrows(IllegalStateException.class,
                    () -> client.execute("group-1", Map.of(), failing)));
            ExecutionException failed = assertThrows(ExecutionException.class,
                    () -> client.executeAsync("group-1", Map.of(), failing).get(5, TimeUnit.SECONDS));
            assertSame(thrown, failed.getCause());
        }
    }

    @Test
    void theResultSaysWhetherItIsLexqsDecisionOrTheFallbacksValue() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(decision(), error(400, "P-015"))) {
            LexqClient client = lexq.client().build();
            ExecuteResult<String> decided = client.execute("group-1", Map.of(), FALLBACK);
            assertEquals(Source.LEXQ, decided.source());
            assertInstanceOf(DecisionResult.class, decided);
            ExecuteResult<String> fellBack = client.execute("group-1", Map.of(), FALLBACK);
            assertEquals(Source.FALLBACK, fellBack.source());
            assertInstanceOf(FallbackResult.class, fellBack);
        }
    }

    @Test
    void aFallbackMayReturnNull() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(error(400, "P-015"))) {
            Function<LexqException, String> none = error -> null;
            ExecuteResult<String> result = lexq.client().build().execute("group-1", Map.of(), none);
            assertNull(((FallbackResult<String>) result).value());
        }
    }

    @Test
    void aValueTheClientDoesNotSendGoesToTheFallbackAsInvalidInputAndNothingIsSent() throws Exception {
        Map<String, Object> deep = new LinkedHashMap<>();
        Map<String, Object> level = deep;
        for (int i = 2; i <= Contract.MAX_REQUEST_NESTING_DEPTH; i++) {
            Map<String, Object> next = new LinkedHashMap<>();
            level.put("a", next);
            level = next;
        }
        Map<Object, Object> numberKey = new LinkedHashMap<>();
        numberKey.put(1, "a");
        List<Map<String, ?>> refused = List.of(Map.of("a", Double.NaN), Map.of("a", Float.POSITIVE_INFINITY),
                Map.of("a", Set.of(1)), Map.of("a", Instant.EPOCH), Map.of("a", new int[] {1}),
                Map.of("a", numberKey), Map.of("deep", deep));
        try (FakeLexq lexq = FakeLexq.start(decision())) {
            LexqClient client = lexq.client().build();
            for (Map<String, ?> facts : refused) {
                LexqException error = errorOf(client.execute("group-1", facts, FALLBACK));
                assertEquals(Reason.INVALID_INPUT, error.reason(), error.getMessage());
                assertInstanceOf(IllegalArgumentException.class, error.getCause());
                assertEquals(error.getCause().getMessage(), error.getMessage());
                assertTrue(error.idempotencyKey().isPresent());
                assertEquals(List.of(), error.attempts());
                LexqException asContexts = errorOf(client.execute("group-1",
                        ExecuteRequest.builder(Map.of()).contexts(facts).build(), FALLBACK));
                assertEquals(Reason.INVALID_INPUT, asContexts.reason());
            }
            assertEquals(0, lexq.received.size());
            // One level less goes out.
            decisionOf(client.execute("group-1", (Map<String, ?>) deep.get("a"), FALLBACK));
        }
    }

    @Test
    void whenTheIdempotencyKeyIsWhyNothingWasSentTheErrorLeavesTheKeyOut() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(decision())) {
            LexqClient client = lexq.client().build();
            for (String key : List.of("", " order-1", "order-1 ", "order\n1", "order\t1", "order-€1", "order\u007f1")) {
                LexqException error = errorOf(client.execute("group-1",
                        ExecuteRequest.builder(Map.of()).idempotencyKey(key).build(), FALLBACK));
                assertEquals(Reason.INVALID_INPUT, error.reason());
                assertEquals(Optional.empty(), error.idempotencyKey());
                assertInstanceOf(IllegalArgumentException.class, error.getCause());
                if (!key.isEmpty()) {
                    assertFalse(error.getMessage().contains(key), error.getMessage());
                }
            }
            assertEquals(0, lexq.received.size());
            // A space inside the key is printable ASCII.
            decisionOf(client.execute("group-1", ExecuteRequest.builder(Map.of()).idempotencyKey("order 1").build(),
                    FALLBACK));
            assertEquals("order 1", lexq.received.get(0).header("Idempotency-Key"));
        }
    }

    @Test
    void whenAFactIsWhyNothingWasSentTheErrorKeepsTheCallsKey() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(decision())) {
            LexqException error = errorOf(lexq.client().build().execute("group-1",
                    ExecuteRequest.builder(Map.of("a", Double.NaN)).idempotencyKey("order-1").build(), FALLBACK));
            assertEquals(Optional.of("order-1"), error.idempotencyKey());
            assertEquals("facts.a is NaN, which JSON cannot carry", error.getMessage());
        }
    }

    @Test
    void anArgumentThatIsNullThrowsWithoutCallingTheFallbackOrSendingAnything() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(decision())) {
            LexqClient client = lexq.client().build();
            AtomicReference<LexqException> called = new AtomicReference<>();
            Function<LexqException, String> fallback = error -> {
                called.set(error);
                return "fallback";
            };
            assertThrows(NullPointerException.class, () -> client.execute("group-1", Map.of(), null));
            assertThrows(NullPointerException.class, () -> client.executeAsync("group-1", Map.of(), null));
            assertThrows(NullPointerException.class, () -> client.execute("group-1", (Map<String, ?>) null, fallback));
            assertThrows(NullPointerException.class,
                    () -> client.executeAsync("group-1", (ExecuteRequest) null, fallback));
            assertThrows(NullPointerException.class, () -> client.executeAsync(null, Map.of(), fallback));
            assertThrows(NullPointerException.class, () -> ExecuteRequest.builder(Map.of()).contexts(null));
            assertThrows(NullPointerException.class, () -> ExecuteRequest.builder(Map.of()).idempotencyKey(null));
            assertNull(called.get());
            assertEquals(0, lexq.received.size());
        }
    }

    @Test
    void theBlockingFormRunsTheFallbackOnTheCallersThreadAndTheErrorShowsWhereTheCallCameFrom() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(error(503, "X-1"))) {
            AtomicReference<Thread> ranOn = new AtomicReference<>();
            ExecuteResult<String> result = lexq.client().retries(false).build().execute("group-1", Map.of(), error -> {
                ranOn.set(Thread.currentThread());
                return "fallback";
            });
            assertSame(Thread.currentThread(), ranOn.get());
            List<String> methods = new ArrayList<>();
            for (StackTraceElement frame : errorOf(result).getStackTrace()) {
                methods.add(frame.getMethodName());
            }
            assertTrue(methods.contains("theBlockingFormRunsTheFallbackOnTheCallersThreadAndTheErrorShowsWhereTheCallCameFrom"),
                    methods.toString());
        }
    }

    @Test
    void theAsynchronousFormReturnsAtOnceAndRunsTheFallbackOnOneOfTheClientsThreads() throws Exception {
        CountDownLatch answer = new CountDownLatch(1);
        FakeLexq.Responder held = (exchange, server) -> {
            answer.await(10, TimeUnit.SECONDS);
            error(400, "P-015").respond(exchange, server);
        };
        try (FakeLexq lexq = FakeLexq.start(held)) {
            AtomicReference<Thread> ranOn = new AtomicReference<>();
            CompletableFuture<ExecuteResult<String>> future = lexq.client().build().executeAsync("group-1", Map.of(),
                    error -> {
                        ranOn.set(Thread.currentThread());
                        return "fallback";
                    });
            assertFalse(future.isDone());
            answer.countDown();
            assertEquals("fallback", ((FallbackResult<String>) future.get(5, TimeUnit.SECONDS)).value());
            assertNotEquals(Thread.currentThread(), ranOn.get());
            assertTrue(ranOn.get().getName().startsWith("lexq-sdk-worker-"), ranOn.get().getName());
            assertTrue(ranOn.get().isDaemon());
            // This call ends on the caller's thread, because its deadline is over before it can send anything.
            ExecuteRequest late = ExecuteRequest.builder(Map.of()).deadline(Duration.ofNanos(1)).build();
            lexq.client().build().executeAsync("group-1", late, error -> {
                ranOn.set(Thread.currentThread());
                return "fallback";
            }).get(5, TimeUnit.SECONDS);
            assertTrue(ranOn.get().getName().startsWith("lexq-sdk-worker-"), ranOn.get().getName());
        }
    }

    @Test
    void theAsynchronousFormSendsNothingForInvalidInputAndStillRunsTheFallback() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(decision())) {
            ExecuteResult<String> result = lexq.client().build()
                    .executeAsync("group-1", Map.of("a", new BigDecimal("1"), "b", Double.NaN), FALLBACK)
                    .get(5, TimeUnit.SECONDS);
            assertEquals(Reason.INVALID_INPUT, errorOf(result).reason());
            assertEquals(0, lexq.received.size());
        }
    }
}
