package io.lexq.sdk;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.lang.reflect.Proxy;
import java.net.Authenticator;
import java.net.CookieHandler;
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
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Delayed;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.stream.IntStream;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * How an attempt goes on when it has to wait for a place, or when an {@code HttpClient} opens no connection for it,
 * with {@code HttpClient}s that do what the test says and a clock that the test moves.
 */
class AttemptTest {
    private static final URI LEXQ = URI.create("https://localhost/");
    private static final Duration LONG = Duration.ofMillis(Contract.ATTEMPT_TIMEOUT_MS);

    private final AtomicLong clock = new AtomicLong();
    /** What the connections take the time from. A test can also cancel its call here, while they are at work. */
    private volatile LongSupplier time = clock::get;
    private final List<FakeHttpClient> made = new CopyOnWriteArrayList<>();
    /** What starts the attempts that get a place after they have waited for one. */
    private Executor workers = Runnable::run;
    /** What the connections would do 100 ms later. */
    private final List<Runnable> looks = new ArrayList<>();
    private final Connections connections = new Connections(() -> {
        made.add(new FakeHttpClient());
        return made.get(made.size() - 1);
    }, () -> time.getAsLong(), task -> workers.execute(task), looks::add);

    /** A call to this path that makes one attempt. */
    private Call call(String path, Duration limit) {
        return new Call(connections, HttpRequest.newBuilder(LEXQ.resolve(path)), new byte[0], "key-1", limit,
                limit.toNanos(), limit.toNanos(), false, null, Breaker.Permit.CLOSED);
    }

    /** Fills the first client's connection with two attempts of other calls, and returns the first of them. */
    private Connections.Seat fillTheConnection() {
        Connections.Seat first = connections.take(null, LONG.toNanos());
        assertTrue(first.connected());
        assertTrue(connections.take(null, LONG.toNanos()).connected());
        made.get(0).refuses = true;
        return first;
    }

    /** A call that waits for a place on that connection. Only the first one is sent, and refused. */
    private Call waitingCall(String path, Duration limit) {
        Call call = call(path, limit);
        call.start();
        assertEquals(1, looks.size());
        assertEquals(1, made.get(0).sent.size());
        return call;
    }

    private static LexqException errorOf(Call call) throws Exception {
        return assertInstanceOf(LexqException.class, call.ending.get(10, TimeUnit.SECONDS));
    }

    @Test
    void aCallThatWaitsForAPlaceIsSentOnceOneIsFree() {
        Connections.Seat onIt = fillTheConnection();
        waitingCall("first", LONG);
        waitingCall("second", LONG);
        FakeHttpClient client = made.get(0);
        client.refuses = false;
        onIt.answered(HttpClient.Version.HTTP_2);
        assertEquals(List.of("first", "first"), client.paths());
        // Its request keeps the place until it ends.
        client.sent.get(1).connect();
        assertEquals(2, client.sent.size());
        client.sent.get(1).response.completeExceptionally(new IOException("Received RST_STREAM: Internal error"));
        assertEquals(List.of("first", "first", "second"), client.paths());
        assertEquals(1, made.size());
    }

    @Test
    void aCallThatGetsNoPlaceInItsTimeSendsNothing() throws Exception {
        Connections.Seat onIt = fillTheConnection();
        LexqException error = errorOf(waitingCall("first", Duration.ofMillis(200)));
        assertEquals(Reason.DEADLINE, error.reason());
        assertEquals(1, error.attempts().size());
        onIt.answered(HttpClient.Version.HTTP_2);
        assertEquals(1, made.get(0).sent.size());
    }

