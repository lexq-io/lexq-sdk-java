package io.lexq.sdk;

import io.lexq.sdk.Answers.Answered;
import io.lexq.sdk.Answers.Decided;
import io.lexq.sdk.Answers.Outcome;
import io.lexq.sdk.Answers.TimedOut;
import io.lexq.sdk.Answers.Unreached;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * One call while it runs: its attempts, the waits between them, and how it ends. {@link #ending}
 * completes with a {@link DecisionResult}, a {@link LexqException}, or a defect in the client, or is
 * canceled.
 *
 * <p>At most one attempt or wait is current at a time. The attempt's answer, its timer, and
 * {@link #cancel()} race to settle it, and only the first one acts. A step that finds the call ended or
 * its attempt settled sends nothing, or cancels what it has just sent. One attempt can send its request more
 * than once, but only while LexQ cannot have run it.
 */
final class Call {
    /** Handles each answer and runs the fallbacks of the asynchronous form, so no caller's thread blocks. */
    static final ExecutorService WORKERS = Executors.newCachedThreadPool(daemonThreads("lexq-sdk-worker-"));

    /**
     * Ends the attempts that run out of time and starts the attempts that follow a wait. Its tasks
     * only settle an attempt and hand the rest to {@link #WORKERS}. A canceled timer leaves the queue,
     * so a call that ended holds no memory there.
     */
    static final ScheduledThreadPoolExecutor TIMERS = timers();

    /** The attempts that this thread still has to start, while it starts some because no worker can. */
    private static final ThreadLocal<Queue<Runnable>> STARTS = new ThreadLocal<>();

    /**
     * Set while this thread gives a request to an {@code HttpClient}, until that one hands {@link #onWorker} a task for
     * it. One that has shut down hands over none and returns a request that has already failed.
     */
    static final ThreadLocal<Boolean> ASKING = new ThreadLocal<>();

    // The codes of the retry table. A code decides before the status does, because LexQ may move a
    // code to another status.
    static final String KEY_IN_USE = "I-002";
    static final String KEY_SPENT = "I-001";
    static final String QUOTA_EXCEEDED = "B-008";
    static final String ACTION_FAILED = "P-003";

    private final Connections connections;
    /** The request without its body, which each attempt adds. */
    private final HttpRequest.Builder request;
    private final byte[] body;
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
    /** The last attempt's place. Changed only by the current step, as {@link #attempts} is. */
    private Connections.Seat lastSeat;
    private final AtomicBoolean ended = new AtomicBoolean();
    private volatile Runnable stopCurrent;

    final CompletableFuture<Object> ending = new CompletableFuture<>();

    Call(Connections connections, HttpRequest.Builder request, byte[] body, String idempotencyKey,
            Duration deadline, long deadlineNanos, long attemptTimeoutNanos, boolean retries, Breaker breaker,
            Breaker.Permit permit) {
        this.connections = connections;
        this.request = request;
        this.body = body;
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
        forgetAttempt();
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
        try {
            TIMERS.prestartCoreThread();
        } catch (OutOfMemoryError noThread) {
            // Without a timer, nothing would end the attempt in time, so it is not sent.
            finish(failure(new Unreached(noThread), 0));
            return;
        }
        // With retries off, the one attempt has the whole deadline.
        long limit = retries ? Math.min(attemptTimeoutNanos, left) : left;
        Try current = new Try(now, limit, limit == left);
        // The steps that follow the answer set this too, so it is set before the answer can come.
        stopCurrent = current::stop;
        sendOrWait(current, connections.take(lastSeat, limit), null);
        // cancel() sets ended before it reads stopCurrent, and this code sets stopCurrent before it
        // reads ended, so one of the two stops the attempt.
        if (ended.get()) {
            current.stop();
            return;
        }
        current.timer = TIMERS.schedule(guarded(() -> timedOut(current)), limit, TimeUnit.NANOSECONDS);
        if (current.isSettled()) {
            current.cancelTimers();
        }
    }

    /**
     * Sends the attempt's request from this place, or once it has one. When it gets none, the attempt fails.
     *
     * @param refusal why the last place did not take the request, or {@code null} for the first one
     */
    private void sendOrWait(Try current, Connections.Seat seat, Throwable refusal) {
        if (seat.hasPlace()) {
            send(current, seat);
            return;
        }
        current.sending = new Sending(seat);
        if (!seat.waits()) {
            refuse(current, refusal);
            return;
        }
        // By then it has a place or can get none, so it waits only once.
        seat.await(guarded(() -> sendOrWait(current, seat, refusal)));
        if (current.isSettled()) {
            // The attempt ended before it could wait.
            current.end();
        }
    }

    /** Sends the attempt's request from this place. When it gets no connection there, it may go on from another. */
    private void send(Try current, Connections.Seat seat) {
        Sending sending;
        BoundedBody reader;
        CompletableFuture<HttpResponse<byte[]>> response;
        boolean shutDown;
        try {
            sending = new Sending(seat);
            current.sending = sending;
            reader = new BoundedBody();
            ASKING.set(true);
            // A copy, because the builder would keep the body, and the body keeps the place and its HttpClient.
            response = seat.http().sendAsync(request.copy().POST(new Body(body, seat)).build(), reader);
            shutDown = response.isDone() && ASKING.get() != null;
        } catch (Throwable unsent) {
            seat.failed(unsent, false);
            throw unsent;
        } finally {
            ASKING.remove();
        }
        sending.response = response;
        // The response completes however the request ends: with an answer, a failure, or a cancel.
        response.whenComplete((answer, failure) -> {
            boolean mayGoOn = false;
            if (failure == null) {
                seat.answered(answer.version());
            } else {
                mayGoOn = seat.failed(unwrapped(failure), shutDown);
            }
            reader.stop();
            if (seat.hasLeft()) {
                return;
            }
            if (mayGoOn) {
                guarded(() -> goOn(current, seat, unwrapped(failure))).run();
                return;
            }
            long took = System.nanoTime() - current.startedAt;
            Runnable step = guarded(() -> answered(current, took, answer, failure));
            if (current.settle()) {
                onWorker(step);
                current.cancelTimers();
            }
        });
        if (seat.goesBack()) {
            goBackLater(current, sending);
        }
        if (current.isSettled()) {
            // The attempt ended while this request was on its way.
            current.end();
        }
    }

    /** Sends an attempt that got no connection at one place from another, or ends it when there is none for it. */
    private void goOn(Try current, Connections.Seat seat, Throwable refusal) {
        if (current.isSettled()) {
            return;
        }
        Connections.Seat next = seat.next();
        if (next != null) {
            sendOrWait(current, next, refusal);
        } else {
            refuse(current, refusal);
        }
    }

    private void refuse(Try current, Throwable refusal) {
        if (current.settle()) {
            current.cancelTimers();
            Throwable reason = refusal != null ? refusal : new IOException("No connection had a place");
            answered(current, System.nanoTime() - current.startedAt, null, reason);
        }
    }

    /**
     * Sends the attempt from the current line again when no other connection opens for it in most of the time it has
     * left. The current one may work, and an answer there takes less time than opening another does.
     */
    private void goBackLater(Try current, Sending sending) {
        Runnable goBack = guarded(() -> {
            if (!current.isSettled() && sending.leaveUnopened()) {
                goOn(current, sending.seat, null);
            }
        });
        current.move = TIMERS.schedule(() -> onWorker(goBack), sending.seat.patience(current.remaining()),
                TimeUnit.NANOSECONDS);
    }

    private void timedOut(Try current) {
        if (!current.settle()) {
            return;
        }
        current.cancelTimers();
        current.end();
        long took = System.nanoTime() - current.startedAt;
        dispatch(() -> next(current, new TimedOut(), took));
    }

    private void answered(Try current, long took, HttpResponse<byte[]> answer, Throwable failure) {
        if (ended.get()) {
            return;
        }
        Outcome outcome;
        if (failure != null) {
            outcome = new Unreached(unwrapped(failure));
        } else {
            outcome = Answers.classify(answer.statusCode(), answer.body(),
                    answer.headers().firstValue("retry-after").orElse(null));
            boolean down = outcome instanceof Answered error && saysDown(error.status(), error.errorCode());
            current.sending.seat.judged(outcome instanceof Decided, down);
        }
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
        lastSeat = current.sending.seat;
        if (outcome instanceof TimedOut && current.wholeDeadline) {
            finish(deadlineError());
            return;
        }
        long wait = retries && attempts.size() < Contract.MAX_ATTEMPTS ? waitBefore(outcome, attempts.size()) : -1;
        if (wait < 0 || wait >= deadlineAt - System.nanoTime()) {
            finish(failure(outcome, current.limit));
            return;
        }
        Runnable again = guarded(this::attempt);
        ScheduledFuture<?> timer = TIMERS.schedule(() -> onWorker(again), wait, TimeUnit.NANOSECONDS);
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
        if (breaker != null) {
            if (outcome instanceof LexqException error && error.attempts().isEmpty()) {
                // The deadline ran out before the first attempt, or no thread could start for it. A
                // call that made no attempt leaves the count as it was, and the trial to the next call.
                breaker.release(permit);
            } else {
                breaker.record(permit, counts(outcome));
            }
        }
        ending.complete(outcome);
        forgetAttempt();
    }

    /** Ends the call with a defect in the client, so the caller gets an exception instead of waiting forever. */
    private void fail(Throwable defect) {
        if (!ended.compareAndSet(false, true)) {
            return;
        }
        try {
            if (breaker != null) {
                breaker.release(permit);
            }
            stopCurrentStep();
        } finally {
            // As a value, because a future takes memory to complete with an exception, and there may be none.
            ending.complete(defect);
            forgetAttempt();
        }
    }

    private void stopCurrentStep() {
        Runnable stop = stopCurrent;
        if (stop != null) {
            stop.run();
        }
    }

    /** The application may keep the call's future, and these would keep an {@code HttpClient} that is no longer used. */
    private void forgetAttempt() {
        stopCurrent = null;
        lastSeat = null;
    }

    /**
     * A call that made an attempt adds one to the breaker when no answer ended it, whatever kept the
     * answer away, or when it ended with an error that says that LexQ is down. A call that made none
     * does not get here.
     */
    private static boolean counts(Object outcome) {
        if (!(outcome instanceof LexqException error)) {
            return false;
        }
        if (error.reason() != Reason.RESPONSE) {
            return true;
        }
        return saysDown(error.status().orElse(0), error.errorCode().orElse(null));
    }

    /**
     * Whether an error says that LexQ is down. A 5xx does, unless it carries {@code P-003}: then LexQ answered, and one
     * rule's action failed.
     */
    private static boolean saysDown(int status, String errorCode) {
        return status >= 500 && !ACTION_FAILED.equals(errorCode);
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

    /**
     * Runs the task on a worker, or on this thread when no worker can start, such as when no thread can be
     * created. It never throws, because the JDK's HTTP client shuts down for good when its executor does.
     */
    static void onWorker(Runnable task) {
        ASKING.remove();
        try {
            WORKERS.execute(task);
        } catch (Throwable refused) {
            try {
                task.run();
            } catch (Throwable thrown) {
                // On a worker, this would have ended the worker and nothing else.
            }
        }
    }

    /**
     * Starts an attempt that has waited for a place, on a worker or, when no worker can start, on this thread. It
     * never throws. An attempt that gets its connection can give the next one a place, so on this thread they start
     * one after another: a hundred of them inside each other could overflow its stack.
     */
    static void startAttempt(Runnable attempt) {
        try {
            WORKERS.execute(attempt);
        } catch (Throwable refused) {
            startHere(attempt);
        }
    }

    private static void startHere(Runnable attempt) {
        try {
            Queue<Runnable> others = STARTS.get();
            if (others != null) {
                others.add(attempt);
                return;
            }
            others = new LinkedList<>();
            STARTS.set(others);
            for (Runnable next = attempt; next != null; next = others.poll()) {
                next.run();
            }
        } catch (Throwable full) {
            // There is no memory either. The timers of the attempts that did not start end them.
        }
        STARTS.remove();
    }

    /** Runs the task on a worker after {@link Connections#LOOK_NANOS}. */
    static void afterALook(Runnable task) {
        TIMERS.schedule(() -> onWorker(task), Connections.LOOK_NANOS, TimeUnit.NANOSECONDS);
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

    /**
     * The body of one attempt. The JDK's HTTP client subscribes to it once the attempt has an open connection,
     * so it also tells when the attempt has one.
     */
    private static final class Body implements HttpRequest.BodyPublisher {
        private final HttpRequest.BodyPublisher bytes;
        private final Connections.Seat seat;

        Body(byte[] body, Connections.Seat seat) {
            this.bytes = HttpRequest.BodyPublishers.ofByteArray(body);
            this.seat = seat;
        }

        @Override
        public long contentLength() {
            return bytes.contentLength();
        }

        @Override
        public void subscribe(Flow.Subscriber<? super ByteBuffer> subscriber) {
            if (seat.connected()) {
                bytes.subscribe(subscriber);
                return;
            }
            // No one waits for this answer. The JDK's client then resets the request, without a body, and keeps an
            // HTTP/2 connection open for the next one.
            subscriber.onSubscribe(NOTHING);
            subscriber.onError(new IOException("The attempt has ended"));
        }

        private static final Flow.Subscription NOTHING = new Flow.Subscription() {
            @Override
            public void request(long n) {
            }

            @Override
            public void cancel() {
            }
        };
    }

    /** One request of an attempt, and its place on a line. */
    private static final class Sending {
        /** How long a connection may go on opening once its attempt needs it no longer. */
        private static final long OPENING_MS = Contract.ATTEMPT_TIMEOUT_MS;

        final Connections.Seat seat;
        /** {@code null} until the request is on its way. */
        volatile CompletableFuture<HttpResponse<byte[]>> response;

        Sending(Connections.Seat seat) {
            this.seat = seat;
        }

        void end() {
            seat.end();
            stop();
            seat.passOn();
        }

        /** Ends the request when it still has no connection, and returns whether it had none. */
        boolean leaveUnopened() {
            if (!seat.leaveUnopened()) {
                return false;
            }
            stop();
            return true;
        }

        /** Canceling the request makes the HTTP client close the connection or reset the stream. */
        private void stop() {
            CompletableFuture<HttpResponse<byte[]>> sent = response;
            if (sent == null) {
                return;
            }
            if (!seat.opens()) {
                sent.cancel(true);
                return;
            }
            // The connection goes on opening for the next attempt, but not forever.
            try {
                ScheduledFuture<?> longest = TIMERS.schedule(() -> sent.cancel(true), OPENING_MS, TimeUnit.MILLISECONDS);
                sent.whenComplete((answer, failure) -> longest.cancel(false));
            } catch (Throwable unscheduled) {
                sent.cancel(true);
            }
        }
    }

    /** One attempt: its request, when it started, how long it may take, and what can stop it. */
    private static final class Try {
        final long startedAt;
        final long limit;
        /** Whether the attempt had all the time left before the deadline. */
        final boolean wholeDeadline;
        private final AtomicBoolean settled = new AtomicBoolean();
        /** The request that is on its way, or that waits for a place. */
        volatile Sending sending;
        /** Ends the attempt when its time is up. */
        volatile ScheduledFuture<?> timer;
        /** Moves the attempt to the current line when no other connection has opened for it in time. */
        volatile ScheduledFuture<?> move;

        Try(long startedAt, long limit, boolean wholeDeadline) {
            this.startedAt = startedAt;
            this.limit = limit;
            this.wholeDeadline = wholeDeadline;
        }

        /** True for the first of the answer, the timer, and a cancel. */
        boolean settle() {
            return settled.compareAndSet(false, true);
        }

        boolean isSettled() {
            return settled.get();
        }

        long remaining() {
            return startedAt + limit - System.nanoTime();
        }

        void cancelTimers() {
            for (ScheduledFuture<?> scheduled : new ScheduledFuture<?>[] {timer, move}) {
                if (scheduled != null) {
                    scheduled.cancel(false);
                }
            }
        }

        /** Stops the attempt for a cancel. */
        void stop() {
            if (settle()) {
                cancelTimers();
                end();
            }
        }

        /** Ends the request of an attempt that got no answer. */
        void end() {
            Sending last = sending;
            if (last != null) {
                last.end();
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
