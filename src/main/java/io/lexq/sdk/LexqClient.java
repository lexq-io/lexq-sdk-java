package io.lexq.sdk;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;
import java.util.function.LongSupplier;
import javax.net.ssl.SSLContext;

/**
 * Calls LexQ's execution API with four safeguards: a deadline that covers every attempt, retries
 * with the same {@code Idempotency-Key} and the same bytes, a circuit breaker, and a fallback that
 * every call requires.
 *
 * <pre>{@code
 * // Create one client and share it: the circuit breaker belongs to it.
 * LexqClient lexq = LexqClient.builder(System.getenv("LEXQ_API_KEY")).build();
 *
 * ExecuteResult<Discount> result = lexq.execute(
 *         groupId,
 *         Map.of("paymentAmount", new BigDecimal("150000"), "customerTier", "VIP"),
 *         // What your service does when the call fails: here, no discount.
 *         error -> Discount.NONE);
 * }</pre>
 *
 * <p>One client is safe to call from many threads at once, and those calls share its circuit
 * breaker, so a service creates one client and reuses it.
 *
 * <p>Run the client on a server. It refuses to start on Android, where the API key would reach every
 * user who installs the app. Keep it out of a desktop app, or any other app that runs on its users'
 * own machines, for the same reason. The client starts there, because it cannot tell such an app from
 * a server.
 */
public final class LexqClient {
    private static final Set<String> LOOPBACK_HOSTS = Set.of("localhost", "127.0.0.1", "[::1]");
    private static final String API_PATH = "/api/v1/execution/groups/";
    private static final char[] HEX = "0123456789ABCDEF".toCharArray();
    private static final long FULL_HEAP_PAUSE_NANOS = 100_000_000;
    /** The repository's name and the version in pom.xml. A test checks that the versions match. */
    static final String USER_AGENT = "lexq-sdk-java/0.2.1";

    static {
        // fail() needs this class when the heap is full, and loading a class takes memory.
        LockSupport.parkNanos(1);
    }

    private final String apiKey;
    private final String endpoint;
    private final Duration deadline;
    private final long deadlineNanos;
    private final long attemptTimeoutNanos;
    private final boolean retries;
    private final Breaker breaker;
    private final Connections connections;

    private LexqClient(Builder builder) {
        if ("Dalvik".equals(System.getProperty("java.vm.name"))) {
            throw new IllegalStateException(
                    "LexqClient runs on a server only: on Android, the API key would reach every user of the app");
        }
        this.apiKey = builder.apiKey;
        this.endpoint = builder.endpoint;
        this.deadline = builder.deadline;
        this.deadlineNanos = builder.deadlineNanos;
        this.attemptTimeoutNanos = builder.attemptTimeoutNanos;
        this.retries = builder.retries;
        this.breaker = builder.breaker
                ? new Breaker(builder.breakerThreshold, builder.breakerCooldownNanos, builder.nanoClock)
                : null;
        // An HttpClient that is made later must trust the same servers and use the same proxies as the first
        // one, whatever the application has made the JVM's defaults by then.
        SSLContext trust = defaultTrust();
        ProxySelector proxies = ProxySelector.getDefault();
        // NEVER is the JDK's default. A client built with Redirect.NORMAL would send x-api-key, and
        // after a 307 or 308 the body too, to the address a redirect names.
        this.connections = new Connections(() -> HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .sslContext(trust)
                .proxy(proxies == null ? HttpClient.Builder.NO_PROXY : proxies)
                .executor(Call::onWorker)
                .build(), builder.nanoClock, Call::startAttempt, Call::afterALook);
    }

    private static SSLContext defaultTrust() {
        try {
            return SSLContext.getDefault();
        } catch (NoSuchAlgorithmException e) {
            throw new UncheckedIOException(new IOException(e));
        }
    }

    /**
     * Starts a client with an API key, which it sends in the {@code x-api-key} header. Keep the key on
     * the server.
     *
     * @throws NullPointerException when {@code apiKey} is {@code null}
     * @throws IllegalArgumentException when {@code apiKey} is not printable ASCII without spaces
     */
    public static Builder builder(String apiKey) {
        return new Builder(apiKey);
    }