    @Test
    void aCanceledCallLeavesThePlaceToTheNextOne() {
        Connections.Seat onIt = fillTheConnection();
        Call waiting = waitingCall("first", LONG);
        Call given = waitingCall("second", LONG);
        waitingCall("third", LONG);
        FakeHttpClient client = made.get(0);
        client.refuses = false;
        waiting.cancel();
        List<Runnable> steps = new ArrayList<>();
        workers = steps::add;
        onIt.answered(HttpClient.Version.HTTP_2);
        assertEquals(1, steps.size());
        // This one has its place already.
        given.cancel();
        assertEquals(2, steps.size());
        steps.forEach(Runnable::run);
        assertEquals(List.of("first", "third"), client.paths());
        assertTrue(waiting.ending.isCancelled() && given.ending.isCancelled());
    }

    @Test
    void aCanceledRequestLeavesTheConnectionBeforeAnotherOneTakesItsPlace() {
        Call canceled = call("first", LONG);
        canceled.start();
        FakeHttpClient client = made.get(0);
        client.sent.get(0).connect();
        client.refuses = true;
        call("second", LONG).start();
        client.refuses = false;
        List<Boolean> left = new ArrayList<>();
        client.whileSending = sent -> left.add(client.sent.get(0).response.isCancelled());
        canceled.cancel();
        assertEquals(List.of("first", "second", "second"), client.paths());
        assertEquals(List.of(true), left);
    }

    @Test
    void theCallsThatWaitTryAnotherClientOrFailOnceLexqHasBeenSilentForASecond() throws Exception {
        fillTheConnection();
        List<Call> calls = new ArrayList<>();
        for (int call = 0; call <= Connections.MAX_TRIALS; call++) {
            calls.add(waitingCall("call-" + call, LONG));
        }
        clock.set(Connections.SILENCE_NANOS);
        looks.get(0).run();
        LexqException error = errorOf(calls.get(Connections.MAX_TRIALS));
        assertEquals(Reason.CONNECTION, error.reason());
        assertEquals("Could not reach LexQ: java.io.IOException", error.getMessage());
        assertEquals(1, error.attempts().size());
        assertEquals(IntStream.range(0, Connections.MAX_TRIALS).mapToObj(call -> "call-" + call).toList(),
                made.get(1).paths());
        assertTrue(calls.stream().limit(Connections.MAX_TRIALS).noneMatch(call -> call.ending.isDone()));
    }

    @Test
    void aCallFailsAtOnceWhileTheOnesBeforeItWaitTooLong() throws Exception {
        fillTheConnection();
        waitingCall("first", LONG);
        clock.set(TimeUnit.MILLISECONDS.toNanos(250));
        Call call = call("second", Duration.ofSeconds(1));
        call.start();
        assertTrue(call.ending.isDone());
        assertEquals(Reason.CONNECTION, errorOf(call).reason());
        assertEquals(1, errorOf(call).attempts().size());
        assertEquals(1, made.get(0).sent.size());
    }

    @Test
    void onlyAClientThatRefusesACallAtOnceWithoutRunningAnythingHasShutDown() throws Exception {
        // Another client could not help while a proxy refuses the connections.
        FakeHttpClient client = made.get(0);
        client.runsTasks = false;
        Call refused = call("first", LONG);
        refused.start();
        client.sent.get(0).refuse();
        assertEquals(Reason.CONNECTION, errorOf(refused).reason());
        client.runsTasks = true;
        client.refuses = true;
        Call refusedSoon = call("second", LONG);
        refusedSoon.start();
        assertEquals(Reason.CONNECTION, errorOf(refusedSoon).reason());
        assertEquals(1, made.size());
        client.runsTasks = false;
        call("third", LONG).start();
        assertEquals(List.of("third"), made.get(1).paths());
    }

    @Test
    void aCallThatIsCanceledWhileItsClientRefusesItIsNotSentWithAnother() {
        made.get(0).runsTasks = false;
        made.get(0).refuses = true;
        Call call = call("first", LONG);
        // The connections take the time when the call looks for its place, and then when it is refused.
        cancelAt(2, call);
        call.start();
        assertEquals(List.of("first"), made.get(0).paths());
        assertEquals(1, made.size());
        // This can be a thread of the application, so nothing stays there.
        assertNull(Call.ASKING.get());
    }

