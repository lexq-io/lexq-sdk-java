package io.lexq.sdk;

import java.io.IOException;
import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.net.http.HttpClient;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * The open connections that the calls of one {@link LexqClient} share. The JDK's {@code HttpClient}
 * keeps them, and over HTTP/2, once one is open, it sends every request on it. Three things can then fail
 * calls that a new connection would carry:
 *
 * <ul>
 *   <li>A firewall that restarts forgets its connections without telling either end. The
 *       {@code HttpClient} goes on sending on them, and no request gets an answer until the operating
 *       system gives them up. It has no method that closes a connection.
 *   <li>A server takes a limited number of requests at once on one connection. The {@code HttpClient}
 *       refuses the ones past that number instead of letting them wait or opening another connection.
 *   <li>The {@code HttpClient} shuts down for good when its own thread meets an error, such as a full
 *       heap, and then refuses every request. It also goes on counting a request that was canceled before it
 *       went out, so in the end it can refuse every request although none is on the connection.
 * </ul>
 *
 * <p>So this class keeps two {@code HttpClient}s, each called a line here. Attempts use {@link #current}.
 * When it seems lost, some of them try {@link #other}, and the two change places once LexQ has returned a
 * decision there. When its connection is full, attempts wait in {@link #queue} until an answer frees a place,
 * and when that takes long, they use {@link #other} too. While the first ones there wait for too long, new
 * attempts fail at once, so the breaker can open. They also do while LexQ hardly answers in their time, because
 * more requests at once could make it slower.
 *
 * <p>LexQ may only be slow, and a new connection may be the worse one: it may not open, bring no answer, or
 * lead to a server that only sends errors. So attempts stay on {@link #current} until one has ended there
 * without an answer, or LexQ has been silent for long. Then one at a time tries {@link #other}, besides the
 * ones whose call has already lost an attempt on {@link #current}. An attempt that gets no connection goes
 * back, and after one that got nothing there, the others stay on {@link #current} for a while. When LexQ has
 * been silent for long, an error is enough to move the attempts, but then one at a time goes on trying the
 * line that they left.
 */
final class Connections {
    /** How long attempts wait on the open connections of a line, with no answer, before it counts as silent. */
    static final long SILENCE_NANOS = TimeUnit.SECONDS.toNanos(1);

    /**
     * After how much of that time a line seems lost although none of its attempts has ended, and an error on the other
     * line is better than waiting here. It is a little shorter than the default timeout of an attempt, so one attempt
     * that got no answer is enough.
     */
    static final long LONG_SILENCE_NANOS = TimeUnit.SECONDS.toNanos(9);

    /**
     * After this many errors in a row, a line brings no decisions any more, such as when the plan's quota is used up.
     * When an error on the other line then moves the attempts there, none of them tries this one again. An error that
     * says that LexQ is down, such as a {@code 503}, does not count, because LexQ may be up again soon.
     */
    static final int MANY_ERRORS = 5;

    /**
     * An attempt that has no place on the current line may try the other one only while fewer than this many are there,
     * because LexQ may hang on every connection.
     */
    static final int MAX_TRIALS = 10;

    /** How long attempts stay on the current line after one got nothing on the other. */
    static final long PAUSE_NANOS = TimeUnit.SECONDS.toNanos(1);

    /** The longest that an attempt waits for another connection before it goes back to the current line. */
    static final long OPENING_NANOS = TimeUnit.SECONDS.toNanos(2);

    /**
     * An attempt waits for another connection only when it has this many times the time that the last one took to open.
     */
    static final int TIMES_THE_OPENING = 3;

    /**
     * An attempt opened its connection itself when it waited this part of its time for it, a fiftieth. On an open one,
     * that takes far less, and so does a refusal that comes from the {@code HttpClient} and not from a proxy.
     */
    static final int OPENING_PART = 50;

    /** How often {@link #look} runs while attempts are in the queue. */
    static final long LOOK_NANOS = TimeUnit.MILLISECONDS.toNanos(100);

    /**
     * Attempts in the queue use the other line too only while LexQ has owed an answer for less than this time. Later,
     * it may hang, and twice as many callers would wait for it.
     */
    static final long ANSWERING_NANOS = TimeUnit.MILLISECONDS.toNanos(200);

    /**
     * The most attempts at once that leave the queue for a line without an open connection. The {@code HttpClient} has
     * not read the server's limit by then, and RFC 9113 recommends one of at least 100.
     */
    static final int MAX_BEFORE_ANSWER = 100;

    /**
     * How long a connection counts as working after it opened or brought an answer. A firewall may forget an idle one.
     * It is longer than the breaker stays open by default, so the trial call after that can use one that has just
     * opened. It is also how long the other line stays when no attempt uses it.
     */
    static final long FRESH_NANOS = TimeUnit.SECONDS.toNanos(20);

    /**
     * How long a new line stays before another replaces it, because each has a thread and open files. The wait doubles
     * each time, and starts over after the longest one and once a decision has come on the new line. A try that fails
     * counts too, because the JDK leaves files open when it cannot start the thread.
     */
    static final long SHORTEST_WAIT_NANOS = TimeUnit.SECONDS.toNanos(1);
    static final long LONGEST_WAIT_NANOS = TimeUnit.MINUTES.toNanos(10);

    /** The shortest wait while the new line has a connection and no answer, because LexQ then hangs. */
    static final long HANGING_WAIT_NANOS = TimeUnit.SECONDS.toNanos(30);

    /**
     * {@code HttpClient.shutdown()}, which lets the requests that are on their way end and then ends the client's thread
     * and connections, or {@code null} before Java 21. There, only the garbage collector ends them.
     */
    private static final Method SHUTDOWN = shutdownMethod();

    /**
     * Before Java 21, how many {@code HttpClient}s that are no longer used may be left before the first of them is used
     * again instead of a new one. The server has closed its connection by then, or the operating system has given it
     * up, unless a firewall has forgotten it.
     */
    static final int MAX_REPLACED = 6;

    private final Supplier<HttpClient> opener;
    private final LongSupplier nanoClock;
    private final Executor workers;
    /** Runs a task on a worker after {@link #LOOK_NANOS}. */
    private final Executor later;
    /** The line that attempts use unless it seems lost. */
    private Line current;
    /** The line that attempts try when {@link #current} seems lost or is full, or {@code null} while none is needed. */
    private Line other;
    /** Until when attempts stay on {@link #current}, because {@link #other} brought one nothing or could not be made. */
    private long pausedUntil;
    /**
     * Whether that attempt lost its time there. Then attempts stay on {@link #current} until an answer comes, or one of
     * them ends there.
     */
    private boolean currentsTurn;
    /**
     * Whether an error moved the attempts to {@link #current}, and no decision has come there since. Then one at a time
     * tries {@link #other}, which is the line that they left unless another has replaced it.
     */
    private boolean stopgap;
    /**
     * Before Java 21, the {@code HttpClient}s that are no longer used and that the garbage collector has not found yet,
     * the one that has been here longest in front.
     */
    private final Deque<Reference<HttpClient>> replaced = new ArrayDeque<>();
    /** When this class last made {@link #other}, or tried to, because the current line did not answer. */
    private long madeAt;
    /** How long to wait after {@link #madeAt} before making it again. */
    private long wait = SHORTEST_WAIT_NANOS;
    /** Whether the last try to make it failed. */
    private boolean unmade;
    /** When LexQ last answered an attempt on either line, or when {@link #current} began to refuse every attempt. */
    private long answeredAt;
    /**
     * How long the last connection took to open. The {@code HttpClient} does not tell, so this is how long an attempt
     * waited that opened one itself ({@link #OPENING_PART}), or that was the first one of its line.
     */
    private long openingNanos;
    /**
     * About how long LexQ takes for an answer now. A quick answer lowers it at once. A slow one raises it by at most a
     * quarter and 1 ms, because one request can take much longer than the others.
     */
    private long answerNanos;
    /** The attempts that wait for a place, the next one first. The ones that have ended are still in it. */
    private final Deque<Seat> queue = new ArrayDeque<>();
    /** How many attempts in {@link #queue} still wait. It changes only under the lock, but is also read without it. */
    private volatile int queued;
    /** Whether {@link #look} is going to run. */
    private final AtomicBoolean looking = new AtomicBoolean();

    /** One {@code HttpClient}, the attempts that use it now, and what they have shown. */
    private static final class Line {
        /** The value of {@link #places} until an attempt is refused. */
        static final int UNKNOWN = Integer.MAX_VALUE;

        final HttpClient http;
        final long madeAt;
        /** Whether the {@code HttpClient} was in use before, so its connections may be older than the line. */
        final boolean reused;
        /** The attempts that have started here and not ended. */
        int attempts;
        /** The ones among them that have an open connection. */
        int waiting;
        /** How many attempts with an open connection have ended here. */
        int left;
        /** How many places are free on the connection, as far as the refused attempts and the ended ones show. */
        int places = UNKNOWN;
        /** The attempt from the queue that finds out whether a place is free while {@link #places} is unknown. */
        Seat scout;
        /**
         * The ones among those that LexQ received after the last one it has answered. An older one shows nothing about
         * the connection: it hangs in LexQ, because the connection has carried a later one since.
         */
        final Set<Seat> latest = new LinkedHashSet<>();
        /** Since when attempts have been in {@link #latest}, or when the last answer came if that was later. */
        long since;
        /** How long attempts had waited there before {@link #since}, with no answer. */
        long waited;
        /** Whether one of them has ended since the last answer. */
        boolean gaveUp;
        /** The HTTP version of the last answer, or {@code null} before the first one. */
        HttpClient.Version version;
        /** Whether the last answer here was a decision. */
        boolean works;
        /**
         * How many errors have come here in a row. One that says that LexQ is down starts the count over, as a decision
         * does.
         */
        int errors;
        /** Whether a connection has opened here. */
        boolean opened;
        /** When that was. Over HTTP/2, which needs only one connection, the time of the last answer if that was later. */
        long workedAt;
        /** Whether a connection is still being opened for an attempt that is no longer here. */
        boolean opening;
        /** When the last attempt left. */
        long usedAt;
        /** Whether the last attempt that tried this line got no connection in time. */
        boolean unopened;
        /** Whether the {@code HttpClient} refuses every attempt, although no other one is on its connection. */
        boolean refusesAll;
        /** Whether that is because it has shut down, so it has no thread and no connection left. */
        boolean shutDown;

        Line(HttpClient http, boolean reused, long madeAt) {
            this.http = http;
            this.reused = reused;
            this.madeAt = madeAt;
            this.since = madeAt;
            this.usedAt = madeAt;
        }

        boolean overHttp1() {
            return version == HttpClient.Version.HTTP_1_1;
        }

        long silence(long now) {
            return latest.isEmpty() ? waited : waited + (now - since);
        }

        boolean isSilent(long now) {
            return silence(now) >= SILENCE_NANOS;
        }

        boolean isLongSilent(long now) {
            return silence(now) >= LONG_SILENCE_NANOS;
        }

        /** Whether the connection may be lost, because attempts end here without an answer, or wait too long for one. */
        boolean seemsLost(long now) {
            return gaveUp && isSilent(now) || isLongSilent(now);
        }

        /** Makes the line seem lost until its next answer, because it refuses every attempt. */
        void markRefusing(boolean shutDown) {
            refusesAll = true;
            this.shutDown = shutDown;
            waited = LONG_SILENCE_NANOS;
            opened = false;
        }

        /** Whether a firewall may have forgotten its connections, because none has shown for a while that it works. */
        boolean isOld(long now) {
            return version != null && now - workedAt >= FRESH_NANOS;
        }

        /** The same for an {@code HttpClient} that is used again and has not shown it since. */
        boolean mayBeForgotten() {
            return reused && version == null;
        }

        /**
         * Whether a place may be free. When that is unknown, attempts from the queue find it out one after the other,
         * because a refusal can take more than half of the CPU time of an answer. When none has an open connection,
         * they do not wait for each other, because opening one can take long, or fail.
         */
        boolean hasPlace(boolean fromQueue) {
            if (places != UNKNOWN) {
                return places > 0;
            }
            return !fromQueue || scout == null || waiting == 0 && attempts < MAX_BEFORE_ANSWER || overHttp1();
        }

        /** Records that a place has come free. */
        void freePlace() {
            if (attempts == 0) {
                places = UNKNOWN;
            } else if (places != UNKNOWN) {
                places++;
            }
        }

        void opened(long now) {
            unopened = false;
            refusesAll = false;
            if (!opened) {
                opened = true;
                workedAt = now;
            }
        }

        void answered(Seat seat, HttpClient.Version version, long now) {
            this.version = version;
            opened(now);
            if (latest.contains(seat)) {
                Iterator<Seat> older = latest.iterator();
                while (older.next() != seat) {
                    older.remove();
                }
                older.remove();
            }
            waited = 0;
            gaveUp = false;
            since = now;
            if (overHttp1()) {
                places = UNKNOWN;
            } else {
                workedAt = now;
            }
        }
    }

    private enum State {
        /** It has no place yet. */
        WAITING,
        /** It has a place, and its request has no open connection yet. */
        ASKING,
        CONNECTED,
        ENDED
    }

    /**
     * @param workers starts an attempt that has waited for a place, on another thread if there is one. It never throws
     * @param later does so after {@link #LOOK_NANOS}
     */
    Connections(Supplier<HttpClient> opener, LongSupplier nanoClock, Executor workers, Executor later) {
        this.opener = opener;
        this.nanoClock = nanoClock;
        this.workers = workers;
        this.later = later;
        this.answeredAt = nanoClock.getAsLong();
        this.madeAt = answeredAt - LONGEST_WAIT_NANOS;
        this.pausedUntil = answeredAt;
        this.current = new Line(opener.get(), false, answeredAt);
    }

    private static Method shutdownMethod() {
        try {
            return HttpClient.class.getMethod("shutdown");
        } catch (NoSuchMethodException older) {
            return null;
        }
    }

    /**
     * A place for an attempt that starts now. When every place is taken, the attempt has to {@link Seat#await} one,
     * or it has none at all when the queue moves too slowly for it.
     *
     * @param last the place of the call's attempt before it, or {@code null} for the first one
     * @param limitNanos how long the attempt may take
     */
    synchronized Seat take(Seat last, long limitNanos) {
        long now = nanoClock.getAsLong();
        Line line = choose(last, limitNanos, now);
        if (line == current && !current.seemsLost(now)) {
            line = queued > 0 ? null : withPlace(now, false, limitNanos);
        }
        Seat seat = new Seat(null, limitNanos);
        if (line != null) {
            seat.enter(line, now);
        } else if (isSlow(limitNanos, now)) {
            seat.state = State.ENDED;
        }
        return seat;
    }

    /**
     * Whether the queue moves too slowly for an attempt with this time. When LexQ answers fewer calls than come in,
     * the queue grows, and each new attempt would wait longer than the one before it, in the end for nothing.
     */
    private boolean isSlow(long limitNanos, long now) {
        return isBusy(limitNanos)
                || queued > 0 && now - firstInQueue().queuedAt >= Math.min(OPENING_NANOS, limitNanos / 4);
    }

    /**
     * Whether LexQ takes more than half of this time for an answer now. It may have too much to do, and then more
     * requests at once can bring fewer answers in time. So an attempt with this time does not wait for a place, and it
     * does not use the other line because the current one is full.
     */
    private boolean isBusy(long limitNanos) {
        return answerNanos > limitNanos / 2;
    }

    /** The line for an attempt, whether or not it has a free place. {@code last} is the call's attempt before it. */
    private Line choose(Seat last, long limitNanos, long now) {
        Line silent = last != null && last.unanswered ? last.line : null;
        if (currentsTurn || isPaused(now) || silent != null && silent == other) {
            return current;
        }
        boolean hurries = hurries(limitNanos);
        if (hurries && current.overHttp1()) {
            return current;
        }
        if (silent == current && current.overHttp1()) {
            return newerThan(last.endedAt - SILENCE_NANOS, now);
        }
        if (!current.seemsLost(now)) {
            return stopgap && other.attempts == 0 ? other : current;
        }
        renewOther(now);
        if (other == null || hurries && other.opening) {
            return current;
        }
        if (silent != null) {
            // Callers of retries have waited already, so more than one goes at once while the other line is not silent.
            return other.attempts == 0 || !other.isSilent(now) ? other : current;
        }
        return other.attempts == 0 && (!other.mayBeForgotten() || current.isLongSilent(now)) ? other : current;
    }

    /** Whether an attempt with this time left could open another connection, but not wait long enough for an answer. */
    private boolean hurries(long nanos) {
        return nanos < TIMES_THE_OPENING * openingNanos;
    }

    /** Whether an attempt has just got nothing on the other line. */
    private boolean isPaused(long now) {
        return now - pausedUntil < 0;
    }

    /** Lets attempts go to the other line again. */
    private void endPause(long now) {
        pausedUntil = now;
        currentsTurn = false;
    }

    /**
     * The other line if its {@code HttpClient} was made after this time, or the current one. Over HTTP/1.1, a firewall
     * forgets or resets all the open connections at once, and an idle one shows it only when an attempt uses it.
     */
    private Line newerThan(long time, long now) {
        if ((other == null || other.madeAt - time < 0) && canMakeNew()) {
            makeOther(now);
        }
        return other != null && !other.reused && other.madeAt - time >= 0 ? other : current;
    }

    /** The line for an attempt while LexQ answers, or {@code null} when it has to wait for a place. */
    private Line withPlace(long now, boolean fromQueue, long limitNanos) {
        if (!current.seemsLost(now) && current.hasPlace(fromQueue)) {
            return current;
        }
        if (other == null || !other.works || other.isOld(now) || other.isSilent(now) || other.overHttp1()
                || isPaused(now)) {
            return null;
        }
        boolean mayTake = silence(now) < ANSWERING_NANOS && !isBusy(limitNanos);
        return mayTake && other.hasPlace(fromQueue) ? other : null;
    }

    /** How long LexQ has owed the current line an answer without giving one, on either line. */
    private long silence(long now) {
        return Math.min(now - answeredAt, current.silence(now));
    }

    /** Makes the other line when there is none, or when its connections may be lost. */
    private void renewOther(long now) {
        if (otherMayBeLost(now)) {
            makeOther(now);
        }
    }

    private boolean otherMayBeLost(long now) {
        return other == null || other.isSilent(now) || other.attempts == 0 && other.isOld(now);
    }

    /** Makes the other line anew when the last new one has had its time. */
    private void makeOther(long now) {
        long since = now - madeAt;
        if (other != null || unmade) {
            boolean hangs = other != null && other.opened && other.version == null;
            if (since < (hangs ? Math.max(wait, HANGING_WAIT_NANOS) : wait)) {
                return;
            }
        }
        wait = since >= LONGEST_WAIT_NANOS ? SHORTEST_WAIT_NANOS : Math.min(2 * wait, LONGEST_WAIT_NANOS);
        madeAt = now;
        replaceOther(now);
    }

    /** Whether the next line gets a new {@code HttpClient}, and not one that is used again. */
    private boolean canMakeNew() {
        replaced.removeIf(client -> client.get() == null);
        return replaced.size() < MAX_REPLACED;
    }

    private void replaceOther(long now) {
        Line before = other;
        try {
            HttpClient again = canMakeNew() ? null : replaced.remove().get();
            other = again == null ? new Line(opener.get(), false, now) : new Line(again, true, now);
            unmade = false;
        } catch (Throwable noneLeft) {
            // The process has no thread, file, or memory left for one, and the lines it has may still work.
            unmade = true;
            pausedUntil = now + PAUSE_NANOS;
            return;
        }
        if (before != null) {
            retire(before);
        }
    }

    /** Ends the {@code HttpClient} of an unused line, or remembers it where only the garbage collector can end it. */
    private void retire(Line line) {
        if (SHUTDOWN == null) {
            if (!line.shutDown) {
                replaced.add(new WeakReference<>(line.http));
            }
            return;
        }
        try {
            SHUTDOWN.invoke(line.http);
        } catch (Throwable unstopped) {
            // The garbage collector ends it, as it does before Java 21.
        }
    }

    /** Lets the other line go when no attempt has used it for a while. It is called while LexQ answers. */
    private void dropOther(long now) {
        if (other != null && !stopgap && other.attempts == 0 && !other.opening && now - other.usedAt >= FRESH_NANOS) {
            retire(other);
            other = null;
        }
    }

    /** Gives the free places to the attempts that have waited longest, and returns those attempts. */
    private List<Seat> giveOut(long now) {
        List<Seat> given = List.of();
        while (queued > 0) {
            Line line = withPlace(now, true, firstInQueue().limitNanos);
            if (line == null) {
                return given;
            }
            Seat next = nextInQueue();
            next.enter(line, now);
            if (given.isEmpty()) {
                given = new ArrayList<>();
            }
            given.add(next);
        }
        queue.clear();
        return given;
    }

    /** The attempt that has waited longest. There must be one. */
    private Seat firstInQueue() {
        while (queue.element().state != State.WAITING) {
            queue.remove();
        }
        return queue.element();
    }

    /** Takes that attempt from the queue. */
    private Seat nextInQueue() {
        Seat next = firstInQueue();
        queue.remove();
        queued--;
        return next;
    }

    /**
     * Runs the next step of attempts that have just left the queue, and looks after the ones that still wait there. It
     * is called without the lock, because both executors have locks of their own, and the next owner of one can be a
     * virtual thread. Before Java 24, that thread may find no carrier thread to run on, because the virtual threads
     * that wait for the lock of this class keep theirs. No call would end then.
     */
    private void start(List<Seat> given) {
        lookLater();
        given.forEach(seat -> workers.execute(seat.go));
    }

    private void lookLater() {
        if (queued > 0 && looking.compareAndSet(false, true)) {
            try {
                later.execute(this::look);
            } catch (Throwable unscheduled) {
                // The next attempt that waits or ends tries again, and each one in the queue has a timer of its own.
                looking.set(false);
            }
        }
    }

    /** Looks after the attempts in the queue while no answer gives them a place. */
    private void look() {
        looking.set(false);
        List<Seat> given;
        synchronized (this) {
            if (queued == 0) {
                return;
            }
            long now = nanoClock.getAsLong();
            given = silence(now) < SILENCE_NANOS ? spread(now) : giveUp(now);
        }
        lookLater();
        // There may be thousands, so they do not each get a thread.
        given.forEach(seat -> seat.go.run());
    }

    /** Gives out the free places, also those that no answer has shown, and opens the other line for the rest. */
    private List<Seat> spread(long now) {
        for (Line line : new Line[] {current, other}) {
            if (line != null) {
                line.places = Line.UNKNOWN;
                line.scout = null;
            }
        }
        List<Seat> given = giveOut(now);
        if (queued == 0 || silence(now) >= ANSWERING_NANOS || isPaused(now) || isBusy(firstInQueue().limitNanos)) {
            return given;
        }
        if (other == null || !stopgap && otherMayBeLost(now) && now - other.madeAt >= FRESH_NANOS) {
            if (unmade) {
                makeOther(now);
            } else {
                // This has a limit of its own, so that a loss soon after it does not have to wait longer.
                replaceOther(now);
            }
        }
        if (other == null || other.attempts > 0 || other.opening || other.isSilent(now) || other.overHttp1()) {
            return given;
        }
        // The attempt that came last, because the others get a place sooner than a connection opens.
        Seat latest = queue.removeLast();
        while (latest.state != State.WAITING) {
            latest = queue.removeLast();
        }
        queued--;
        latest.enter(other, now);
        List<Seat> all = new ArrayList<>(given);
        all.add(latest);
        return all;
    }

    /** Empties the queue, because LexQ may be down: a few attempts try the other line, and the rest get no place. */
    private List<Seat> giveUp(long now) {
        renewOther(now);
        List<Seat> all = new ArrayList<>(queued);
        while (queued > 0) {
            Seat next = nextInQueue();
            if (next.mayTryOther(now)) {
                next.enter(other, now);
            } else {
                next.state = State.ENDED;
            }
            all.add(next);
        }
        queue.clear();
        return all;
    }

    /** One attempt's place on a line, or in the queue. One that gets no connection at a place may go on from another. */
    final class Seat {
        /** Whether the attempt has tried the other line before and got no connection there. */
        private boolean tried;
        /** Whether the attempt goes to the front of the queue, because it has waited before. */
        private boolean first;
        private final long limitNanos;
        private State state = State.WAITING;
        /** {@code null} while the attempt waits for a place. */
        private Line line;
        /** Whether the attempt came here from the current line, and may go back there when no connection opens. */
        private boolean goesBack;
        private boolean inQueue;
        /** Since when the attempt has been in the queue, from its first time there. */
        private long queuedAt;
        /** The attempt's next step once it has a place, or once it is clear that it gets none. */
        private Runnable go;
        private long askedAt;
        /** When the attempt got its connection. */
        private long sentAt;
        /** Whether that took a fiftieth of the attempt's time or more: then, getting no answer proves nothing. */
        private boolean opener;
        /** Whether the {@code HttpClient} may have been given the request, so a connection may be opening for it. */
        private boolean asked;
        /** How many attempts had left the line when this one came. */
        private int leftBefore;
        private long endedAt;
        /** Whether the attempt had an open connection and got no answer on it. */
        private boolean unanswered;
        /** Whether the {@code HttpClient} refused the attempt, and LexQ's next answer to another one may help. */
        private boolean mayWait;
        private boolean left;
        /** Whether the connection goes on opening although the attempt is no longer here. */
        private boolean opens;

        /** @param before the attempt's place before this one, or {@code null} */
        private Seat(Seat before, long limitNanos) {
            this.limitNanos = limitNanos;
            if (before != null) {
                tried = before.tried;
                first = before.inQueue || before.goesBack;
                inQueue = before.inQueue;
                queuedAt = before.queuedAt;
            }
        }

        private void enter(Line line, long now) {
            this.line = line;
            goesBack = line != current;
            state = State.ASKING;
            askedAt = now;
            leftBefore = line.left;
            line.attempts++;
            if (line.places != Line.UNKNOWN) {
                line.places = Math.max(line.places - 1, 0);
            } else if (inQueue) {
                line.scout = this;
            }
        }

        /** Whether the attempt may try the other line because it has no place on the current one. */
        private boolean mayTryOther(long now) {
            return !tried && other != null && !other.isSilent(now) && other.attempts < MAX_TRIALS;
        }

        /** The {@code HttpClient} that the attempt gives its request to now. */
        HttpClient http() {
            synchronized (Connections.this) {
                asked = true;
                return line.http;
            }
        }

        /** Whether the attempt has no place yet and has to {@link #await} one. */
        boolean waits() {
            synchronized (Connections.this) {
                return state == State.WAITING;
            }
        }

        /** Whether the attempt has a place, and no connection there yet. */
        boolean hasPlace() {
            synchronized (Connections.this) {
                return state == State.ASKING;
            }
        }

        /** Whether the attempt goes back when no connection opens for it here. The current line may refuse every one. */
        boolean goesBack() {
            synchronized (Connections.this) {
                return goesBack && !current.refusesAll;
            }
        }

        /** Waits for a place. {@code go} runs once, on another thread, when the attempt has one or cannot get one. */
        void await(Runnable go) {
            List<Seat> given;
            synchronized (Connections.this) {
                if (state != State.WAITING) {
                    return;
                }
                long now = nanoClock.getAsLong();
                this.go = go;
                if (!inQueue) {
                    inQueue = true;
                    queuedAt = now;
                }
                queued++;
                if (first) {
                    queue.addFirst(this);
                } else {
                    queue.addLast(this);
                }
                given = giveOut(now);
            }
            start(given);
        }

        /** Records that the attempt has its connection. Returns false when the attempt is no longer here. */
        boolean connected() {
            boolean here;
            List<Seat> given;
            synchronized (Connections.this) {
                stopOpening();
                long now = nanoClock.getAsLong();
                here = state != State.ENDED;
                if (line.unopened) {
                    endPause(now);
                }
                if (state != State.CONNECTED) {
                    opener = canHaveOpenedOne(now);
                    if (opener || !line.opened) {
                        openingNanos = now - askedAt;
                    }
                }
                line.opened(now);
                if (state == State.ASKING) {
                    state = State.CONNECTED;
                    sentAt = now;
                    line.waiting++;
                    if (!opener) {
                        if (line.latest.isEmpty()) {
                            line.since = now;
                        }
                        line.latest.add(this);
                    }
                    found();
                }
                given = giveOut(now);
            }
            start(given);
            return here;
        }

        /** Records an answer, whatever it says. {@link #judged} records what it shows. */
        void answered(HttpClient.Version version) {
            List<Seat> given;
            synchronized (Connections.this) {
                stopOpening();
                long now = nanoClock.getAsLong();
                line.answered(this, version, now);
                if (state != State.ENDED) {
                    long most = answerNanos + answerNanos / 4 + TimeUnit.MILLISECONDS.toNanos(1);
                    answerNanos = Math.min(now - askedAt, most);
                    leave(now);
                    line.freePlace();
                }
                dropOther(now);
                unanswered = false;
                answeredAt = now;
                currentsTurn = false;
                given = giveOut(now);
            }
            start(given);
        }

        /**
         * Records whether the answer was a decision. At first, only a decision moves the attempts to the other line,
         * because a new connection can lead to something that answers in LexQ's place, such as a proxy that cannot
         * reach LexQ, while the current one still works. Once the current line has been silent for long, an error moves
         * them too, so callers get it at once instead of waiting. Until a decision has come there, any answer on the old
         * line moves them back.
         *
         * @param down whether it was an error that says that LexQ is down
         */
        void judged(boolean decision, boolean down) {
            List<Seat> given;
            synchronized (Connections.this) {
                line.works = decision;
                line.errors = decision || down ? 0 : line.errors + 1;
                if (line != other) {
                    stopgap &= line != current || !decision;
                    return;
                }
                long now = nanoClock.getAsLong();
                boolean better = decision ? current.isSilent(now) || !current.works
                        : current.isLongSilent(now) || stopgap;
                if (decision) {
                    wait = SHORTEST_WAIT_NANOS;
                }
                if (decision || better) {
                    endPause(now);
                } else {
                    gotNothing(now);
                }
                if (better) {
                    stopgap = !decision && !stopgap && !current.refusesAll && current.errors < MANY_ERRORS;
                    other = current;
                    current = line;
                }
                given = giveOut(now);
            }
            start(given);
        }

        /**
         * Records that the request failed, or that it was canceled. Returns true when LexQ cannot have run it, and
         * {@link #next} may have another place for the attempt.
         *
         * @param shutDown whether the {@code HttpClient} has shut down, so it refuses every request from now on
         */
        boolean failed(Throwable failure, boolean shutDown) {
            boolean mayGoOn;
            List<Seat> given;
            synchronized (Connections.this) {
                long now = nanoClock.getAsLong();
                stopOpening();
                if (state == State.ENDED) {
                    return false;
                }
                boolean connected = state == State.CONNECTED;
                leave(now);
                // A plain IOException comes before the body is sent: the connection is full, the HttpClient has shut
                // down, or a proxy refused. When LexQ cannot be reached, the exception is of another class.
                boolean refused = !connected && failure.getClass() == IOException.class;
                boolean full = refused && !shutDown && !line.overHttp1()
                        && (line.waiting > 0 || line.left != leftBefore);
                // No other attempt fills the connection, so the JDK's client still counts canceled ones there. A proxy
                // refuses only a new connection, so that takes longer.
                boolean stuck = line.opened && !line.overHttp1() && !canHaveOpenedOne(now);
                boolean broken = refused && !full && (shutDown || stuck);
                if (full) {
                    // Since the attempt came, no more places can have come free than attempts have left.
                    line.places = Math.min(line.places, line.left - leftBefore);
                } else {
                    line.freePlace();
                }
                if (connected) {
                    gotNoAnswer(now);
                } else if (!full) {
                    gotNoConnection(now);
                }
                if (broken) {
                    // That shows nothing about LexQ, so a new HttpClient may be used at once, and the attempts that
                    // wait have a second from the first refusal on.
                    endPause(now);
                    if (line == current && !line.refusesAll) {
                        answeredAt = now;
                    }
                    line.markRefusing(shutDown);
                }
                // While one attempt finds out whether the other line is better, the next ones wait for that, and later
                // they go there. But a proxy may refuse both, so they fail when no connection opens there, or after a
                // second.
                boolean useless = refused && line.refusesAll && (line == current || !goesBack)
                        && silence(now) < SILENCE_NANOS;
                boolean otherIsTried = other != null && (other.attempts > 0 || other.opening);
                mayWait = full || useless && (line != current || otherIsTried);
                mayGoOn = mayWait || broken || useless && !isPaused(now) || !connected && goesBack();
                given = giveOut(now);
            }
            start(given);
            return mayGoOn;
        }

        /**
         * Ends an attempt that has no answer, because its time ran out or its caller canceled it. Its place on the
         * connection is free once its request is canceled, and then {@link #passOn} gives it to another attempt.
         */
        void end() {
            synchronized (Connections.this) {
                if (state == State.WAITING) {
                    state = State.ENDED;
                    if (go != null) {
                        go = null;
                        queued--;
                    }
                } else if (state != State.ENDED) {
                    boolean connected = state == State.CONNECTED;
                    long now = nanoClock.getAsLong();
                    leave(now);
                    line.freePlace();
                    if (!connected) {
                        goOnOpening();
                        currentsTurn &= line != current;
                    } else {
                        unanswered = !opener;
                        if (!opener || line != current) {
                            gotNoAnswer(now);
                        }
                    }
                }
            }
        }

        /** Gives the free places to the attempts that have waited longest. */
        void passOn() {
            List<Seat> given;
            synchronized (Connections.this) {
                given = giveOut(nanoClock.getAsLong());
            }
            start(given);
        }

        /** Takes the attempt from here when it still has no connection, and returns whether it did. */
        boolean leaveUnopened() {
            synchronized (Connections.this) {
                if (state != State.ASKING) {
                    return false;
                }
                long now = nanoClock.getAsLong();
                leave(now);
                line.freePlace();
                left = true;
                goOnOpening();
                gotNoConnection(now);
                currentsTurn |= line == other;
                return true;
            }
        }

        /**
         * How long the attempt waits for a connection here before it goes back to the current line. The current one may
         * work, and an answer there takes less time than opening another does.
         */
        long patience(long remaining) {
            synchronized (Connections.this) {
                if (current.overHttp1() || !hurries(remaining)) {
                    return Math.min(OPENING_NANOS, remaining / 4 * 3);
                }
                return line.opened ? remaining / 10 : 0;
            }
        }

        /** Whether {@link #leaveUnopened} took the attempt from here, so what still happens here does not end it. */
        boolean hasLeft() {
            synchronized (Connections.this) {
                return left;
            }
        }

        /** Whether the connection goes on opening although the attempt is no longer here. */
        boolean opens() {
            synchronized (Connections.this) {
                return opens;
            }
        }

        /** The next place for an attempt that got no connection here, or {@code null} when there is none for it. */
        Seat next() {
            synchronized (Connections.this) {
                long now = nanoClock.getAsLong();
                Seat next = new Seat(this, limitNanos);
                if (mayWait && silence(now) < SILENCE_NANOS) {
                    // LexQ answers, so its next answer frees a place, or shows that the other line works.
                    return next.first || !isSlow(limitNanos, now) ? next : null;
                }
                next.tried |= goesBack;
                if (goesBack) {
                    if (current.seemsLost(now)) {
                        next.enter(current, now);
                    }
                    return next;
                }
                renewOther(now);
                if (!next.mayTryOther(now)) {
                    return null;
                }
                next.enter(other, now);
                return next;
            }
        }

        /** Whether enough time has passed since the attempt asked for a connection to open for it. */
        private boolean canHaveOpenedOne(long now) {
            return now - askedAt >= limitNanos / OPENING_PART;
        }

        /** Records that the attempt knows whether a place was free for it. */
        private void found() {
            if (line.scout == this) {
                line.scout = null;
            }
        }

        private void gotNoConnection(long now) {
            if (line == current) {
                currentsTurn = false;
            } else if (goesBack && line == other) {
                line.unopened = true;
                pausedUntil = now + PAUSE_NANOS;
            }
        }

        private void gotNoAnswer(long now) {
            if (line == current) {
                currentsTurn = false;
            } else if (goesBack && line == other && line.since - sentAt <= 0) {
                // No other attempt has got one there either since this one came.
                gotNothing(now);
            }
        }

        /** Keeps attempts from the other line for a while, because one got nothing there. */
        private void gotNothing(long now) {
            pausedUntil = now + PAUSE_NANOS;
            currentsTurn = true;
        }

        /**
         * Lets the connection for this attempt go on opening. The JDK's client closes it when the request is canceled,
         * so calls whose deadline is shorter than the opening would never find one open.
         */
        private void goOnOpening() {
            if (asked && !line.opening && !line.overHttp1()) {
                opens = true;
                line.opening = true;
            }
        }

        private void stopOpening() {
            if (opens) {
                opens = false;
                line.opening = false;
            }
        }

        private void leave(long now) {
            found();
            unanswered = state == State.CONNECTED;
            state = State.ENDED;
            endedAt = now;
            line.usedAt = now;
            line.attempts--;
            if (unanswered) {
                line.left++;
                line.waiting--;
                if (line.latest.remove(this)) {
                    line.gaveUp = true;
                    if (line.latest.isEmpty()) {
                        line.waited += now - line.since;
                    }
                }
            }
        }
    }
}