    /**
     * Runs the deployed version of a policy group against the facts, with
     * {@code POST /api/v1/execution/groups/{groupId}}, and waits for LexQ's decision or the
     * fallback's value.
     *
     * <p>The facts may hold a {@code Map} with {@code String} keys, a {@code List}, a {@code String},
     * a {@code Boolean}, {@code null}, a {@code BigDecimal}, a {@code BigInteger}, a {@code Long}, an
     * {@code Integer}, a {@code Short}, a {@code Byte}, a {@code Double}, and a {@code Float}. Any
     * other value, NaN, an infinity, a collection that is not a {@code List}, or nesting deeper than
     * LexQ allows sends nothing, and the fallback receives {@link Reason#INVALID_INPUT}. To send a
     * {@code Set}, sort it into a {@code List} first. To send an exact amount, pass a
     * {@code BigDecimal}. For a {@code double}, the client takes the text {@code Double.toString}
     * writes in JDK 19 and later, drops the trailing zeros of its fraction, and writes the result as
     * {@code BigDecimal.toString()} does: {@code 0.1} goes out as {@code 0.1}, {@code 100.0} as
     * {@code 100}, and {@code 0.0001}, which {@code Double.toString} writes as {@code 1.0E-4}, as
     * {@code 0.0001}. A {@code float} goes out the same way, from {@code Float.toString}. A string such as
     * {@code "150000"} stays a string, and when an enabled rule reads a fact registered as NUMBER,
     * LexQ can answer it with {@code 400} ({@code P-060}).
     *
     * <p>A key whose value is {@code null} is sent as {@code null}: LexQ keeps the key, but a
     * condition on a {@code null} value does not match, even in a rule that blocks. If an enabled
     * rule reads a key that the facts leave out, LexQ answers {@code 400} ({@code P-015}) and the
     * fallback runs.
     *
     * <p>Interrupting the thread that waits here cancels the call. This method then throws
     * {@code CancellationException}, the thread's interrupt status stays set, and the fallback does
     * not run. LexQ may still finish and bill a decision whose request was already sent.
     *
     * @param groupId the policy group's ID
     * @param facts the facts the rules read, such as an order's amount and the customer's tier
     * @param fallback returns the value your service uses when the call cannot get LexQ's decision.
     *     Only your service knows which side is safe: a checkout can go ahead without a discount, but
     *     a transfer should wait. It receives the {@link LexqException} that says why, and it runs on
     *     this thread
     * @return LexQ's decision, or the fallback's value with the error
     * @throws NullPointerException when an argument is {@code null}
     * @throws IllegalArgumentException when {@code groupId} is empty, {@code .}, or {@code ..}, or
     *     holds an unpaired surrogate
     * @throws CancellationException when the thread is interrupted
     */
    public <T> ExecuteResult<T> execute(String groupId, Map<String, ?> facts,
            Function<? super LexqException, ? extends T> fallback) {
        return execute(groupId, ExecuteRequest.builder(facts).build(), fallback);
    }

    /**
     * Runs the deployed version of a policy group, as {@link #execute(String, Map, Function)} does,
     * with the contexts, the idempotency key, the deadline, and the retry setting of the request.
     *
     * @throws NullPointerException when an argument is {@code null}
     * @throws IllegalArgumentException when {@code groupId} is empty, {@code .}, or {@code ..}, or
     *     holds an unpaired surrogate
     * @throws CancellationException when the thread is interrupted
     */
    public <T> ExecuteResult<T> execute(String groupId, ExecuteRequest request,
            Function<? super LexqException, ? extends T> fallback) {
        URI uri = uri(groupId);
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(fallback, "fallback");
        if (Thread.currentThread().isInterrupted()) {
            throw new CancellationException("The call did not start: its thread is interrupted");
        }
        Object started = start(uri, request);
        Object ending;
        if (started instanceof Call call) {
            try {
                ending = call.ending.get();
            } catch (InterruptedException e) {
                call.cancel();
                Thread.currentThread().interrupt();
                throw new CancellationException("The call was canceled: its thread was interrupted");
            } catch (ExecutionException e) {
                throw defect(e.getCause());
            }
        } else {
            ending = started;
        }
        if (ending instanceof LexqException error) {
            // The stack trace then shows where this call came from, not the client's own thread.
            error.fillInStackTrace();
        }
        return settle(ending, fallback);
    }

