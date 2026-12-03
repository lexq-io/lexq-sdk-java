package io.lexq.sdk;

import io.lexq.sdk.Answers.Answered;
import io.lexq.sdk.Answers.Decided;
import io.lexq.sdk.Answers.Outcome;
import io.lexq.sdk.Answers.TimedOut;
import io.lexq.sdk.Answers.Unreached;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * One call while it runs: its attempts, the waits between them, and how it ends. {@link #ending}
 * completes with a {@link DecisionResult} or a {@link LexqException}, or is canceled.
 *
 * <p>At most one attempt or wait is current at a time. The attempt's answer, its timer, and
 * {@link #cancel()} race to settle it, and only the first one acts. Every step checks {@link #ended}
 * before it sends anything, so a step that starts after the call ends sends nothing.
 */
final class Call {
    /** Handles each answer and runs the fallbacks of the asynchronous form, so no caller's thread blocks. */
    static final ExecutorService WORKERS = Executors.newCachedThreadPool(daemonThreads("lexq-sdk-worker-"));

    /**
     * Ends the attempts that run out of time and starts the attempts that follow a wait. Its tasks
     * only settle an attempt and hand the rest to {@link #WORKERS}. A canceled timer leaves the queue,
     * so a call that ended holds no memory there.
     */
    private static final ScheduledThreadPoolExecutor TIMERS = timers();

    // The codes of the retry table. A code decides before the status does, because LexQ may move a
    // code to another status.
    static final String KEY_IN_USE = "I-002";
    static final String KEY_SPENT = "I-001";
    static final String QUOTA_EXCEEDED = "B-008";
    static final String ACTION_FAILED = "P-003";

    private final HttpClient http;
    private final HttpRequest request;
    private final String idempotencyKey;
    private final Duration deadline;
    private final long attemptTimeoutNanos;
    private final boolean retries;
    private final Breaker breaker;
    private final Breaker.Permit permit;
    private final long deadlineAt;
    /** Changed only by the current step, and each step starts after the one before it ends. */
    private final List<Attempt> attempts = new ArrayList<>();
    /**
     * Whether the call has sent again an attempt that LexQ may have run, which it does only once.
     * Changed only by the current step, as {@link #attempts} is.
     */
    private boolean resentMaybeRun;
    private final AtomicBoolean ended = new AtomicBoolean();
    private volatile Runnable stopCurrent;

    final CompletableFuture<Object> ending = new CompletableFuture<>();

    Call(HttpClient http, HttpRequest request, String idempotencyKey, Duration deadline, long deadlineNanos,
            long attemptTimeoutNanos, boolean retries, Breaker breaker, Breaker.Permit permit) {
        this.http = http;
        this.request = request;
        this.idempotencyKey = idempotencyKey;
        this.deadline = deadline;
        this.attemptTimeoutNanos = attemptTimeoutNanos;
        this.retries = retries;
        this.breaker = breaker;
        this.permit = permit;
        this.deadlineAt = System.nanoTime() + deadlineNanos;
    }

    /** Sends the first attempt. */
    void start() {
        guarded(this::attempt).run();
    }

    /**
     * Ends the call without an outcome: the breaker's count stays as it was, a trial is freed for a
     * later call, and the current attempt or wait stops. Returns false when the call had already
     * ended.
     */
    boolean cancel() {
        if (!ended.compareAndSet(false, true)) {
            return false;
        }
        if (breaker != null) {
            breaker.release(permit);
        }
        stopCurrentStep();
        ending.cancel(false);
        return true;
    }

    private void attempt() {
        if (ended.get()) {
            return;
        }
        long now = System.nanoTime();
        long left = deadlineAt - now;
        if (left <= 0) {
            finish(deadlineError());
            return;
        }
        // With retries off, the one attempt has the whole deadline.
        long limit = retries ? Math.min(attemptTimeoutNanos, left) : left;
        Try current = new Try(now, limit, limit == left);
        CompletableFuture<HttpResponse<byte[]>> response = http.sendAsync(request, BoundedBody.HANDLER);
        current.response = response;
        stopCurrent = current::stop;
        // cancel() sets ended before it reads stopCurrent, and this code sets stopCurrent before it
        // reads ended, so one of the two stops the attempt.
        if (ended.get()) {
            current.stop();
            return;
        }
        current.timer = TIMERS.schedule(guarded(() -> timedOut(current)), limit, TimeUnit.NANOSECONDS);
        response.whenComplete((answer, failure) -> {
            if (current.settle()) {
                current.cancelTimer();
                long took = System.nanoTime() - current.startedAt;
                dispatch(() -> answered(current, took, answer, failure));
            }
        });
    }

    private void timedOut(Try current) {
        if (!current.settle()) {
            return;
        }
        current.response.cancel(true);
        long took = System.nanoTime() - current.startedAt;
        dispatch(() -> next(current, new TimedOut(), took));
    }

    private void answered(Try current, long took, HttpResponse<byte[]> answer, Throwable failure) {
        if (ended.get()) {
            return;
        }
        Outcome outcome = failure != null
                ? new Unreached(unwrapped(failure))
                : Answers.classify(answer.statusCode(), answer.body(),
                        answer.headers().firstValue("retry-after").orElse(null));
        if (outcome instanceof Decided decided) {
            finish(decided.decision());
            return;
        }
        next(current, outcome, took);
    }

    /** Records an attempt that did not return a decision, and sends the next one or ends the call. */
    private void next(Try current, Outcome outcome, long took) {
        if (ended.get()) {
            return;
        }
        attempts.add(attemptOf(outcome, took));
        if (outcome instanceof TimedOut && current.wholeDeadline) {
            finish(deadlineError());
            return;
        }
        long wait = retries && attempts.size() < Contract.MAX_ATTEMPTS ? waitBefore(outcome, attempts.size()) : -1;
        if (wait < 0 || wait >= deadlineAt - System.nanoTime()) {
            finish(failure(outcome, current.limit));
            return;
        }
        ScheduledFuture<?> timer = TIMERS.schedule(() -> dispatch(this::attempt), wait, TimeUnit.NANOSECONDS);
        stopCurrent = () -> timer.cancel(false);
        if (ended.get()) {
            timer.cancel(false);
        }
    }

    /** How long to wait before the next attempt, or -1 when the outcome is not retried. */
    private long waitBefore(Outcome outcome, int failedAttempts) {
        if (outcome instanceof TimedOut || outcome instanceof Unreached) {
            return resendMaybeRun(failedAttempts);
        }
        Answered answer = (Answered) outcome;
        if (answer.errorCode() != null) {
            switch (answer.errorCode()) {
                case KEY_IN_USE:
                    // Another request with this key started less than a minute ago and is still running.
                    return Waits.keyInUse(ThreadLocalRandom.current());
                case KEY_SPENT:
                    // LexQ holds a successful decision for this key, made for a different request.
                case QUOTA_EXCEEDED:
                    // The monthly execution quota cannot cover the call.
                case ACTION_FAILED:
                    // An action of a matched rule failed, and running the request again fails the
                    // same way.
                    return -1;
                default:
                    break;
            }
        }
        switch (answer.status()) {
            case 502:
            case 504:
                return resendMaybeRun(failedAttempts);
            case 503:
                return Waits.backoff(failedAttempts, ThreadLocalRandom.current());
            case 429:
                return Waits.rateLimit(answer.retryAfter(), System.currentTimeMillis(), ThreadLocalRandom.current());
            default:
                return -1;
        }
    }

    /**
     * The backoff before sending again an attempt that LexQ may have run, because it timed out, its
     * connection failed, the JDK's HTTP client rejected its reply, or it got a {@code 502} or
     * {@code 504}, or -1 when the call has already done that once. A connection that failed before
     * the request went out counts the same.
     */
    private long resendMaybeRun(int failedAttempts) {
        if (resentMaybeRun) {
            return -1;
        }
        resentMaybeRun = true;
        return Waits.backoff(failedAttempts, ThreadLocalRandom.current());
    }

    private void finish(Object outcome) {
        if (!ended.compareAndSet(false, true)) {
            return;
        }
        stopCurrent = null;
        if (breaker != null) {
            if (outcome instanceof LexqException error && error.attempts().isEmpty()) {
                // The deadline ran out before the first attempt. A call that made no attempt leaves
                // the count as it was, and the trial to the next call.
                breaker.release(permit);
            } else {
                breaker.record(permit, counts(outcome));
            }
        }
        ending.complete(outcome);
    }

    /** Ends the call with a defect in the client, so the caller gets an exception instead of waiting forever. */
    private void fail(Throwable defect) {
        if (!ended.compareAndSet(false, true)) {
            return;
        }
        if (breaker != null) {
            breaker.release(permit);
        }
        stopCurrentStep();
        ending.completeExceptionally(defect);
    }

    private void stopCurrentStep() {
        Runnable stop = stopCurrent;
        if (stop != null) {
            stop.run();
        }
    }

    /**
     * A call that made an attempt adds one to the breaker when its deadline ran out, or its last
     * attempt timed out, could not connect, lost its connection, got a reply the JDK's HTTP client
     * rejected, or got a 5xx. A 5xx that carries {@code P-003} does not: LexQ answered, and one
     * rule's action failed.
     */
    private static boolean counts(Object outcome) {
        if (!(outcome instanceof LexqException error)) {
            return false;
        }
        if (error.reason() != Reason.RESPONSE) {
            return true;
        }
        return error.status().orElse(0) >= 500 && error.errorCode().filter(ACTION_FAILED::equals).isEmpty();
    }

    private LexqException deadlineError() {
        return new LexqException("LexQ did not answer within the " + deadline.toMillis() + " ms deadline",
                Reason.DEADLINE, null, null, null, attempts, idempotencyKey, null);
    }

    private LexqException failure(Outcome outcome, long limit) {
        if (outcome instanceof TimedOut) {
            return new LexqException("LexQ did not answer within the " + millis(limit) + " ms attempt timeout",
                    Reason.TIMEOUT, null, null, null, attempts, idempotencyKey, null);
        }
        if (outcome instanceof Unreached unreached) {
            // The exception that ended the attempt is not kept as the cause. When the reply is not
            // valid HTTP, that exception's message can quote it, and a LexqException never carries
            // a raw reply.
            return new LexqException("Could not reach LexQ: " + unreached.cause().getClass().getName(),
                    Reason.CONNECTION, null, null, null, attempts, idempotencyKey, null);
        }
        Answered answer = (Answered) outcome;
        return new LexqException(answer.message(), Reason.RESPONSE, answer.status(), answer.errorCode(),
                answer.traceId(), attempts, idempotencyKey, null);
    }

    private static Attempt attemptOf(Outcome outcome, long took) {
        Duration duration = Duration.ofNanos(took);
        if (outcome instanceof TimedOut) {
            return new Attempt(Attempt.Outcome.TIMEOUT, null, null, duration);
        }
        if (outcome instanceof Unreached) {
            return new Attempt(Attempt.Outcome.CONNECTION, null, null, duration);
        }
        Answered answer = (Answered) outcome;
        return new Attempt(Attempt.Outcome.RESPONSE, answer.status(), answer.errorCode(), duration);
    }

    private static long millis(long nanos) {
        return (nanos + 500_000) / 1_000_000;
    }

    private static Throwable unwrapped(Throwable failure) {
        while ((failure instanceof CompletionException || failure instanceof ExecutionException)
                && failure.getCause() != null) {
            failure = failure.getCause();
        }
        return failure;
    }

    /** Runs the step on a worker, or here when no worker can start. */
    private void dispatch(Runnable step) {
        onWorker(guarded(step));
    }

    /** Runs the task on a worker, or on this thread when no worker can start, such as when no thread can be created. */
    static void onWorker(Runnable task) {
        try {
            WORKERS.execute(task);
        } catch (Throwable refused) {
            task.run();
        }
    }

    private Runnable guarded(Runnable step) {
        return () -> {
            try {
                step.run();
            } catch (Throwable defect) {
                fail(defect);
            }
        };
    }

    /** One attempt: when it started, how long it may take, and what can stop it. */
    private static final class Try {
        final long startedAt;
        final long limit;
        /** Whether the attempt had all the time left before the deadline. */
        final boolean wholeDeadline;
        private final AtomicBoolean settled = new AtomicBoolean();
        volatile CompletableFuture<HttpResponse<byte[]>> response;
        volatile ScheduledFuture<?> timer;

        Try(long startedAt, long limit, boolean wholeDeadline) {
            this.startedAt = startedAt;
            this.limit = limit;
            this.wholeDeadline = wholeDeadline;
        }

        /** True for the first of the answer, the timer, and a cancel. */
        boolean settle() {
            return settled.compareAndSet(false, true);
        }

        void cancelTimer() {
            ScheduledFuture<?> scheduled = timer;
            if (scheduled != null) {
                scheduled.cancel(false);
            }
        }

        /**
         * Stops the attempt for a cancel. The HTTP client may then close the connection or reset the
         * stream.
         */
        void stop() {
            if (settle()) {
                cancelTimer();
                CompletableFuture<HttpResponse<byte[]>> sent = response;
                if (sent != null) {
                    sent.cancel(true);
                }
            }
        }
    }

    private static ScheduledThreadPoolExecutor timers() {
        ScheduledThreadPoolExecutor timers = new ScheduledThreadPoolExecutor(1, daemonThreads("lexq-sdk-timer-"));
        timers.setRemoveOnCancelPolicy(true);
        timers.setKeepAliveTime(1, TimeUnit.MINUTES);
        timers.allowCoreThreadTimeOut(true);
        return timers;
    }

    /** Daemon threads, so they never keep the JVM from exiting. Idle ones end after a minute. */
    private static ThreadFactory daemonThreads(String prefix) {
        AtomicInteger count = new AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(runnable, prefix + count.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }
}