    /** The connections take the time when the call is refused, when it looks for its next place, and when it waits. */
    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3})
    void aCallThatIsCanceledWhileItIsRefusedIsNotSentLater(int step) {
        Connections.Seat onIt = fillTheConnection();
        FakeHttpClient client = made.get(0);
        client.refuses = false;
        Call call = call("first", LONG);
        call.start();
        cancelAt(step, call);
        client.sent.get(0).refuse();
        onIt.answered(HttpClient.Version.HTTP_2);
        assertEquals(List.of("first"), client.paths());
    }

    /** They take it when the call looks for its first place, and when it waits. */
    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void aCallThatIsCanceledBeforeItWaitsIsNotSentLater(int step) {
        Connections.Seat onIt = fillTheConnection();
        waitingCall("first", LONG).cancel();
        FakeHttpClient client = made.get(0);
        client.refuses = false;
        Call call = call("second", LONG);
        cancelAt(step, call);
        call.start();
        onIt.answered(HttpClient.Version.HTTP_2);
        assertEquals(List.of("first"), client.paths());
    }

    /**
     * Cancels the call on another thread when the connections read the clock for the {@code step}th time from now on.
     * That thread waits until they have done what they are doing, if it needs them.
     */
    private void cancelAt(int step, Call call) {
        AtomicInteger steps = new AtomicInteger();
        time = () -> {
            if (steps.incrementAndGet() == step) {
                Thread canceler = new Thread(call::cancel);
                canceler.start();
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (canceler.getState() != Thread.State.BLOCKED && canceler.isAlive()
                        && System.nanoTime() - until < 0) {
                    Thread.onSpinWait();
                }
            }
            return 0;
        };
    }

    @Test
    void aCallThatIsCanceledWhileTheClientTakesItsRequestCancelsTheRequest() {
        FakeHttpClient first = made.get(0);
        Call call = call("first", LONG);
        first.whileSending = sent -> {
            sent.connect();
            call.cancel();
        };
        call.start();
        assertTrue(first.sent.get(0).response.isCancelled());
    }

    @Test
    void anAttemptWaitsForAnotherConnectionForTwoSecondsOrThreeQuartersOfItsTime() throws Exception {
        // Calls of other tests may still start timers, so this looks more than once.
        assertTrue(waitUntil(() -> looksElsewhereFor(LONG, 2000)));
        assertTrue(waitUntil(() -> looksElsewhereFor(Duration.ofSeconds(1), 750)));
    }

    @Test
    void aCallThatIsRefusedLeavesNoTimer() throws Exception {
        assertTrue(connections.take(null, LONG.toNanos()).connected());
        loseTheFirstClient();
        Connections.Seat trial = connections.take(null, LONG.toNanos());
        assertEquals(1, made.indexOf(trial.http()));
        trial.connected();
        // LexQ is silent there too, so a call that the first client refuses fails.
        clock.addAndGet(Connections.SILENCE_NANOS);
        assertTrue(waitUntil(this::refusedCallLeavesNoTimer));
    }

    /** Lets the next attempt try another client, because this one waits for a second on the first and gets no answer. */
    private void loseTheFirstClient() {
        Connections.Seat unanswered = connections.take(null, LONG.toNanos());
        assertEquals(0, made.indexOf(unanswered.http()));
        unanswered.connected();
        clock.addAndGet(Connections.SILENCE_NANOS);
        unanswered.end();
    }

    private boolean refusedCallLeavesNoTimer() {
        Set<Runnable> before = Set.copyOf(Call.TIMERS.getQueue());
        Call call = call("first", LONG);
        call.start();
        int timers = timers(before).size();
        made.get(0).sent.remove(0).refuse();
        assertTrue(call.ending.isDone());
        return timers == 1 && timers(before).isEmpty();
    }

    /**
     * Whether an attempt with this time has two timers, the first of them due in {@code firstMs}, and none once its
     * call has ended.
     */
    private boolean looksElsewhereFor(Duration limit, long firstMs) {
        loseTheFirstClient();
        Set<Runnable> before = Set.copyOf(Call.TIMERS.getQueue());
        Call call = call("first", limit);
        call.start();
        List<Long> dueMs = timers(before);
        List<Sent> sent = made.get(made.size() - 1).sent;
        assertEquals(1, sent.size());
        sent.get(0).connect();
        sent.clear();
        call.cancel();
        return dueMs.size() == 2 && dueMs.get(0) <= firstMs && dueMs.get(0) > firstMs * 3 / 4
                && timers(before).isEmpty();
    }

    /** In how many milliseconds the timers that were not there before are due, the first one first. */
    private static List<Long> timers(Set<Runnable> before) {
        return Call.TIMERS.getQueue().stream().filter(timer -> !before.contains(timer))
                .map(timer -> ((Delayed) timer).getDelay(TimeUnit.MILLISECONDS)).sorted().toList();
    }

    @Test
    void theConnectionsLookAfterTheirQueueOnAWorker100MsLater() throws Exception {
        CompletableFuture<String> thread = new CompletableFuture<>();
        long start = System.nanoTime();
        Call.afterALook(() -> thread.complete(Thread.currentThread().getName()));
        String name = thread.get(10, TimeUnit.SECONDS);
        assertTrue(System.nanoTime() - start >= Connections.LOOK_NANOS);
        // Sending asks the application's ProxySelector, which can block, and the timers must go on meanwhile.
        assertTrue(name.startsWith("lexq-sdk-worker-"), name);
    }

    /** The calls go back to the first client only when its last answers said that LexQ was down, or were decisions. */
    @ParameterizedTest
    @CsvSource({"503, C-002, 0", "500, C-001, 0", "500, P-003, 1", "403, B-008, 1"})
    void theConnectionsAreToldWhichErrorsSayThatLexqIsDown(int status, String errorCode, int client) throws Exception {
        for (int error = 0; error < Connections.MANY_ERRORS; error++) {
            assertEquals(status, answeredCall(0, status, errorCode).status().orElseThrow());
        }
        Connections.Seat unanswered = connections.take(null, LONG.toNanos());
        assertTrue(unanswered.connected());
        clock.addAndGet(Connections.LONG_SILENCE_NANOS);
        unanswered.end();
        answeredCall(1, 503, "C-002");
        assertEquals(client, made.indexOf(connections.take(null, LONG.toNanos()).http()));
    }

    /** Makes a call that this client sends and that gets this error. */
    private LexqException answeredCall(int client, int status, String errorCode) throws Exception {
        Call call = call("first", LONG);
        call.start();
        Sent sent = made.get(client).sent.remove(0);
        sent.connect();
        String body = "{\"result\":\"ERROR\",\"errorCode\":\"" + errorCode + "\"}";
        sent.answer(Map.of("version", HttpClient.Version.HTTP_2, "statusCode", status,
                "headers", HttpHeaders.of(Map.of(), (name, value) -> true), "body", body.getBytes(UTF_8)));
        return errorOf(call);
    }

    @ParameterizedTest
    @ValueSource(strings = {"is canceled", "fails", "meets a defect"})
    void aCallThatHasEndedDoesNotKeepAClientThatIsNoLongerInUse(String end) throws Exception {
        // The application may keep the futures of its calls.
        Call call = call("first", LONG);
        WeakReference<HttpClient> client = endAfterItsClientWasReplaced(call, end);
        assertTrue(waitUntil(() -> {
            System.gc();
            return client.get() == null;
        }));
        assertTrue(call.ending.isDone());
    }

    /** Returns the client that the call has used. Only the call can still know it. */
    private WeakReference<HttpClient> endAfterItsClientWasReplaced(Call call, String end) throws Exception {
        call.start();
        Sent sent = made.get(0).sent.get(0);
        sent.connect();
        for (int client = 1; client <= 2; client++) {
            clock.addAndGet(Connections.HANGING_WAIT_NANOS);
            Connections.Seat seat = connections.take(null, LONG.toNanos());
            assertEquals(client, made.indexOf(seat.http()));
            seat.connected();
            seat.answered(HttpClient.Version.HTTP_2);
            seat.judged(true, false);
            connections.take(null, LONG.toNanos()).connected();
        }
        switch (end) {
            case "is canceled" -> call.cancel();
            case "fails" -> {
                sent.response.completeExceptionally(new IOException("Connection reset"));
                assertEquals(Reason.CONNECTION, errorOf(call).reason());
            }
            default -> {
                // This answer has no status, so the client cannot read it.
                sent.answer(Map.of("version", HttpClient.Version.HTTP_2));
                assertInstanceOf(NullPointerException.class, call.ending.get(10, TimeUnit.SECONDS));
            }
        }
        return new WeakReference<>(made.set(0, null));
    }

    private static boolean waitUntil(Callable<Boolean> condition) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.call()) {
            if (System.nanoTime() > until) {
                return false;
            }
            Thread.sleep(1);
        }
        return true;
    }

    /** A request that a client was given, and what the client returned for it. */
    private static final class Sent {
        final HttpRequest request;
        final CompletableFuture<?> response;

        Sent(HttpRequest request, CompletableFuture<?> response) {
            this.request = request;
            this.response = response;
        }

        /** Fails the request as the JDK's client does when its connection is full. */
        void refuse() {
            response.completeExceptionally(new IOException("too many concurrent streams"));
        }

        /** Completes the request with an answer whose methods return these values. */
        @SuppressWarnings("unchecked")
        void answer(Map<String, Object> values) {
            Object answer = Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {HttpResponse.class},
                    (proxy, method, arguments) -> values.get(method.getName()));
            ((CompletableFuture<Object>) response).complete(answer);
        }

        /** Asks for the body, as the JDK's client does once the request has a connection. */
        void connect() {
            request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<ByteBuffer>() {
                @Override
                public void onSubscribe(Flow.Subscription subscription) {
                }

                @Override
                public void onNext(ByteBuffer item) {
                }

                @Override
                public void onError(Throwable failure) {
                }

                @Override
                public void onComplete() {
                }
            });
        }
    }

    /** Keeps each request without an answer, or refuses it as the JDK's client does. */
    private static final class FakeHttpClient extends HttpClient {
        final List<Sent> sent = new CopyOnWriteArrayList<>();
        /** Whether the client gives its executor a task for each request, as the JDK's does until it has shut down. */
        volatile boolean runsTasks = true;
        volatile boolean refuses;
        /** What else happens before the client returns. */
        volatile Consumer<Sent> whileSending = sent -> {
        };

        /** The paths of the requests that the client was given. */
        List<String> paths() {
            return sent.stream().map(sent -> sent.request.uri().getPath().substring(1)).toList();
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> reader) {
            CompletableFuture<HttpResponse<T>> response = new CompletableFuture<>();
            Sent now = new Sent(request, response);
            if (runsTasks) {
                Call.onWorker(() -> {
                });
            }
            if (refuses) {
                now.refuse();
            }
            sent.add(now);
            whileSending.accept(now);
            return response;
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> reader,
                HttpResponse.PushPromiseHandler<T> pushes) {
            throw new UnsupportedOperationException();
        }

        @Override
        public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> reader) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<CookieHandler> cookieHandler() {
            return Optional.empty();
        }

        @Override
        public Optional<Duration> connectTimeout() {
            return Optional.empty();
        }

        @Override
        public Redirect followRedirects() {
            return Redirect.NEVER;
        }

        @Override
        public Optional<ProxySelector> proxy() {
            return Optional.empty();
        }

        @Override
        public SSLContext sslContext() {
            throw new UnsupportedOperationException();
        }

        @Override
        public SSLParameters sslParameters() {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<Authenticator> authenticator() {
            return Optional.empty();
        }

        @Override
        public Version version() {
            return Version.HTTP_2;
        }

        @Override
        public Optional<Executor> executor() {
            return Optional.empty();
        }
    }
}