    /**
     * Runs the deployed version of a policy group, as {@link #execute(String, Map, Function)} does,
     * without waiting. The fallback runs on one of the client's threads.
     *
     * <p>Canceling the returned future cancels the call: the client stops the attempt in flight, and
     * the fallback does not run. Canceling a future made from it, such as with {@code thenApply},
     * does not cancel the call. If the fallback throws, the future completes exceptionally with that
     * exception.
     *
     * @throws NullPointerException when an argument is {@code null}
     * @throws IllegalArgumentException when {@code groupId} is empty, {@code .}, or {@code ..}, or
     *     holds an unpaired surrogate
     */
    public <T> CompletableFuture<ExecuteResult<T>> executeAsync(String groupId, Map<String, ?> facts,
            Function<? super LexqException, ? extends T> fallback) {
        return executeAsync(groupId, ExecuteRequest.builder(facts).build(), fallback);
    }

    /**
     * Runs the deployed version of a policy group, as {@link #executeAsync(String, Map, Function)}
     * does, with the contexts, the idempotency key, the deadline, and the retry setting of the
     * request.
     *
     * @throws NullPointerException when an argument is {@code null}
     * @throws IllegalArgumentException when {@code groupId} is empty, {@code .}, or {@code ..}, or
     *     holds an unpaired surrogate
     */
    public <T> CompletableFuture<ExecuteResult<T>> executeAsync(String groupId, ExecuteRequest request,
            Function<? super LexqException, ? extends T> fallback) {
        URI uri = uri(groupId);
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(fallback, "fallback");
        Object started = start(uri, request);
        if (!(started instanceof Call call)) {
            CompletableFuture<ExecuteResult<T>> result = new CompletableFuture<>();
            Call.onWorker(() -> complete(result, started, fallback));
            return result;
        }
        Cancelable<ExecuteResult<T>> result = new Cancelable<>(call);
        // Made here, because there may be no memory for it when the call ends.
        Runnable completion = () -> complete(result, call.ending.join(), fallback);
        call.ending.thenRun(() -> Call.onWorker(completion));
        return result;
    }

    /**
     * Prepares the call and sends its first attempt. Returns the {@link Call}, or the
     * {@link LexqException} of a call that sends nothing.
     */
    private Object start(URI uri, ExecuteRequest request) {
        String key = request.idempotencyKey() != null ? request.idempotencyKey() : UUID.randomUUID().toString();
        String keyProblem = keyProblem(key);
        if (keyProblem != null) {
            // The error leaves the key out: a key that cannot go in a header can also break a log line.
            return invalidInput(new IllegalArgumentException(keyProblem), null);
        }
        byte[] body;
        try {
            body = JsonWriter.body(request.facts(), request.contexts());
        } catch (UnsendableValueException e) {
            return invalidInput(e, key);
        }
        HttpRequest.Builder http = HttpRequest.newBuilder(uri)
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", key)
                .header("User-Agent", USER_AGENT)
                .header("x-api-key", apiKey);
        Breaker.Permit permit = breaker == null ? Breaker.Permit.CLOSED : breaker.admit();
        if (permit == null) {
            return new LexqException("The circuit breaker is open, so the call did not reach LexQ",
                    Reason.BREAKER_OPEN, null, null, null, List.of(), key, null);
        }
        Duration callDeadline = request.deadline() != null ? request.deadline() : deadline;
        long callDeadlineNanos = request.deadlineNanos() != null ? request.deadlineNanos() : deadlineNanos;
        boolean callRetries = request.retries() != null ? request.retries() : retries;
        Call call = new Call(connections, http, body, key, callDeadline, callDeadlineNanos, attemptTimeoutNanos,
                callRetries, breaker, permit);
        call.start();
        return call;
    }

    private static LexqException invalidInput(IllegalArgumentException cause, String key) {
        return new LexqException(cause.getMessage(), Reason.INVALID_INPUT, null, null, null, List.of(), key, cause);
    }

    /**
     * What is wrong with the idempotency key, or {@code null}. It must be printable ASCII with no
     * space at either end: an HTTP client can trim the ends of a header value, and clients and servers
     * disagree on characters outside ASCII, so the key LexQ stored could differ from the one the error
     * carries.
     */
    private static String keyProblem(String key) {
        if (key.isEmpty()) {
            return "idempotencyKey is empty";
        }
        boolean printable = key.charAt(0) != ' ' && key.charAt(key.length() - 1) != ' ';
        for (int i = 0; printable && i < key.length(); i++) {
            char c = key.charAt(i);
            printable = c >= 0x20 && c <= 0x7e;
        }
        return printable
                ? null
                : "idempotencyKey must be printable ASCII with no space at either end, so a header carries it"
                        + " unchanged. Hash an ID that is not ASCII first";
    }

    private static <T> void complete(CompletableFuture<ExecuteResult<T>> result, Object ending,
            Function<? super LexqException, ? extends T> fallback) {
        if (result.isDone()) {
            return;
        }
        try {
            result.complete(settle(ending, fallback));
        } catch (Throwable thrown) {
            fail(result, thrown);
        }
    }

    /** Fails the future as soon as there is memory for it, because its caller may wait for it without a limit. */
    static void fail(CompletableFuture<?> result, Throwable thrown) {
        while (!result.isDone()) {
            try {
                result.completeExceptionally(thrown);
            } catch (Throwable full) {
                LockSupport.parkNanos(FULL_HEAP_PAUSE_NANOS);
            }
        }
    }

    private static <T> ExecuteResult<T> settle(Object ending, Function<? super LexqException, ? extends T> fallback) {
        if (ending instanceof LexqException error) {
            // The deadline covers the attempts to reach LexQ, not the fallback.
            return new FallbackResult<>(fallback.apply(error), error);
        }
        if (ending instanceof Throwable defect) {
            throw defect(defect);
        }
        // A DecisionResult holds no value of the fallback's type, so it is one for every type.
        @SuppressWarnings("unchecked")
        DecisionResult<T> decision = (DecisionResult<T>) ending;
        return decision;
    }

    private static RuntimeException defect(Throwable cause) {
        if (cause instanceof RuntimeException runtime) {
            return runtime;
        }
        if (cause instanceof Error error) {
            throw error;
        }
        return new IllegalStateException(cause);
    }

    /** The group's URL. The group ID is percent-encoded as one path segment. */
    URI uri(String groupId) {
        Objects.requireNonNull(groupId, "groupId");
        if (groupId.isEmpty()) {
            throw new IllegalArgumentException("groupId is empty");
        }
        if (groupId.equals(".") || groupId.equals("..")) {
            throw new IllegalArgumentException(
                    "groupId cannot be \"" + groupId + "\": in a URL it moves the request to another path");
        }
        for (int i = 0; i < groupId.length(); i++) {
            char c = groupId.charAt(i);
            if (Character.isHighSurrogate(c) && i + 1 < groupId.length()
                    && Character.isLowSurrogate(groupId.charAt(i + 1))) {
                i++;
            } else if (Character.isSurrogate(c)) {
                throw new IllegalArgumentException("groupId holds an unpaired surrogate, which a URL cannot carry");
            }
        }
        StringBuilder path = new StringBuilder(endpoint);
        for (byte b : groupId.getBytes(StandardCharsets.UTF_8)) {
            char c = (char) (b & 0xff);
            if (c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '-' || c == '.'
                    || c == '_' || c == '~') {
                path.append(c);
            } else {
                path.append('%').append(HEX[c >> 4]).append(HEX[c & 0xf]);
            }
        }
        return URI.create(path.toString());
    }

    /** The nanoseconds of a deadline, a timeout, or a cool-down. */
    static long nanos(String name, Duration duration) {
        Objects.requireNonNull(duration, name);
        if (duration.isNegative() || duration.isZero()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        try {
            return duration.toNanos();
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException(name + " must be at most Long.MAX_VALUE nanoseconds");
        }
    }

    /** A future whose {@code cancel} cancels the call. */
    private static final class Cancelable<T> extends CompletableFuture<T> {
        private final Call call;

        Cancelable(Call call) {
            this.call = call;
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            boolean canceled = super.cancel(mayInterruptIfRunning);
            if (canceled) {
                call.cancel();
            }
            return canceled;
        }
    }

    /**
     * Builds a {@link LexqClient}. Each method throws when its argument is {@code null} or out of
     * range.
     */
    public static final class Builder {
        private final String apiKey;
        private String endpoint = endpoint(Contract.BASE_URL);
        private Duration deadline = Duration.ofMillis(Contract.DEADLINE_MS);
        private long deadlineNanos = deadline.toNanos();
        private long attemptTimeoutNanos = Duration.ofMillis(Contract.ATTEMPT_TIMEOUT_MS).toNanos();
        private boolean retries = true;
        private boolean breaker = true;
        private int breakerThreshold = Contract.BREAKER_THRESHOLD;
        private long breakerCooldownNanos = Duration.ofMillis(Contract.BREAKER_COOLDOWN_MS).toNanos();
        private LongSupplier nanoClock = System::nanoTime;

        private Builder(String apiKey) {
            Objects.requireNonNull(apiKey, "apiKey");
            boolean valid = !apiKey.isEmpty();
            for (int i = 0; valid && i < apiKey.length(); i++) {
                valid = apiKey.charAt(i) >= 0x21 && apiKey.charAt(i) <= 0x7e;
            }
            if (!valid) {
                throw new IllegalArgumentException("apiKey must be a LexQ API key: printable ASCII with no spaces");
            }
            this.apiKey = apiKey;
        }

        /**
         * Where LexQ is. Defaults to {@code https://api.lexq.io}. Plain {@code http} is accepted only
         * for {@code localhost}, {@code 127.0.0.1}, and {@code [::1]}. A path in it stays in front of
         * the API path.
         *
         * @throws IllegalArgumentException when {@code baseUrl} is not such a URL, or has credentials,
         *     a query, or a fragment
         */
        public Builder baseUrl(String baseUrl) {
            this.endpoint = endpoint(Objects.requireNonNull(baseUrl, "baseUrl"));
            return this;
        }

        /**
         * The deadline for each call. It covers every attempt and every wait between attempts, but
         * not the fallback. Defaults to 15 seconds. A call can set its own, and neither can turn it
         * off. When the deadline runs out after a request was sent, LexQ may still finish and bill
         * that decision. If it succeeded, repeating the call within 24 hours with the error's
         * idempotency key returns it instead of running it again, unless a fault on LexQ's side
         * keeps LexQ from finding it.
         *
         * @throws IllegalArgumentException when {@code deadline} is not positive or is longer than
         *     {@code Long.MAX_VALUE} nanoseconds
         */
        public Builder deadline(Duration deadline) {
            this.deadlineNanos = nanos("deadline", deadline);
            this.deadline = deadline;
            return this;
        }

        /**
         * How long one attempt may take, up to the last byte of the answer, cut to the time left before
         * the deadline. Defaults to 10 seconds, so an attempt that hangs leaves time for another. With
         * retries off, the one attempt has the whole deadline.
         *
         * @throws IllegalArgumentException when {@code attemptTimeout} is not positive or is longer
         *     than {@code Long.MAX_VALUE} nanoseconds
         */
        public Builder attemptTimeout(Duration attemptTimeout) {
            this.attemptTimeoutNanos = nanos("attemptTimeout", attemptTimeout);
            return this;
        }

        /**
         * Turns retries on or off for every call. A call can set its own. Defaults to on.
         *
         * <p>A call makes at most 4 attempts. LexQ may have run the decision when an attempt timed out,
         * lost its connection, got a reply the JDK's HTTP client rejected, or got {@code 502} or
         * {@code 504}, so a call sends such an attempt again only once. An attempt that could not
         * connect counts the same, and all of these share that one retry. An attempt that got
         * {@code 503} is sent again each time. Before these retries, the call waits a random time
         * from 50 to 100 ms, then 100 to 200 ms, then 200 to 400 ms. After {@code 429}, it waits as
         * long as {@code Retry-After} asks, or 1 to 1.5 seconds without one, and after
         * {@code I-002}, 1 to 1.5 seconds. It never retries {@code I-001}, {@code B-008},
         * {@code P-003}, or any other answer, nor when the wait would pass the deadline.
         *
         * <p>Every attempt sends the same {@code Idempotency-Key} and the same bytes, so when an
         * earlier attempt succeeded, LexQ returns that decision instead of running it again, unless a
         * fault on LexQ's side keeps it from finding that decision. In an organization that uses
         * <a href="https://docs.lexq.io/glossary#billing-and-infrastructure">Fail-open</a>,
         * LexQ keeps running calls through some outages in its own infrastructure. If the first attempt
         * or a retry arrives during an outage that keeps LexQ from checking whether the key is already
         * in use, a retry that arrives before LexQ has finished an earlier attempt may run the
         * decision again instead of getting {@code I-002}, and be billed as a new call.
         */
        public Builder retries(boolean retries) {
            this.retries = retries;
            return this;
        }

        /**
         * Turns the circuit breaker on or off. Defaults to on.
         *
         * <p>A call that makes an attempt counts toward the breaker when it ends with the reason
         * {@link Reason#DEADLINE}, {@link Reason#TIMEOUT}, or {@link Reason#CONNECTION}, or with a 5xx
         * that does not carry {@code P-003}. Any other call that gets an answer resets the count.
         * {@code P-003} means an action of a matched rule failed, not that LexQ is down. After 5
         * counted calls in a row, calls go straight to the fallback for 10 seconds, and then one trial
         * call goes through while the others still get the fallback. If the trial counts, the breaker
         * opens again. If the trial ends with an answer that does not count, the breaker closes. If the
         * trial makes no attempt or is canceled, the next call is the trial.
         * {@link #breakerThreshold(int)} sets how many counted calls in a row open the breaker, and
         * {@link #breakerCooldown(Duration)} sets how long it stays open.
         */
        public Builder breaker(boolean breaker) {
            this.breaker = breaker;
            return this;
        }

        /**
         * How many counted calls in a row open the breaker. Defaults to 5.
         *
         * @throws IllegalArgumentException when {@code threshold} is less than 1
         */
        public Builder breakerThreshold(int threshold) {
            if (threshold < 1) {
                throw new IllegalArgumentException("breakerThreshold must be at least 1");
            }
            this.breakerThreshold = threshold;
            return this;
        }

        /**
         * How long the breaker stays open before a trial call goes through. Defaults to 10 seconds.
         *
         * @throws IllegalArgumentException when {@code cooldown} is not positive or is longer than
         *     {@code Long.MAX_VALUE} nanoseconds
         */
        public Builder breakerCooldown(Duration cooldown) {
            this.breakerCooldownNanos = nanos("breakerCooldown", cooldown);
            return this;
        }

        /** The clock that the breaker and the connections measure with, for tests. */
        Builder nanoClock(LongSupplier nanoClock) {
            this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
            return this;
        }

        /**
         * The client.
         *
         * @throws IllegalStateException on Android, where the API key would reach every user of the app
         */
        public LexqClient build() {
            return new LexqClient(this);
        }

        private static String endpoint(String baseUrl) {
            String absolute = "baseUrl must be an absolute URL, such as https://api.lexq.io";
            URI uri;
            try {
                uri = new URI(baseUrl).normalize();
            } catch (URISyntaxException e) {
                throw new IllegalArgumentException(absolute);
            }
            if (uri.getScheme() == null || uri.isOpaque() || uri.getHost() == null) {
                throw new IllegalArgumentException(absolute);
            }
            String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
            boolean loopback = LOOPBACK_HOSTS.contains(uri.getHost().toLowerCase(Locale.ROOT));
            if (!scheme.equals("https") && !(scheme.equals("http") && loopback)) {
                throw new IllegalArgumentException(
                        "baseUrl must use https. Plain http is accepted only for localhost, 127.0.0.1, and [::1]");
            }
            if (uri.getRawUserInfo() != null) {
                throw new IllegalArgumentException(
                        "baseUrl must not carry credentials. Pass the API key to LexqClient.builder");
            }
            if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
                throw new IllegalArgumentException("baseUrl must not have a query or a fragment");
            }
            if (uri.getPort() > 65535) {
                throw new IllegalArgumentException("baseUrl has a port above 65535");
            }
            String path = uri.getRawPath() == null ? "" : uri.getRawPath();
            int end = path.length();
            while (end > 0 && path.charAt(end - 1) == '/') {
                end--;
            }
            return scheme + "://" + uri.getRawAuthority() + path.substring(0, end) + API_PATH;
        }
    }
}
