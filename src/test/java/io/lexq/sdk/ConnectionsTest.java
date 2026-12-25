package io.lexq.sdk;

import static java.net.http.HttpClient.Version.HTTP_1_1;
import static java.net.http.HttpClient.Version.HTTP_2;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.net.ConnectException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import javax.net.ssl.SSLHandshakeException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Which {@code HttpClient} each attempt uses, with a clock that the test moves and no server. */
class ConnectionsTest {
    private static final long MILLI = TimeUnit.MILLISECONDS.toNanos(1);
    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);
    /** Where the client's clock starts. System.nanoTime() may start anywhere and overflow, as this one soon does. */
    private static final long START = Long.MAX_VALUE - 5 * SECOND / 2;
    /** How long an attempt takes at most in these tests. */
    private static final long LIMIT = 10 * SECOND;
    /** How the JDK's client fails a request that it does not send. */
    private static final IOException REFUSED = new IOException("too many concurrent streams");
    /** How it fails a request that the server resets. */
    private static final IOException RESET = new IOException("Received RST_STREAM: Internal error");
    /** How it fails a request when LexQ cannot be reached. */
    private static final IOException UNREACHED = new ConnectException("Connection refused");

    private final AtomicLong clock = new AtomicLong();
    private final List<HttpClient> made = new ArrayList<>();
    /** Whether the process has no thread left for another client. */
    private boolean noThread;
    /** How often the connections have made a client or tried to. */
    private int tries;
    /** What the connections do 100 ms later, which a test does itself. */
    private final Deque<Runnable> looks = new ArrayDeque<>();
    /** The attempts that have left the queue, in that order. */
    private final Deque<Connections.Seat> gone = new ArrayDeque<>();
    /** Whether the connections have held their lock while they gave another thread a task. */
    private boolean heldTheLock;
    private final Connections connections = new Connections(() -> {
        tries++;
        if (noThread) {
            throw new OutOfMemoryError("unable to create native thread");
        }
        made.add(HttpClient.newHttpClient());
        return made.get(made.size() - 1);
    }, () -> START + clock.get(), attempt -> {
        noteTheLock();
        attempt.run();
    }, look -> {
        noteTheLock();
        looks.add(look);
    });

    private void noteTheLock() {
        heldTheLock |= Thread.holdsLock(connections);
    }

    /** An executor can have to wait for a virtual thread that finds no carrier thread while others wait for this lock. */
    @AfterEach
    void noThreadGetsATaskUnderTheLock() {
        assertFalse(heldTheLock);
    }

    /** The first attempt of a call, which has no connection yet. */
    private Connections.Seat take() {
        return take(null);
    }

    /** An attempt of the call that has had this one. */
    private Connections.Seat take(Connections.Seat last) {
        return connections.take(last, LIMIT);
    }

    /** The first attempt of a call, which waits for its answer on an open connection. */
    private Connections.Seat send() {
        return open(take());
    }

    /** The same, on the client with this number. */
    private Connections.Seat sendOn(int client) {
        Connections.Seat seat = take();
        assertEquals(client, client(seat));
        return open(seat);
    }

    /** The first attempt of a call, whose request the client has been given. */
    private Connections.Seat ask() {
        Connections.Seat seat = take();
        seat.http();
        return seat;
    }

    private static Connections.Seat open(Connections.Seat seat) {
        assertTrue(seat.connected());
        return seat;
    }

    /** Gives the attempt LexQ's decision. */
    private static void decide(Connections.Seat seat) {
        seat.answered(HTTP_2);
        seat.judged(true, false);
    }

    /** Gives the attempt an error that says that LexQ is down, such as a 503. */
    private static void fail(Connections.Seat seat) {
        seat.answered(HTTP_2);
        seat.judged(false, true);
    }

    /** Gives the attempt another error, such as the 403 that every call gets after the quota is used up. */
    private static void deny(Connections.Seat seat) {
        seat.answered(HTTP_2);
        seat.judged(false, false);
    }

    /** Lets the first client seem lost: this attempt has waited there for a second and ended without an answer. */
    private Connections.Seat lose() {
        decide(send());
        Connections.Seat unanswered = send();
        clock.addAndGet(SECOND);
        unanswered.end();
        return unanswered;
    }

    /** This many attempts on the open connection of the first client. */
    private List<Connections.Seat> fill(int places) {
        List<Connections.Seat> onIt = new ArrayList<>();
        for (int place = 0; place < places; place++) {
            onIt.add(send());
        }
        return onIt;
    }

    /** Lets the attempt wait for a place. */
    private Connections.Seat queue(Connections.Seat seat) {
        assertTrue(seat.waits());
        seat.await(() -> gone.add(seat));
        return seat;
    }

    /** Refuses the attempt, because its connection is full, and lets it wait for a place. */
    private Connections.Seat refuse(Connections.Seat seat) {
        assertTrue(seat.failed(REFUSED, false));
        return queue(seat.next());
    }

    /** What the connections do 100 ms after an attempt had to wait. */
    private void look() {
        assertEquals(1, looks.size());
        clock.addAndGet(Connections.LOOK_NANOS);
        looks.remove().run();
    }

    /** Lets an attempt open the other client's connection, because the first client's is full. One more waits. */
    private Connections.Seat openOther() {
        refuse(take());
        Connections.Seat opener = queue(take());
        look();
        refuse(gone.remove());
        assertSame(opener, gone.remove());
        assertEquals(1, client(opener));
        return opener;
    }

    /**
     * Lets 100 ms pass in which one more attempt comes and LexQ answers one on the first client, whose connection is
     * full again right away. Returns the attempts that went to the other client.
     */
    private List<Connections.Seat> passTime(Deque<Connections.Seat> onIt) {
        queue(take());
        onIt.remove().answered(HTTP_2);
        assertEquals(0, client(gone.element()));
        onIt.add(open(gone.remove()));
        look();
        assertEquals(0, client(gone.element()));
        refuse(gone.remove());
        return gone();
    }

    /** Checks for more than a second that attempts wait for a place on the first client, whose connection is full. */
    private void assertOnlyTheFirstClientIsUsed(Deque<Connections.Seat> onIt) {
        queue(take());
        queue(take());
        for (int look = 0; look < 12; look++) {
            assertEquals(List.of(), passTime(onIt));
        }
    }

    /** The attempt that opens another connection next, which happens within a second. */
    private Connections.Seat nextToOpen(Deque<Connections.Seat> onIt) {
        queue(take());
        for (int look = 0; look < 10; look++) {
            List<Connections.Seat> elsewhere = passTime(onIt);
            if (!elsewhere.isEmpty()) {
                assertEquals(1, elsewhere.size());
                return elsewhere.get(0);
            }
        }
        throw new AssertionError("No attempt opened another connection");
    }

    /** The attempts that have left the queue since the last time. */
    private List<Connections.Seat> gone() {
        List<Connections.Seat> seats = List.copyOf(gone);
        gone.clear();
        return seats;
    }

    /** The number of the client that an attempt uses, in the order in which they were made. */
    private int client(Connections.Seat seat) {
        assertTrue(seat.hasPlace());
        return made.indexOf(seat.http());
    }

    /**
     * The client that the next call uses. Its attempt ends before it has a connection, which shows nothing, but which
     * ends the turn of the first client if it has one.
     */
    private int next() {
        Connections.Seat seat = take();
        int client = client(seat);
        seat.end();
        return client;
    }

    @ParameterizedTest
    @EnumSource(names = {"HTTP_1_1", "HTTP_2"})
    void anyNumberOfAttemptsStartOnTheFirstClientWhileItAnswers(HttpClient.Version version) {
        send().answered(version);
        for (int attempt = 0; attempt < 1000; attempt++) {
            assertEquals(0, client(take()));
            send();
        }
    }

    @ParameterizedTest
    @EnumSource(names = {"HTTP_1_1", "HTTP_2"})
    void callsStayOnTheFirstClientUntilAnAttemptHasEndedThereWithoutAnAnswer(HttpClient.Version version) {
        send().answered(version);
        Connections.Seat late = send();
        clock.set(Connections.LONG_SILENCE_NANOS - 1);
        assertEquals(0, next());
        late.end();
        assertEquals(1, next());
    }

    @Test
    void anAttemptMayAlsoWaitForNineSecondsUntilTheNextOnesTryAnotherClient() {
        send();
        clock.set(9 * SECOND - 1);
        assertEquals(0, next());
        clock.incrementAndGet();
        assertEquals(1, next());
    }

    @Test
    void theTimeThatAttemptsWaitAddsUpUntilAnAnswerComes() {
        for (int round = 0; round < 3; round++) {
            // Time in which two attempts wait counts once, and time in which none does not count.
            Connections.Seat canceled = send();
            Connections.Seat reset = send();
            clock.addAndGet(300 * MILLI);
            canceled.end();
            assertFalse(reset.failed(RESET, false));
            clock.addAndGet(3600 * SECOND);
            assertEquals(0, next());
        }
        Connections.Seat answered = send();
        clock.addAndGet(100 * MILLI - 1);
        assertEquals(0, next());
        clock.incrementAndGet();
        assertEquals(1, next());
        answered.answered(HTTP_2);
        Connections.Seat unanswered = send();
        clock.addAndGet(100 * MILLI);
        unanswered.end();
        assertEquals(0, next());
    }

    @Test
    void anAnswerStartsTheSecondAgainForTheAttemptsThatStillWait() {
        Connections.Seat answered = send();
        send();
        clock.set(SECOND);
        send().end();
        answered.answered(HTTP_2);
        clock.addAndGet(SECOND);
        // Another one has waited for a second since then, but none has ended.
        assertEquals(0, next());
        send().end();
        assertEquals(1, next());
    }

    @Test
    void anAttemptThatHangsShowsNothingOnceALaterOneHasItsAnswer() {
        Connections.Seat hangs = send();
        Connections.Seat alsoHangs = send();
        decide(send());
        clock.addAndGet(Connections.LONG_SILENCE_NANOS);
        // The connection has carried an answer since then, so LexQ takes long for this request alone.
        hangs.end();
        assertEquals(0, next());
        Connections.Seat later = send();
        clock.addAndGet(SECOND);
        alsoHangs.end();
        assertEquals(0, next());
        later.end();
        assertEquals(1, next());
    }

    @ParameterizedTest
    @ValueSource(longs = {-1, 0})
    void anAttemptThatOpenedItsConnectionShowsNothingWhenNoAnswerComesInTheRestOfItsTime(long offset) {
        decide(send());
        Connections.Seat opener = take();
        clock.addAndGet(LIMIT / Connections.OPENING_PART + offset);
        open(opener);
        clock.addAndGet(Connections.LONG_SILENCE_NANOS);
        int client = offset < 0 ? 1 : 0;
        assertEquals(client, next());
        opener.end();
        // LexQ may only have needed more time than was left, and the next ones find that connection open.
        assertEquals(List.of(client, client), List.of(next(), client(take(opener))));
    }

    @Test
    void aConnectionThatBreaksShowsItHoweverLongItTookToOpen() {
        send().answered(HTTP_1_1);
        Connections.Seat opener = take();
        clock.addAndGet(LIMIT / Connections.OPENING_PART);
        assertFalse(open(opener).failed(RESET, false));
        assertEquals(1, client(take(opener)));
    }

    @Test
    void anAttemptThatOpenedTheOtherConnectionAndGotNoAnswerKeepsTheNextOnesFromIt() {
        lose();
        // By now, the clock has overflowed.
        clock.addAndGet(2 * SECOND);
        Connections.Seat opener = ask();
        clock.addAndGet(LIMIT / Connections.OPENING_PART);
        open(opener);
        clock.addAndGet(SECOND);
        opener.end();
        // The first client may work again, and an open breaker lets only one call through every 10 seconds.
        assertEquals(0, client(take(opener)));
        clock.addAndGet(SECOND);
        sendOn(0).end();
        assertEquals(1, next());
    }

    @Test
    void anAttemptThatOpenedTheFirstConnectionAndGotNoAnswerDoesNotEndTheTurnOfTheFirstClient() {
        lose();
        sendOn(1).end();
        clock.addAndGet(2 * SECOND);
        Connections.Seat opener = take();
        assertEquals(0, client(opener));
        clock.addAndGet(LIMIT / Connections.OPENING_PART);
        open(opener).end();
        sendOn(0).end();
        assertEquals(1, next());
    }

    @Test
    void aCallStaysWhereItsAttemptHasOpenedAConnectionOverHttp11() {
        send().answered(HTTP_1_1);
        Connections.Seat opener = take();
        clock.addAndGet(LIMIT / Connections.OPENING_PART);
        open(opener);
        clock.addAndGet(SECOND);
        opener.end();
        assertEquals(0, client(take(opener)));
    }

    /** The first attempt of the first client, which opens a connection in this time and gets an answer. */
    private void openIn(long nanos, HttpClient.Version version) {
        Connections.Seat opener = take();
        clock.addAndGet(nanos);
        open(opener).answered(version);
        opener.judged(true, false);
    }

    @Test
    void anAttemptWithoutTheTimeToOpenAnotherConnectionStaysUntilOneIsOpen() {
        openIn(100 * MILLI, HTTP_2);
        lose();
        long less = 300 * MILLI - 1;
        Connections.Seat opener = connections.take(null, less);
        assertEquals(1, client(opener));
        // It has another one opened, and goes back at once.
        assertEquals(0, opener.patience(less));
        assertEquals((less + 1) / 4 * 3, opener.patience(less + 1));
        opener.end();
        assertEquals(0, client(connections.take(null, less)));
        Connections.Seat waits = connections.take(null, less + 1);
        assertEquals(1, client(waits));
        waits.end();
        clock.addAndGet(100 * MILLI);
        assertFalse(opener.connected());
        // A service with few calls may make its next one much later.
        clock.addAndGet(30 * SECOND);
        Connections.Seat next = connections.take(null, less);
        assertEquals(1, client(next));
        // The connection may be closed again by now, so this one does not wait long either.
        assertEquals(20 * MILLI, next.patience(200 * MILLI));
    }

    @Test
    void anAttemptWithoutTheTimeToOpenAnotherConnectionStaysOverHttp11() {
        openIn(100 * MILLI, HTTP_1_1);
        Connections.Seat broken = send();
        assertFalse(broken.failed(RESET, false));
        assertEquals(0, client(connections.take(broken, 300 * MILLI - 1)));
        assertEquals(1, made.size());
        Connections.Seat retry = connections.take(broken, 300 * MILLI);
        assertEquals(1, client(retry));
        // Back there, it may have to open a connection too, so it is no better off when it goes back early.
        assertEquals(75 * MILLI, retry.patience(100 * MILLI));
    }

    @Test
    void eachConnectionThatOpensTellsHowLongThatTakes() {
        // The first one takes longer, because the JVM has just started.
        Connections.Seat seat = take();
        clock.addAndGet(4 * SECOND);
        decide(open(seat));
        assertEquals(LIMIT / 10, seat.patience(LIMIT));
        openIn(200 * MILLI, HTTP_2);
        assertEquals(Connections.OPENING_NANOS, seat.patience(LIMIT));
        // The JDK's client may send a request again itself, long after the first time.
        Connections.Seat sentAgain = send();
        clock.addAndGet(5 * SECOND);
        assertTrue(sentAgain.connected());
        assertEquals(Connections.OPENING_NANOS, seat.patience(LIMIT));
        sentAgain.end();
        assertEquals(1, next());
    }

    @Test
    void aClientThatHasShutDownIsNotTakenForAFullConnectionAlthoughOthersUseIt() {
        decide(send());
        fill(2);
        Connections.Seat refused = take();
        assertTrue(refused.failed(REFUSED, true));
        assertEquals(1, client(refused.next()));
    }

    @Test
    void oneCallAtATimeTriesAnotherClient() {
        lose();
        Connections.Seat trial = take();
        assertEquals(1, client(trial));
        assertEquals(List.of(0, 0), List.of(client(take()), client(take())));
        open(trial);
        assertEquals(0, next());
    }

    @Test
    void callsThatHaveLostAnAttemptDoNotWaitForTheOneThatTries() {
        Connections.Seat unanswered = lose();
        sendOn(1);
        for (int retry = 0; retry < 100; retry++) {
            assertEquals(1, client(take(unanswered)));
        }
        clock.addAndGet(SECOND);
        // That client does not answer either.
        assertEquals(0, client(take(unanswered)));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2})
    void callsStayForASecondAfterAnAttemptThatGotNothingOnTheOtherClient(int way) {
        lose();
        List.<Consumer<Connections.Seat>>of(Connections.Seat::end, seat -> assertFalse(seat.failed(RESET, false)),
                ConnectionsTest::fail).get(way).accept(sendOn(1));
        Connections.Seat onFirst = sendOn(0);
        clock.addAndGet(SECOND - 1);
        onFirst.end();
        assertEquals(0, next());
        clock.incrementAndGet();
        assertEquals(1, next());
    }

    @Test
    void theFirstClientThenHasItsTurnUntilItHasShownSomething() {
        lose();
        for (Consumer<Connections.Seat> shows : List.<Consumer<Connections.Seat>>of(seat -> open(seat).end(),
                seat -> assertFalse(open(seat).failed(RESET, false)),
                seat -> assertFalse(seat.failed(UNREACHED, false)), Connections.Seat::end)) {
            sendOn(1).end();
            clock.addAndGet(2 * SECOND);
            Connections.Seat onFirst = take();
            assertEquals(List.of(0, 0), List.of(client(onFirst), client(take())));
            shows.accept(onFirst);
            assertEquals(1, next());
        }
        sendOn(1).end();
        clock.addAndGet(2 * SECOND);
        decide(sendOn(0));
        // It answers, so its turn is over, and the next silence there counts like the first one.
        send();
        clock.addAndGet(Connections.LONG_SILENCE_NANOS);
        assertEquals(1, next());
    }

    @Test
    void anAttemptThatEndsOnTheOtherClientDoesNotEndTheTurnOfTheFirstOne() {
        Connections.Seat unanswered = lose();
        Connections.Seat trial = sendOn(1);
        Connections.Seat retry = take(unanswered);
        assertEquals(1, client(retry));
        trial.end();
        retry.end();
        clock.addAndGet(SECOND);
        assertEquals(0, next());
    }

    @Test
    void anotherRequestThatGetsTheOtherConnectionDoesNotEndThePause() {
        Connections.Seat unanswered = lose();
        Connections.Seat late = ask();
        assertTrue(late.leaveUnopened());
        assertFalse(late.connected());
        Connections.Seat trial = sendOn(1);
        Connections.Seat retry = take(unanswered);
        assertEquals(1, client(retry));
        trial.end();
        open(retry);
        assertEquals(0, client(take(unanswered)));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void anAttemptOnAClientThatWasReplacedKeepsNoOtherFromTheNewOne(int way) {
        Connections.Seat unanswered = lose();
        Connections.Seat late = ask();
        assertTrue(take(unanswered).failed(REFUSED, true));
        clock.addAndGet(SECOND);
        assertEquals(2, next());
        List.<Consumer<Connections.Seat>>of(seat -> assertTrue(seat.leaveUnopened()),
                seat -> assertTrue(seat.failed(UNREACHED, false))).get(way).accept(late);
        assertEquals(2, next());
    }

    @Test
    void anAttemptWithoutAnAnswerOnAClientThatWasReplacedKeepsNoOtherFromTheNewOne() {
        lose();
        Connections.Seat late = sendOn(1);
        clock.addAndGet(Connections.HANGING_WAIT_NANOS);
        assertEquals(2, next());
        late.end();
        assertEquals(2, next());
    }

    @Test
    void anAttemptThatGetsNoAnswerWhileOthersDoSaysNothingAboutTheOtherClient() {
        Connections.Seat unanswered = lose();
        Connections.Seat hangs = sendOn(1);
        Connections.Seat answered = open(take(unanswered));
        clock.addAndGet(100 * MILLI);
        // An answer that no one has judged yet.
        answered.answered(HTTP_2);
        hangs.end();
        assertEquals(1, next());
    }

    @Test
    void aCallThatGotNoAnswerOnTheOtherClientGoesBack() {
        lose();
        Connections.Seat unanswered = sendOn(1);
        unanswered.end();
        clock.addAndGet(SECOND);
        sendOn(0).end();
        assertEquals(1, next());
        assertEquals(0, client(take(unanswered)));
    }

    @Test
    void theCallsMoveOnceLexqHasReturnedADecisionOnTheOtherClient() {
        decide(send());
        Connections.Seat late = send();
        clock.set(SECOND);
        send().end();
        Connections.Seat trial = sendOn(1);
        trial.answered(HTTP_2);
        // Anything can have answered, so one at a time still tries it.
        assertEquals(1, client(take()));
        assertEquals(0, next());
        trial.judged(true, false);
        for (int attempt = 0; attempt < 150; attempt++) {
            assertEquals(1, client(take()));
        }
        // A late decision does not bring them back, but it makes the first client good for the next loss.
        decide(late);
        Connections.Seat unanswered = sendOn(1);
        clock.addAndGet(SECOND);
        unanswered.end();
        assertEquals(0, next());
        assertEquals(2, made.size());
    }

    @ParameterizedTest
    @ValueSource(longs = {-1, 0})
    void anErrorMovesTheCallsOnlyOnceTheFirstClientHasBeenSilentForNineSeconds(long offset) {
        decide(send());
        Connections.Seat unanswered = send();
        clock.set(9 * SECOND + offset);
        unanswered.end();
        fail(sendOn(1));
        // Something other than LexQ may have sent the error, so one attempt at a time goes on trying the first client.
        Connections.Seat onFirst = take();
        assertEquals(0, client(onFirst));
        int client = offset < 0 ? 0 : 1;
        assertEquals(List.of(client, client), List.of(client(take()), client(take())));
        if (offset == 0) {
            // When the second client shuts down, the next call tries the first one at once.
            Connections.Seat refused = take();
            onFirst.end();
            assertTrue(refused.failed(REFUSED, true));
            assertEquals(0, next());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anyAnswerBringsTheCallsBackFromAClientThatHasOnlySentErrors(boolean decision) {
        loseForErrors();
        Connections.Seat onFirst = sendOn(0);
        fail(sendOn(1));
        onFirst.answered(HTTP_2);
        onFirst.judged(decision, !decision);
        assertEquals(List.of(0, 0), List.of(client(take()), client(take())));
        assertEquals(2, made.size());
    }

    @Test
    void aDecisionOnTheSecondClientEndsTheTriesOfTheFirstOne() {
        loseForErrors();
        Connections.Seat onFirst = sendOn(0);
        decide(sendOn(1));
        onFirst.end();
        clock.addAndGet(Connections.PAUSE_NANOS);
        decide(sendOn(1));
        assertEquals(1, next());
    }

    @Test
    void aDecisionOnAClientThatWasReplacedDoesNotEndTheTriesOfTheFirstOne() {
        decide(send());
        Connections.Seat unanswered = send();
        clock.set(Connections.LONG_SILENCE_NANOS);
        Connections.Seat late = sendOn(1);
        unanswered.end();
        clock.addAndGet(Connections.HANGING_WAIT_NANOS);
        fail(sendOn(2));
        decide(late);
        assertEquals(0, next());
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0})
    void noAttemptTriesAFirstClientAgainWhoseLastAnswersWereErrorsToo(int offset) {
        for (int error = 1; error < Connections.MANY_ERRORS; error++) {
            deny(send());
        }
        decide(send());
        for (int error = 0; error < Connections.MANY_ERRORS + offset; error++) {
            deny(send());
        }
        loseTo(1);
        assertEquals(offset < 0 ? 0 : 1, next());
    }

    @Test
    void anAttemptTriesAFirstClientAgainThatLastSaidThatLexqWasDown() {
        for (int error = 1; error < Connections.MANY_ERRORS; error++) {
            deny(send());
        }
        for (int error = 0; error < Connections.MANY_ERRORS; error++) {
            fail(send());
        }
        deny(send());
        // It may be up again, and the other client may lead to something else.
        loseTo(1);
        assertEquals(0, next());
    }

    @Test
    void theFirstClientStaysWhileTheSecondOneOnlySendsErrors() {
        loseForErrors();
        sendOn(0).end();
        clock.addAndGet(Connections.FRESH_NANOS);
        fail(sendOn(1));
        assertEquals(0, next());
        assertEquals(2, made.size());
    }

    @Test
    void aFullConnectionDoesNotReplaceTheFirstClientWhileTheSecondOneOnlySendsErrors() {
        decide(send());
        Connections.Seat unanswered = send();
        clock.set(Connections.FRESH_NANOS);
        unanswered.end();
        fail(sendOn(1));
        sendOn(0);
        sendOn(1);
        refuse(take());
        queue(take());
        look();
        assertEquals(2, made.size());
    }

    /** Lets an error move the calls to the second client, because no answer has come on the first one for 9 seconds. */
    private void loseForErrors() {
        decide(send());
        loseTo(1);
    }

    /** The same, to this client, whatever the answers on the first one were. */
    private void loseTo(int client) {
        Connections.Seat unanswered = send();
        clock.addAndGet(Connections.LONG_SILENCE_NANOS);
        unanswered.end();
        fail(sendOn(client));
    }

    @Test
    void theCallsStayOnTheFirstClientWhenItAnswers() {
        Connections.Seat first = send();
        first.answered(HTTP_1_1);
        first.judged(true, false);
        clock.set(2 * SECOND);
        Connections.Seat unanswered = send();
        unanswered.end();
        Connections.Seat second = open(take(unanswered));
        second.answered(HTTP_1_1);
        second.judged(true, false);
        assertEquals(2, made.size());
        assertEquals(0, next());
    }

    @Test
    void anAttemptThatLeavesAFullConnectionGivesItsPlaceToTheOneThatHasWaitedLongest() {
        List<Connections.Seat> onIt = fill(4);
        // The client is not asked for the ones after the first, because it would refuse them too.
        List<Connections.Seat> waiting = List.of(refuse(take()), queue(take()), queue(take()), queue(take()));
        List<Consumer<Connections.Seat>> leave =
                List.of(seat -> seat.answered(HTTP_2), seat -> seat.failed(RESET, false), Connections.Seat::end);
        for (int place = 0; place < leave.size(); place++) {
            leave.get(place).accept(onIt.get(place));
            onIt.get(place).passOn();
            assertEquals(List.of(waiting.get(place)), gone());
            assertEquals(0, client(waiting.get(place)));
            open(waiting.get(place));
        }
        assertTrue(waiting.get(3).waits());
        assertEquals(1, made.size());
    }

    @Test
    void anEndedAttemptGivesItsPlaceAwayOnlyOnceItsRequestIsCanceled() {
        List<Connections.Seat> onIt = fill(3);
        List<Connections.Seat> waiting = List.of(refuse(take()), queue(take()), queue(take()));
        onIt.get(0).end();
        onIt.get(1).end();
        assertEquals(List.of(), gone());
        onIt.get(1).passOn();
        assertEquals(waiting.subList(0, 2), gone());
        // An answer that comes all the same frees no other place.
        onIt.get(1).answered(HTTP_2);
        assertEquals(List.of(), gone());
    }

    @Test
    void aServerThatNowSpeaksHttp11TakesAllTheAttemptsThatWait() {
        List<Connections.Seat> onIt = fill(3);
        List<Connections.Seat> waiting = List.of(refuse(take()), queue(take()), queue(take()));
        onIt.get(0).answered(HTTP_1_1);
        assertEquals(waiting, gone());
    }

    @Test
    void anAttemptThatEndsWhileItWaitsIsPassedOver() {
        List<Connections.Seat> onIt = fill(3);
        List<Connections.Seat> waiting = List.of(refuse(take()), queue(take()), queue(take()));
        waiting.get(1).end();
        waiting.get(1).end();
        for (Connections.Seat seat : onIt) {
            seat.answered(HTTP_2);
        }
        assertEquals(List.of(waiting.get(0), waiting.get(2)), gone());
        assertFalse(waiting.get(1).waits() || waiting.get(1).hasPlace());
        // This one ends before it can wait.
        Connections.Seat last = send();
        Connections.Seat ended = take();
        assertTrue(ended.waits());
        ended.end();
        ended.await(() -> gone.add(ended));
        Connections.Seat next = queue(take());
        last.answered(HTTP_2);
        assertEquals(List.of(next), gone());
    }

    @Test
    void aPlaceThatCameFreeWhileAnAttemptAskedIsNotForgotten() {
        List<Connections.Seat> onIt = fill(3);
        Connections.Seat asks = take();
        onIt.get(0).answered(HTTP_2);
        // The client refuses it all the same, because it asked just before that.
        Connections.Seat again = refuse(asks);
        assertEquals(List.of(again), gone());
        queue(take());
        assertEquals(List.of(), gone());
    }

    @Test
    void oneAttemptAtATimeAsksWhetherAPlaceIsFree() {
        fill(3);
        // LexQ is late, so no other client is used.
        clock.set(Connections.ANSWERING_NANOS);
        Connections.Seat first = refuse(take());
        List<Connections.Seat> others = List.of(queue(take()), queue(take()), queue(take()), queue(take()));
        for (int look = 0; look < 3; look++) {
            look();
            assertEquals(List.of(first), gone());
            // A new attempt does not ask either.
            assertTrue(take().waits());
            // The first one keeps its turn.
            first = refuse(first);
        }
        look();
        assertEquals(List.of(first), gone());
        // Its connection takes long to open, so the next one asks too.
        look();
        assertEquals(others.subList(0, 1), gone());
        // That one ends, so the next one asks at once.
        others.get(0).end();
        others.get(0).passOn();
        assertEquals(others.subList(1, 2), gone());
        // There is room now, for example because the JDK's client has opened another connection.
        open(others.get(1));
        assertEquals(others.subList(2, 3), gone());
        open(others.get(2));
        assertEquals(others.subList(3, 4), gone());
        // No attempt waits any more, so a new one asks at the same time.
        assertEquals(List.of(0, 0), List.of(client(others.get(3)), client(take())));
        assertEquals(1, made.size());
    }

    @Test
    void theOnlyAttemptThatWaitsOpensNoOtherConnection() {
        fill(3);
        Connections.Seat only = refuse(take());
        look();
        assertEquals(List.of(only), gone());
        assertEquals(1, made.size());
    }

    @Test
    void attemptsDoNotWaitForEachOtherWhileNoConnectionIsOpen() {
        List<Connections.Seat> onIt = fill(3);
        clock.set(Connections.ANSWERING_NANOS);
        List<Connections.Seat> waiting = new ArrayList<>(List.of(refuse(take())));
        for (int attempt = 0; attempt < 150; attempt++) {
            waiting.add(queue(take()));
        }
        look();
        assertEquals(waiting.subList(0, 1), gone());
        for (Connections.Seat seat : onIt) {
            assertEquals(List.of(), gone());
            assertFalse(seat.failed(RESET, false));
        }
        // Each opens a connection of its own, as it does when none is open at the start, but not all at once.
        assertEquals(waiting.subList(1, 100), gone());
    }

    @Test
    void attemptsThatFindNoPlaceFor100MsUseAnotherClientToo() {
        decide(send());
        // LexQ has not answered for an hour, because nothing was sent.
        clock.set(3600 * SECOND);
        List<Connections.Seat> onIt = fill(3);
        Connections.Seat first = refuse(take());
        Connections.Seat second = queue(take());
        Connections.Seat opener = queue(take());
        queue(take()).end();
        assertEquals(1, made.size());
        look();
        // The last one that still waits opens the other connection, because the first ones get a place sooner.
        assertEquals(List.of(first, opener), gone());
        assertEquals(List.of(0, 1), List.of(client(first), client(opener)));
        first = refuse(first);
        open(opener).answered(HTTP_2);
        // It can lead to something that only sends errors, so the others wait for a decision there.
        assertEquals(List.of(), gone());
        opener.judged(true, false);
        assertEquals(List.of(first, second), gone());
        assertEquals(List.of(1, 1), List.of(client(first), client(second)));
        // A place that comes free on the first client is used first. An error there says nothing about the other one.
        fail(onIt.get(0));
        assertEquals(List.of(0, 1), List.of(client(take()), client(take())));
        assertEquals(2, made.size());
    }

    @Test
    void noOtherClientIsUsedForAFullConnectionWhileLexqIsLate() {
        decide(send());
        List<Connections.Seat> onIt = fill(5);
        decide(open(openOther()));
        assertEquals(1, client(gone.element()));
        open(gone.remove());
        clock.addAndGet(Connections.ANSWERING_NANOS - 1);
        assertEquals(1, next());
        clock.incrementAndGet();
        // LexQ may hang by now, so the other connection gets no more.
        List<Connections.Seat> waiting = List.of(queue(take()), queue(take()));
        assertEquals(List.of(), gone());
        onIt.get(0).answered(HTTP_2);
        assertEquals(waiting, gone());
        assertEquals(List.of(0, 1), waiting.stream().map(this::client).toList());
    }

    @Test
    void attemptsLeaveAFullConnectionOnlyForOneThatReturnsDecisions() {
        decide(send());
        Deque<Connections.Seat> onIt = new ArrayDeque<>(fill(30));
        fail(open(openOther()));
        assertEquals(List.of(), gone());
        for (int look = 0; look < 9; look++) {
            assertEquals(List.of(), passTime(onIt));
        }
        Connections.Seat opener = nextToOpen(onIt);
        assertEquals(1, client(opener));
        decide(open(opener));
        List<Connections.Seat> others = gone();
        assertFalse(others.isEmpty());
        others.forEach(seat -> assertEquals(1, client(seat)));
        assertEquals(1, next());
    }

    @Test
    void attemptsDoNotLeaveAFullConnectionForASecondAfterOneGotNothingOnTheOther() {
        decide(send());
        List<Connections.Seat> onIt = fill(5);
        decide(open(openOther()));
        Connections.Seat unanswered = open(gone.remove());
        Connections.Seat late = sendOn(1);
        unanswered.end();
        List<Connections.Seat> waiting = List.of(queue(take()), queue(take()));
        // A decision on the first client frees a place there, and says nothing about the other one.
        decide(onIt.get(0));
        assertEquals(waiting.subList(0, 1), gone());
        assertEquals(0, client(waiting.get(0)));
        decide(late);
        assertEquals(waiting.subList(1, 2), gone());
        assertEquals(1, client(waiting.get(1)));
        open(waiting.get(1)).end();
        assertTrue(take().waits());
        clock.addAndGet(SECOND);
        onIt.get(1).answered(HTTP_2);
        assertEquals(List.of(0, 1), List.of(client(take()), client(take())));
    }

    @Test
    void attemptsWaitForEitherConnectionWhenBothAreFull() {
        decide(send());
        List<Connections.Seat> onFirst = fill(3);
        decide(open(openOther()));
        List<Connections.Seat> onSecond = List.of(open(gone.remove()), sendOn(1), sendOn(1));
        Connections.Seat refused = take();
        assertEquals(1, client(refused));
        List<Connections.Seat> waiting = new ArrayList<>(List.of(refuse(refused)));
        for (int attempt = 0; attempt < 5; attempt++) {
            waiting.add(queue(take()));
        }
        onSecond.get(0).answered(HTTP_2);
        assertEquals(waiting.subList(0, 1), gone());
        clock.addAndGet(20 * SECOND);
        onSecond.get(1).answered(HTTP_2);
        onFirst.get(0).answered(HTTP_2);
        assertEquals(waiting.subList(1, 3), gone());
        assertEquals(List.of(1, 1, 0), waiting.subList(0, 3).stream().map(this::client).toList());
        waiting.subList(0, 3).forEach(ConnectionsTest::open);
        // One attempt asks on each, and no third connection is opened for the last one.
        look();
        assertEquals(waiting.subList(3, 5), gone());
        assertEquals(List.of(0, 1), waiting.subList(3, 5).stream().map(this::client).toList());
        assertEquals(2, made.size());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void theLastAttemptsOnTheOldClientDoNotKeepAFullConnectionFromGettingAnother(boolean connected) {
        decide(send());
        clock.set(20 * SECOND);
        Connections.Seat late = connected ? send() : take();
        lose();
        decide(sendOn(1));
        fill(3);
        refuse(take());
        Connections.Seat opener = queue(take());
        if (connected) {
            late.end();
        } else {
            assertFalse(late.failed(UNREACHED, false));
        }
        look();
        assertSame(opener, gone().get(1));
        assertEquals(2, client(opener));
    }

    @Test
    void attemptsDoNotLeaveAFullConnectionForOneThatHasBeenIdleFor20Seconds() {
        decide(send());
        List<Connections.Seat> onIt = fill(3);
        decide(open(openOther()));
        gone().forEach(seat -> decide(open(seat)));
        clock.addAndGet(20 * SECOND - 1);
        onIt.get(1).answered(HTTP_2);
        send();
        assertEquals(1, next());
        clock.incrementAndGet();
        assertTrue(take().waits());
    }

    @Test
    void noOtherAttemptIsSentToAConnectionThatIsOpening() {
        Deque<Connections.Seat> onIt = new ArrayDeque<>(fill(30));
        Connections.Seat opener = openOther();
        assertOnlyTheFirstClientIsUsed(onIt);
        // It goes on opening without the attempt.
        assertTrue(opener.leaveUnopened());
        assertOnlyTheFirstClientIsUsed(onIt);
        assertFalse(opener.failed(UNREACHED, false));
        assertEquals(1, client(nextToOpen(onIt)));
    }

    @Test
    void aFullConnectionSendsNoAttemptToAClientThatDoesNotAnswer() {
        decide(send());
        Deque<Connections.Seat> onIt = new ArrayDeque<>(fill(30));
        decide(open(openOther()));
        List<Connections.Seat> unanswered = new ArrayList<>(gone());
        unanswered.forEach(ConnectionsTest::open);
        for (int half = 0; half < 2; half++) {
            unanswered.add(sendOn(1));
            clock.addAndGet(SECOND / 2);
            onIt.remove().answered(HTTP_2);
            onIt.add(send());
        }
        assertOnlyTheFirstClientIsUsed(onIt);
        unanswered.forEach(Connections.Seat::end);
        while (clock.get() < 20 * SECOND) {
            assertEquals(List.of(), passTime(onIt));
        }
        // Another client takes its place 20 seconds after it was made.
        assertEquals(2, client(nextToOpen(onIt)));
    }

    @Test
    void aFullConnectionSendsNoAttemptToAClientOverHttp11() {
        decide(send());
        Deque<Connections.Seat> onIt = new ArrayDeque<>(fill(30));
        Connections.Seat opener = open(openOther());
        // Each attempt there would open a connection of its own.
        opener.answered(HTTP_1_1);
        opener.judged(true, false);
        assertOnlyTheFirstClientIsUsed(onIt);
    }

    @Test
    void attemptsGoOnWaitingWhenNoOtherClientCanBeMade() {
        noThread = true;
        Deque<Connections.Seat> onIt = new ArrayDeque<>(fill(30));
        refuse(take());
        queue(take());
        List<Integer> looksThatTried = new ArrayList<>();
        for (int look = 1; look <= 50; look++) {
            int before = tries;
            assertEquals(List.of(), passTime(onIt));
            if (tries > before) {
                looksThatTried.add(look);
            }
        }
        // Each try leaves files open, so they come less and less often.
        assertEquals(List.of(1, 11, 21, 41), looksThatTried);
    }

    @Test
    void aFullConnectionReplacesALostClientAtOnceAlthoughOneCouldNotBeMadeBefore() {
        lose();
        noThread = true;
        for (int second = 0; second < 31; second++) {
            assertEquals(0, next());
            clock.addAndGet(SECOND);
        }
        noThread = false;
        sendOn(1);
        decide(sendOn(0));
        // The next loss would have to wait for 32 seconds.
        clock.addAndGet(Connections.FRESH_NANOS);
        fill(2);
        refuse(take());
        queue(take());
        look();
        assertEquals(3, made.size());
    }

    @Test
    void oneAttemptASecondOpensTheOtherConnection() {
        List<Connections.Seat> onIt = new ArrayList<>(fill(40));
        refuse(take());
        for (int attempt = 0; attempt < 60; attempt++) {
            queue(take());
        }
        List<Integer> openedAtLook = new ArrayList<>();
        for (int look = 1; look <= 25; look++) {
            // LexQ answers all the time.
            onIt.remove(0).answered(HTTP_2);
            gone().forEach(ConnectionsTest::open);
            look();
            for (Connections.Seat seat : gone()) {
                if (client(seat) == 0) {
                    refuse(seat);
                } else {
                    openedAtLook.add(look);
                    assertTrue(seat.goesBack());
                    assertTrue(seat.failed(UNREACHED, false));
                    // LexQ answers on the first client, so it waits for a place there, before the others.
                    queue(seat.next());
                }
            }
        }
        assertEquals(List.of(1, 11, 21), openedAtLook);
        assertEquals(2, made.size());
    }

    @Test
    void theAttemptsThatWaitGoOnOrFailOnceLexqHasBeenSilentForASecond() {
        fill(3);
        List<Connections.Seat> waiting = new ArrayList<>(List.of(refuse(take())));
        for (int attempt = 0; attempt < 29; attempt++) {
            waiting.add(queue(take()));
        }
        clock.set(SECOND - Connections.LOOK_NANOS);
        look();
        assertEquals(waiting, gone());
        // The connection may be lost, so a few try another client. LexQ may hang, so the others fail.
        for (int attempt = 0; attempt < 30; attempt++) {
            assertFalse(waiting.get(attempt).waits());
            assertEquals(attempt < Connections.MAX_TRIALS, waiting.get(attempt).hasPlace());
        }
        assertEquals(1, client(waiting.get(9)));
        // The next one does not wait long either.
        Connections.Seat last = queue(take());
        look();
        assertEquals(List.of(last), gone());
        assertFalse(last.waits() || last.hasPlace());
        assertTrue(looks.isEmpty());
    }

    @Test
    void anAttemptThatALostConnectionRefusesTriesTheOtherClientToo() {
        List<Connections.Seat> onIt = fill(3);
        clock.set(SECOND);
        onIt.get(0).end();
        assertEquals(1, client(take()));
        // The next calls stay, and the first client refuses them, because the two that still wait fill its connection.
        for (int attempt = 1; attempt < Connections.MAX_TRIALS; attempt++) {
            Connections.Seat refused = take();
            assertEquals(0, client(refused));
            assertTrue(refused.failed(REFUSED, false));
            assertEquals(1, client(refused.next()));
        }
        Connections.Seat last = take();
        assertTrue(last.failed(REFUSED, false));
        assertNull(last.next());
    }

    @Test
    void attemptsThatALostConnectionRefusesTakeNoPlaceFromTheNextOnes() {
        List<Connections.Seat> onIt = fill(3);
        clock.set(SECOND);
        onIt.get(0).end();
        assertEquals(1, client(take()));
        // While the first client seems lost, the next attempts ask it although its connection has no free place.
        for (int attempt = 0; attempt < 3; attempt++) {
            Connections.Seat refused = take();
            assertEquals(0, client(refused));
            assertTrue(refused.failed(REFUSED, false));
        }
        onIt.get(1).answered(HTTP_2);
        // That answer has freed one place.
        assertEquals(0, client(take()));
        assertTrue(take().waits());
    }

    @Test
    void anAttemptThatGetsNoAnswerForASecondGivesItsPlaceToNoOne() {
        Connections.Seat late = fill(3).get(0);
        refuse(take());
        clock.set(SECOND);
        late.end();
        late.passOn();
        assertEquals(List.of(), gone());
    }

    @Test
    void anAttemptDoesNotJoinAQueueThatMovesTooSlowly() {
        List<Connections.Seat> onIt = fill(3);
        Connections.Seat asks = take();
        refuse(take());
        for (int attempt = 0; attempt < 5; attempt++) {
            queue(take());
        }
        for (int answer = 0; answer < 2; answer++) {
            clock.addAndGet(700 * MILLI);
            onIt.get(answer).answered(HTTP_2);
            open(gone.remove());
        }
        clock.addAndGet(100 * MILLI);
        look();
        // The next one has waited for 1.6 s, also when it asks and is refused.
        refuse(gone.remove());
        assertTrue(connections.take(null, 4 * 1600 * MILLI + 4).waits());
        Connections.Seat none = connections.take(null, 4 * 1600 * MILLI);
        assertFalse(none.waits() || none.hasPlace());
        clock.set(Connections.OPENING_NANOS - 1);
        assertTrue(connections.take(null, 3600 * SECOND).waits());
        clock.incrementAndGet();
        none = connections.take(null, 3600 * SECOND);
        assertFalse(none.waits() || none.hasPlace());
        // Nor does one that asked before the others had to wait, but those keep their turns.
        assertTrue(asks.failed(REFUSED, false));
        assertNull(asks.next());
        look();
        assertEquals(1, gone.size());
        refuse(gone.remove());
    }

    /** Lets LexQ take this long for each answer, until that is the time that counts. */
    private void answerIn(long nanos) {
        for (int answer = 0; answer < 50; answer++) {
            Connections.Seat seat = send();
            clock.addAndGet(nanos);
            seat.answered(HTTP_2);
        }
    }

    /** An attempt that gets no place and that does not wait for one either. */
    private void assertHasNone(Connections.Seat seat) {
        assertFalse(seat.waits() || seat.hasPlace());
    }

    @Test
    void anAttemptDoesNotWaitWhileLexqTakesMoreThanHalfOfItsTimeForAnAnswer() {
        answerIn(100 * MILLI);
        List<Connections.Seat> onIt = fill(3);
        Connections.Seat asks = connections.take(null, 200 * MILLI - 1);
        Connections.Seat waits = refuse(take());
        assertTrue(connections.take(null, 200 * MILLI).waits());
        assertHasNone(connections.take(null, 200 * MILLI - 1));
        // Nor does one that asked before the connection was known to be full.
        assertTrue(asks.failed(REFUSED, false));
        assertNull(asks.next());
        // One request may take longer than the others, so one slow answer raises the time by a quarter and 1 ms.
        clock.addAndGet(900 * MILLI);
        onIt.get(0).answered(HTTP_2);
        assertEquals(List.of(waits), gone());
        assertTrue(connections.take(null, 252 * MILLI).waits());
        assertHasNone(connections.take(null, 252 * MILLI - 1));
        // A quick one lowers it at once.
        clock.addAndGet(10 * MILLI);
        open(waits).answered(HTTP_2);
        open(take());
        assertTrue(connections.take(null, 20 * MILLI).waits());
        assertHasNone(connections.take(null, 20 * MILLI - 1));
    }

    @Test
    void anAttemptUsesTheOtherClientForAFullConnectionOnlyWhileLexqTakesAtMostHalfOfItsTime() {
        decide(send());
        fill(3);
        decide(open(openOther()));
        List<Connections.Seat> onSecond = List.of(open(gone.remove()), sendOn(1));
        answerIn(20 * MILLI);
        assertHasNone(connections.take(null, 40 * MILLI - 1));
        Connections.Seat last = connections.take(null, 40 * MILLI);
        assertEquals(1, client(last));
        refuse(last).end();
        List<Connections.Seat> waiting = List.of(queue(connections.take(null, 40 * MILLI)), queue(take()));
        clock.addAndGet(20 * MILLI);
        // This answer took a second, so the time that counts is 26 ms now.
        onSecond.get(0).answered(HTTP_2);
        assertEquals(List.of(), gone());
        // The first one that waits decides for all, until it has a place on the first client or its time runs out.
        waiting.get(0).end();
        onSecond.get(1).end();
        onSecond.get(1).passOn();
        assertEquals(waiting.subList(1, 2), gone());
        assertEquals(1, client(waiting.get(1)));
    }

    @Test
    void aFullConnectionOpensNoOtherOneForAttemptsThatLexqHardlyAnswersInTime() {
        answerIn(20 * MILLI);
        List<Connections.Seat> onIt = fill(3);
        List<Connections.Seat> waiting = new ArrayList<>(List.of(refuse(connections.take(null, 40 * MILLI))));
        for (int attempt = 0; attempt < 4; attempt++) {
            waiting.add(queue(connections.take(null, 40 * MILLI)));
        }
        clock.addAndGet(50 * MILLI);
        onIt.get(0).answered(HTTP_2);
        look();
        assertEquals(waiting.subList(0, 2), gone());
        assertEquals(1, made.size());
        // LexQ is quick again.
        open(waiting.get(1)).answered(HTTP_2);
        look();
        assertEquals(waiting.subList(2, 5), gone());
        assertEquals(List.of(0, 0, 1), waiting.subList(2, 5).stream().map(this::client).toList());
    }

    @Test
    void anAttemptThatHasEndedDoesNotMakeTheQueueSlow() {
        fill(3);
        Connections.Seat ended = refuse(take());
        clock.set(100 * MILLI);
        queue(take());
        assertFalse(connections.take(null, 400 * MILLI).waits());
        ended.end();
        assertTrue(connections.take(null, 400 * MILLI).waits());
    }

    @Test
    void aLookThatCannotBeScheduledIsScheduledAgain() {
        AtomicInteger tries = new AtomicInteger();
        Connections busy = new Connections(HttpClient::newHttpClient, clock::get, Runnable::run, look -> {
            if (tries.incrementAndGet() == 1) {
                throw new OutOfMemoryError("unable to create native thread");
            }
        });
        open(busy.take(null, LIMIT));
        Connections.Seat refused = busy.take(null, LIMIT);
        assertTrue(refused.failed(REFUSED, false));
        refused.next().await(() -> { });
        assertEquals(1, tries.get());
        for (int attempt = 0; attempt < 3; attempt++) {
            busy.take(null, LIMIT).await(() -> { });
            assertEquals(2, tries.get());
        }
    }

    @Test
    void anAttemptThatGetsNoOtherConnectionGoesBackAndStays() {
        lose();
        // LexQ may have run one whose connection opened and broke.
        assertFalse(sendOn(1).failed(RESET, false));
        clock.addAndGet(SECOND);
        sendOn(0).end();
        Connections.Seat trial = take();
        assertEquals(1, client(trial));
        assertTrue(trial.goesBack());
        assertTrue(trial.failed(UNREACHED, false));
        Connections.Seat back = trial.next();
        assertEquals(0, client(back));
        assertFalse(back.goesBack());
        // It has tried the other client already.
        assertTrue(back.failed(REFUSED, true));
        assertNull(back.next());
    }

    @Test
    void anAttemptThatComesBackAsksAtOnceAndIsTheNextToGetAPlace() {
        List<Connections.Seat> onIt = fill(3);
        clock.set(SECOND);
        onIt.get(2).end();
        List<Connections.Seat> trials = List.of(take(), take(onIt.get(2)));
        assertEquals(List.of(1, 1), trials.stream().map(this::client).toList());
        onIt.get(0).answered(HTTP_2);
        // A new attempt asks the first client at the same time.
        Connections.Seat asks = take();
        assertTrue(trials.get(0).failed(UNREACHED, false));
        Connections.Seat back = queue(trials.get(0).next());
        assertEquals(List.of(back), gone());
        // The connection is full, and that new attempt has to wait.
        refuse(asks);
        assertTrue(trials.get(1).failed(UNREACHED, false));
        back = queue(trials.get(1).next());
        onIt.get(1).answered(HTTP_2);
        assertEquals(List.of(back), gone());
    }

    @Test
    void anAttemptLeavesOnlyWhileItHasNoConnection() {
        lose();
        Connections.Seat trial = take();
        assertTrue(trial.leaveUnopened());
        assertTrue(trial.hasLeft());
        assertEquals(0, client(trial.next()));
        // The connection may still open. Nothing is sent on it, and what happens to it does not concern the attempt.
        assertFalse(trial.connected());
        assertFalse(trial.failed(new IOException("The attempt has ended"), false));
        assertFalse(trial.leaveUnopened());
        Connections.Seat connected = open(take());
        assertFalse(connected.leaveUnopened());
        assertFalse(connected.hasLeft());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 5})
    void afterAConnectionThatDoesNotOpenInTimeTheFirstClientHasItsTurnUntilItOpens(int seconds) {
        lose();
        Connections.Seat trial = ask();
        assertEquals(1, client(trial));
        assertTrue(trial.leaveUnopened());
        clock.addAndGet(seconds * SECOND);
        assertEquals(0, next());
        assertFalse(trial.connected());
        assertEquals(1, next());
    }

    @Test
    void theOtherClientIsTriedAgainASecondAfterItGotNoConnection() {
        lose();
        assertTrue(take().failed(UNREACHED, false));
        clock.addAndGet(SECOND - 1);
        assertEquals(0, next());
        clock.incrementAndGet();
        assertEquals(1, next());
        // What happens to an attempt on the first client changes nothing there.
        Connections.Seat trial = take();
        assertFalse(connections.take(null, LIMIT).failed(UNREACHED, false));
        trial.end();
        assertEquals(1, next());
        assertEquals(2, made.size());
    }

    @Test
    void aRefusedAttemptGoesToTheClientThatIsNowInUse() {
        Connections.Seat late = send();
        Connections.Seat refused = take();
        clock.set(SECOND);
        late.end();
        decide(sendOn(1));
        Connections.Seat again = refuse(refused);
        assertEquals(List.of(again), gone());
        assertEquals(1, client(again));
    }

    @ParameterizedTest
    @EnumSource(names = {"HTTP_1_1", "HTTP_2"})
    void aCallWithoutAnAnswerOverHttp11LeavesTheOtherOpenConnectionsToo(HttpClient.Version version) {
        send().answered(version);
        for (Consumer<Connections.Seat> ends : List.<Consumer<Connections.Seat>>of(
                Connections.Seat::end, seat -> assertFalse(seat.failed(RESET, false)))) {
            Connections.Seat unanswered = send();
            ends.accept(unanswered);
            assertEquals(version == HTTP_1_1 ? 1 : 0, client(take(unanswered)));
        }
        // The next call stays, and so does one whose attempt had no connection or got an answer.
        assertEquals(0, next());
        Connections.Seat unopened = take();
        unopened.end();
        assertEquals(0, client(take(unopened)));
        Connections.Seat answered = send();
        answered.answered(version);
        assertEquals(0, client(take(answered)));
    }

    @Test
    void aClientMadeASecondBeforeAConnectionBrokeOverHttp11IsNewEnough() {
        send().answered(HTTP_1_1);
        // They may all have broken at the same time, but one shows it only when an attempt uses it.
        List<Connections.Seat> onIt = fill(3);
        List<Integer> clients = new ArrayList<>();
        for (long now : new long[] {0, SECOND, SECOND + 1}) {
            clock.set(now);
            Connections.Seat broken = onIt.remove(0);
            assertFalse(broken.failed(RESET, false));
            clients.add(client(take(broken)));
        }
        assertEquals(List.of(1, 1, 2), clients);
    }

    @Test
    void eachBreakOfTheConnectionsOverHttp11NeedsNewOnes() {
        send().answered(HTTP_1_1);
        for (int client = 1; client <= 3; client++) {
            clock.addAndGet(10 * SECOND);
            List<Connections.Seat> broken = fill(5);
            broken.forEach(seat -> assertFalse(seat.failed(RESET, false)));
            for (Connections.Seat seat : broken) {
                assertEquals(client, client(take(seat)));
            }
        }
        // The next one may be made only after 4 seconds, and the last one may have broken with the others.
        clock.addAndGet(4 * SECOND - 1);
        Connections.Seat broken = send();
        assertFalse(broken.failed(RESET, false));
        assertEquals(0, client(take(broken)));
        assertEquals(4, made.size());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aCallWithoutAnAnswerOverHttp11StaysOnAClientThatItHasNotTried(boolean replaced) {
        Connections.Seat late = send();
        send().answered(HTTP_1_1);
        send();
        clock.set(SECOND);
        send().end();
        Connections.Seat unanswered = sendOn(1);
        if (replaced) {
            clock.addAndGet(30 * SECOND);
            assertEquals(2, next());
        }
        unanswered.end();
        late.answered(HTTP_1_1);
        assertEquals(0, client(take(unanswered)));
        assertEquals(replaced ? 3 : 2, made.size());
    }

    @Test
    void aClientThatRefusesItsOnlyAttemptSeemsLostAtOnce() {
        Connections.Seat sentAgain = send();
        // The JDK's client may take another connection for a request that it sends again itself.
        sentAgain.connected();
        decide(sentAgain);
        // These mean that LexQ cannot be reached, and another client could not reach it either.
        assertFalse(take().failed(UNREACHED, false));
        assertFalse(take().failed(new SSLHandshakeException("Remote host terminated the handshake"), false));
        // A proxy can refuse too, but only a new connection, so it takes longer.
        Connections.Seat late = take();
        clock.addAndGet(LIMIT / Connections.OPENING_PART);
        assertFalse(late.failed(REFUSED, false));
        assertEquals(0, next());
        // The client has shut down.
        Connections.Seat refused = take();
        assertTrue(refused.failed(REFUSED, true));
        Connections.Seat elsewhere = refused.next();
        assertEquals(1, client(elsewhere));
        // Any answer is better than that client.
        fail(open(elsewhere));
        assertEquals(List.of(1, 1), List.of(client(take()), client(take())));
    }

    /** The JDK's client goes on counting a request that was canceled before it went out, so its connection can stay full. */
    @Test
    void aClientThatRefusesItsOnlyAttemptSoonerThanAConnectionOpensSeemsLost() {
        decide(send());
        Connections.Seat refused = take();
        clock.addAndGet(LIMIT / Connections.OPENING_PART - 1);
        assertTrue(refused.failed(REFUSED, false));
        Connections.Seat elsewhere = refused.next();
        assertEquals(1, client(elsewhere));
        // No connection has been open there, so a proxy may refuse both. It would only refuse the attempt again.
        assertFalse(elsewhere.goesBack());
        assertFalse(elsewhere.failed(REFUSED, false));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void oneAttemptLeavesAClientThatRefusesAllAndTheNextOnesWaitForItsAnswer(boolean shutDown) {
        decide(send());
        // The last answer is old, but only because no call has come since.
        clock.addAndGet(10 * SECOND);
        Connections.Seat refused = take();
        Connections.Seat alsoRefused = take();
        assertTrue(refused.failed(REFUSED, shutDown));
        Connections.Seat trial = refused.next();
        assertEquals(1, client(trial));
        assertTrue(alsoRefused.failed(REFUSED, shutDown));
        Connections.Seat first = queue(alsoRefused.next());
        clock.addAndGet(SECOND - 1);
        Connections.Seat late = take();
        assertEquals(0, client(late));
        assertTrue(late.failed(REFUSED, shutDown));
        Connections.Seat second = queue(late.next());
        assertEquals(List.of(), gone());
        decide(open(trial));
        assertEquals(List.of(first, second), gone());
        assertEquals(List.of(1, 1), List.of(client(first), client(second)));
    }

    @Test
    void theAttemptsThatWaitForAnotherClientGoOnASecondAfterTheFirstRefusal() {
        decide(send());
        List<Connections.Seat> refused = List.of(take(), take(), take());
        assertTrue(refused.get(0).failed(REFUSED, true));
        assertEquals(1, client(refused.get(0).next()));
        for (Connections.Seat seat : refused.subList(1, 3)) {
            assertTrue(seat.failed(REFUSED, true));
            queue(seat.next());
        }
        clock.addAndGet(SECOND - Connections.LOOK_NANOS);
        // The first client goes on refusing.
        Connections.Seat late = take();
        assertEquals(0, client(late));
        assertTrue(late.failed(REFUSED, true));
        look();
        assertEquals(2, gone().size());
    }

    @Test
    void anAttemptThatIsRefusedWhileTheAnswerOfAnotherClientIsReadUsesThatClient() {
        decide(send());
        Connections.Seat refused = take();
        Connections.Seat alsoRefused = take();
        assertTrue(refused.failed(REFUSED, false));
        open(refused.next()).answered(HTTP_2);
        assertTrue(alsoRefused.failed(REFUSED, false));
        assertEquals(1, client(alsoRefused.next()));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anAttemptThatIsRefusedAfterTheClientsHaveChangedPlacesUsesTheNewOne(boolean shutDown) {
        decide(send());
        Connections.Seat refused = take();
        Connections.Seat alsoRefused = take();
        assertTrue(refused.failed(REFUSED, shutDown));
        decide(open(refused.next()));
        assertTrue(alsoRefused.failed(REFUSED, shutDown));
        Connections.Seat next = queue(alsoRefused.next());
        assertEquals(List.of(next), gone());
        assertEquals(1, client(next));
    }

    @Test
    void anAttemptWaitsForTheConnectionThatAnotherOneHasLeftOpening() {
        decide(send());
        Connections.Seat refused = take();
        Connections.Seat alsoRefused = take();
        assertTrue(refused.failed(REFUSED, false));
        Connections.Seat opener = refused.next();
        assertEquals(1, client(opener));
        opener.end();
        assertTrue(alsoRefused.failed(REFUSED, false));
        Connections.Seat waiting = queue(alsoRefused.next());
        assertFalse(opener.connected());
        look();
        assertEquals(List.of(waiting), gone());
        assertEquals(1, client(waiting));
    }

    @ParameterizedTest
    @ValueSource(longs = {-1, 0})
    void anAttemptThatIsRefusedASecondAfterTheFirstOneFails(long offset) {
        decide(send());
        Connections.Seat refused = take();
        assertTrue(refused.failed(REFUSED, false));
        assertEquals(1, client(refused.next()));
        clock.addAndGet(SECOND + offset);
        Connections.Seat late = take();
        assertEquals(0, client(late));
        assertEquals(offset < 0, late.failed(REFUSED, false));
    }

    /** No proxy can be the cause then, and that client never works again. */
    @Test
    void anAttemptThatIsRefusedLongAfterTheClientHasShutDownTriesTheOtherOneToo() {
        decide(send());
        Connections.Seat refused = take();
        assertTrue(refused.failed(REFUSED, true));
        assertEquals(1, client(refused.next()));
        clock.addAndGet(SECOND);
        Connections.Seat late = take();
        assertEquals(0, client(late));
        assertTrue(late.failed(REFUSED, true));
        assertEquals(1, client(late.next()));
    }

    @Test
    void anAttemptThatIsRefusedAfterNoConnectionOpenedForAnotherFails() {
        decide(send());
        Connections.Seat refused = take();
        Connections.Seat alsoRefused = take();
        assertTrue(refused.failed(REFUSED, false));
        assertFalse(refused.next().failed(REFUSED, false));
        assertFalse(alsoRefused.failed(REFUSED, false));
    }

    @Test
    void theQueueDoesNotWaitLongerBecauseTheOtherClientRefusesAll() {
        decide(send());
        fill(2);
        Connections.Seat opener = openOther();
        for (int look = 2; look < 10; look++) {
            look();
            refuse(gone.remove());
        }
        assertTrue(opener.failed(REFUSED, true));
        // LexQ has been silent for a second.
        look();
        assertEquals(2, client(gone.remove()));
    }

    @Test
    void anAttemptThatAnotherClientRefusesGoesBackAtOnceAlthoughOthersAreThere() {
        Connections.Seat lost = lose();
        Connections.Seat answered = open(take(lost));
        Connections.Seat refused = take(lost);
        assertEquals(1, client(take(lost)));
        // LexQ has just answered, but with an error, so the first client still seems lost.
        fail(answered);
        assertTrue(refused.failed(REFUSED, true));
        assertEquals(0, client(refused.next()));
    }

    @Test
    void aClientThatOpensAConnectionAgainNoLongerRefusesAll() {
        decide(send());
        Connections.Seat refused = take();
        Connections.Seat opener = take();
        assertTrue(refused.failed(REFUSED, false));
        assertEquals(1, client(refused.next()));
        // The server has closed the full connection. After that, a refusal comes from a proxy.
        open(opener).end();
        Connections.Seat late = take();
        assertEquals(0, client(late));
        clock.addAndGet(LIMIT / Connections.OPENING_PART);
        assertFalse(late.failed(REFUSED, false));
    }

    @Test
    void aClientThatRefusesAnAttemptOverHttp11SeemsLostAlthoughOthersUseIt() {
        send().answered(HTTP_1_1);
        send();
        // Any attempt may need a new connection there, and a proxy may refuse that.
        assertFalse(take().failed(REFUSED, false));
        Connections.Seat refused = take();
        assertTrue(refused.failed(REFUSED, true));
        assertEquals(1, client(refused.next()));
    }

    @Test
    void aClientThatRefusesAnAttemptWhileAnotherLeavesIsOnlyFull() {
        Connections.Seat onIt = send();
        Connections.Seat refused = take();
        onIt.answered(HTTP_2);
        Connections.Seat again = refuse(refused);
        assertEquals(List.of(again), gone());
        assertEquals(0, client(again));
    }

    @ParameterizedTest
    @ValueSource(longs = {-1, 0})
    void afterBothClientsHaveShutDownTheNextAttemptHasANewOneAsSoonAsItMayBeMade(long offset) {
        lose();
        Connections.Seat trial = take();
        clock.addAndGet(SECOND + offset);
        assertTrue(trial.failed(REFUSED, true));
        Connections.Seat back = trial.next();
        assertEquals(0, client(back));
        assertTrue(back.failed(REFUSED, true));
        assertNull(back.next());
        assertEquals(offset < 0 ? 1 : 2, next());
    }

    @Test
    void theOtherClientIsReplacedLessAndLessOftenWhileItOpensNoConnection() {
        lose();
        Connections.Seat trial = take();
        for (int seconds : new int[] {1, 2, 4, 8, 16, 32, 64, 128, 256, 512, 600, 1, 2}) {
            assertTrue(trial.failed(REFUSED, true));
            int count = made.size();
            clock.addAndGet(seconds * SECOND - 1);
            next();
            assertEquals(count, made.size(), seconds + " s");
            clock.incrementAndGet();
            trial = take();
            assertEquals(count, client(trial), seconds + " s");
        }
    }

    @Test
    void afterADecisionTheNextNewClientIsAtMostASecondAway() {
        lose();
        Connections.Seat trial = take();
        for (int seconds : new int[] {1, 2, 4, 8}) {
            assertTrue(trial.failed(REFUSED, true));
            clock.addAndGet(seconds * SECOND);
            trial = take();
        }
        int client = client(trial);
        decide(open(trial));
        clock.addAndGet(SECOND - 1);
        assertTrue(take().failed(REFUSED, true));
        assertEquals(0, next());
        clock.incrementAndGet();
        assertEquals(client + 1, next());
    }

    @Test
    void aClientThatWasLetGoHoldsUpNoNewOne() {
        lose();
        Connections.Seat trial = take();
        for (int seconds : new int[] {1, 2, 4, 8, 16}) {
            assertTrue(trial.failed(REFUSED, true));
            clock.addAndGet(seconds * SECOND);
            trial = take();
        }
        int client = client(trial);
        // If this one stayed, no other would take its place for 32 seconds. But LexQ answers again on the first one, and
        // no attempt uses this one for 20 seconds.
        assertFalse(open(trial).failed(RESET, false));
        sendOn(0).answered(HTTP_2);
        clock.addAndGet(20 * SECOND);
        sendOn(0).answered(HTTP_2);
        Connections.Seat unanswered = sendOn(0);
        clock.addAndGet(SECOND);
        unanswered.end();
        assertEquals(client + 1, next());
    }

    @Test
    void anotherClientThatOpensAConnectionAndBringsNoAnswerIsReplacedAfter30SecondsOrLater() {
        lose();
        Connections.Seat replaced = sendOn(1);
        // LexQ hangs, so one more connection would not help.
        for (int seconds : new int[] {30, 30, 30, 30, 30, 32}) {
            int count = made.size();
            clock.addAndGet(seconds * SECOND - 1);
            next();
            assertEquals(count, made.size(), seconds + " s");
            clock.incrementAndGet();
            sendOn(count);
        }
        // A decision on a client that was replaced does not move the calls there, because it takes no more requests.
        decide(replaced);
        assertEquals(0, next());
    }

    /** Whether the client with this number stops. The tests are compiled for Java 17, which does not have the method. */
    private boolean stops(int client, boolean expected) throws Exception {
        Method awaitTermination = HttpClient.class.getMethod("awaitTermination", Duration.class);
        return (boolean) awaitTermination.invoke(made.get(client), Duration.ofMillis(expected ? 10_000 : 1));
    }

    @Test
    void aClientThatWasReplacedStops() throws Exception {
        assumeTrue(Runtime.version().feature() >= 21, "Before Java 21, no method stops an HttpClient");
        lose();
        assertTrue(take().failed(REFUSED, true));
        clock.addAndGet(SECOND);
        assertEquals(2, next());
        assertTrue(stops(1, true));
        assertFalse(stops(0, false) || stops(2, false));
    }

    @ParameterizedTest
    @ValueSource(longs = {-1, 0})
    void aClientThatNoCallHasUsedFor20SecondsStopsWhenLexqAnswers(long offset) throws Exception {
        assumeTrue(Runtime.version().feature() >= 21, "Before Java 21, no method stops an HttpClient");
        lose();
        decide(sendOn(1));
        clock.addAndGet(20 * SECOND + offset);
        sendOn(1).answered(HTTP_2);
        assertEquals(offset == 0, stops(0, offset == 0));
        assertFalse(stops(1, false));
        // When one is needed again, it does not have to wait.
        Connections.Seat unanswered = sendOn(1);
        clock.addAndGet(SECOND);
        unanswered.end();
        assertEquals(2, next());
    }

    @Test
    void theGarbageCollectorFindsAClientThatNoCallHasUsedFor20Seconds() throws Exception {
        lose();
        decide(sendOn(1));
        clock.addAndGet(20 * SECOND);
        sendOn(1).answered(HTTP_2);
        assertTrue(isCollected(0));
    }

    /** Whether the garbage collector finds the client with this number, because only the test still knows it. */
    private boolean isCollected(int client) throws Exception {
        WeakReference<HttpClient> reference = new WeakReference<>(made.set(client, null));
        for (int wait = 0; reference.get() != null && wait < 1000; wait++) {
            System.gc();
            Thread.sleep(10);
        }
        return reference.get() == null;
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aClientThatAnAttemptOrAnOpeningConnectionStillUsesDoesNotStop(boolean opening) throws Exception {
        assumeTrue(Runtime.version().feature() >= 21, "Before Java 21, no method stops an HttpClient");
        decide(send());
        List<Connections.Seat> late = fill(2);
        clock.addAndGet(SECOND);
        send().end();
        Connections.Seat trial = ask();
        assertEquals(1, client(trial));
        if (opening) {
            trial.end();
        } else {
            open(trial);
        }
        clock.addAndGet(20 * SECOND);
        late.get(0).answered(HTTP_2);
        assertFalse(stops(1, false));
        trial.failed(RESET, false);
        clock.addAndGet(20 * SECOND);
        late.get(1).answered(HTTP_2);
        assertTrue(stops(1, true));
    }

    /** Lets LexQ be silent on the current client for so long that a first attempt may go to one that is used again. */
    private void loseForLong() {
        Connections.Seat lost = send();
        clock.addAndGet(Connections.LONG_SILENCE_NANOS);
        lost.end();
    }

    @Test
    void beforeJava21EightClientsTakeTurns() {
        assumeTrue(Runtime.version().feature() < 21, "From Java 21 on, a client that was replaced stops");
        loseForLong();
        assertEquals(List.of(1, 2, 3, 4, 5, 6, 7, 1, 2, 3, 4, 5, 6, 7, 1, 2), tried(16));
        // One that has shut down does not come back.
        clock.addAndGet(Connections.LONGEST_WAIT_NANOS);
        Connections.Seat refused = take();
        assertEquals(3, client(refused));
        assertTrue(refused.failed(REFUSED, true));
        assertEquals(List.of(4, 8, 5), tried(3));
    }

    /** The JDK's client may count canceled requests there. It still has its thread and its connection. */
    @Test
    void beforeJava21AClientThatOnlyRefusesForAWhileComesBack() {
        assumeTrue(Runtime.version().feature() < 21, "From Java 21 on, a client that was replaced stops");
        loseForLong();
        for (int client = 1; client <= 7; client++) {
            clock.addAndGet(Connections.LONGEST_WAIT_NANOS);
            Connections.Seat seat = take();
            assertEquals(client, client(seat));
            assertFalse(open(seat).failed(RESET, false));
            clock.addAndGet(Connections.PAUSE_NANOS);
            sendOn(0).end();
            Connections.Seat refused = take();
            assertEquals(client, client(refused));
            assertTrue(refused.failed(REFUSED, false));
        }
        clock.addAndGet(Connections.LONGEST_WAIT_NANOS);
        assertEquals(1, next());
    }

    @Test
    void beforeJava21AClientThatTheGarbageCollectorHasFoundMakesRoomForANewOne() throws Exception {
        assumeTrue(Runtime.version().feature() < 21, "From Java 21 on, a client that was replaced stops");
        loseForLong();
        assertEquals(List.of(1, 2, 3, 4, 5, 6, 7), tried(7));
        assertTrue(isCollected(2));
        assertEquals(List.of(8, 1), tried(2));
    }

    @Test
    void beforeJava21OnlyARetryGoesToAClientThatIsUsedAgainAtOnce() {
        assumeTrue(Runtime.version().feature() < 21, "From Java 21 on, a client that was replaced stops");
        Connections.Seat lost = send();
        clock.addAndGet(SECOND);
        lost.end();
        assertEquals(List.of(1, 2, 3, 4, 5, 6, 7), tried(7));
        clock.addAndGet(Connections.LONGEST_WAIT_NANOS);
        // A firewall may have forgotten its connection, so a call that has lost no attempt yet stays.
        lost = sendOn(0);
        clock.addAndGet(7 * SECOND);
        lost.end();
        assertEquals(0, next());
        // It keeps its place although no attempt has used it yet.
        sendOn(0).answered(HTTP_2);
        lost = sendOn(0);
        clock.addAndGet(SECOND);
        lost.end();
        Connections.Seat retry = take(lost);
        assertEquals(1, client(retry));
        open(retry).answered(HTTP_2);
        // Now it has shown that it works, and the next one has not.
        assertEquals(1, next());
        clock.addAndGet(Connections.FRESH_NANOS);
        lost = sendOn(0);
        clock.addAndGet(SECOND);
        lost.end();
        assertEquals(0, next());
        assertEquals(2, client(take(lost)));
    }

    @Test
    void beforeJava21ARetryOverHttp11DoesNotGoToAClientThatIsUsedAgain() {
        makeSevenOverHttp11();
        // The open connections of a client that is used again may have been lost with the others.
        clock.addAndGet(2 * SECOND);
        assertEquals(0, retryAfterReset());
        // The last one that was made has kept its place.
        loseForLong();
        assertEquals(7, next());
    }

    @Test
    void beforeJava21ARetryOverHttp11DoesNotFollowACallToAClientThatIsUsedAgain() {
        makeSevenOverHttp11();
        Connections.Seat lost = sendOn(0);
        clock.addAndGet(Connections.LONGEST_WAIT_NANOS);
        sendOn(1);
        lost.end();
        assertEquals(0, client(take(lost)));
    }

    /** Lets a retry over HTTP/1.1 have a new client seven times, so there is no eighth one before Java 21. */
    private void makeSevenOverHttp11() {
        assumeTrue(Runtime.version().feature() < 21, "From Java 21 on, a client that was replaced stops");
        send().answered(HTTP_1_1);
        for (int client = 1; client <= 7; client++) {
            clock.addAndGet(Connections.LONGEST_WAIT_NANOS);
            assertEquals(client, retryAfterReset());
        }
    }

    /** The client for a retry over HTTP/1.1 after a connection of the first client broke. */
    private int retryAfterReset() {
        Connections.Seat broken = sendOn(0);
        broken.failed(RESET, false);
        Connections.Seat retry = take(broken);
        int client = client(retry);
        open(retry).answered(HTTP_1_1);
        return client;
    }

    /** The clients that this many attempts in a row try while LexQ answers on none. */
    private List<Integer> tried(int attempts) {
        List<Integer> clients = new ArrayList<>();
        for (int attempt = 0; attempt < attempts; attempt++) {
            clock.addAndGet(Connections.LONGEST_WAIT_NANOS);
            Connections.Seat seat = take();
            clients.add(client(seat));
            open(seat);
        }
        return clients;
    }

    @Test
    void anotherClientThatShutsDownAfterItsConnectionOpenedIsReplacedSooner() {
        lose();
        sendOn(1).end();
        clock.addAndGet(SECOND);
        sendOn(0).end();
        assertTrue(take().failed(REFUSED, true));
        clock.addAndGet(SECOND);
        assertEquals(2, next());
    }

    @Test
    void anotherClientThatHasBeenIdleFor20SecondsIsReplaced() {
        decide(send());
        Connections.Seat late = send();
        clock.set(SECOND);
        send().end();
        decide(sendOn(1));
        decide(late);
        // The second client is in use now, and it does not answer from here on.
        Connections.Seat unanswered = sendOn(1);
        clock.addAndGet(20 * SECOND - 1);
        unanswered.end();
        assertEquals(0, next());
        // A firewall may have forgotten the idle connection by now.
        clock.incrementAndGet();
        assertEquals(2, next());
    }

    @Test
    void anAnswerOverHttp11ShowsNothingAboutTheOtherConnectionsOfItsClient() {
        send().answered(HTTP_1_1);
        Connections.Seat broken = send();
        assertFalse(broken.failed(RESET, false));
        Connections.Seat late = take(broken);
        assertEquals(1, client(late));
        open(late);
        clock.set(Connections.FRESH_NANOS - SECOND);
        late.answered(HTTP_1_1);
        Connections.Seat unanswered = send();
        clock.set(Connections.FRESH_NANOS);
        unanswered.end();
        assertEquals(2, next());
    }

    @Test
    void anIdleClientThatMayNotBeReplacedYetIsTried() {
        lose();
        Connections.Seat trial = take();
        for (int seconds : new int[] {1, 2, 4, 8, 16}) {
            assertTrue(trial.failed(REFUSED, true));
            clock.addAndGet(seconds * SECOND);
            trial = take();
        }
        int client = client(trial);
        fail(open(trial));
        clock.addAndGet(32 * SECOND - 1);
        sendOn(0).end();
        trial = take();
        assertEquals(client, client(trial));
        // It could be replaced now, but this attempt may soon show that it works.
        clock.incrementAndGet();
        assertEquals(0, next());
        assertEquals(client + 1, made.size());
        trial.end();
        assertEquals(client + 1, next());
    }

    @Test
    void theNextTryTakesLongerEachTimeWhenNoOtherClientCanBeMade() {
        lose();
        noThread = true;
        List<Integer> secondsThatTried = new ArrayList<>();
        for (int second = 0; second < 40; second++) {
            int before = tries;
            assertEquals(0, next());
            if (tries > before) {
                secondsThatTried.add(second);
            }
            clock.addAndGet(SECOND);
        }
        assertEquals(List.of(0, 1, 3, 7, 15, 31), secondsThatTried);
        noThread = false;
        clock.addAndGet(23 * SECOND);
        assertEquals(1, next());
    }

    @Test
    void theClientInUseStaysWhenNoOtherCanBeMade() {
        noThread = true;
        Connections.Seat refused = take();
        assertTrue(refused.failed(REFUSED, true));
        // A client that cannot be made leaves files open, so the next try waits as well.
        for (long now : new long[] {0, SECOND - 1, SECOND}) {
            clock.set(now);
            assertEquals(0, client(take()));
            assertEquals(now < SECOND ? 2 : 3, tries);
        }
        assertNull(refused.next());
        for (HttpClient.Version version : HttpClient.Version.values()) {
            Connections.Seat unanswered = send();
            unanswered.end();
            clock.addAndGet(SECOND);
            assertEquals(0, client(take(unanswered)));
            send().answered(version);
        }
    }

    @Test
    void oneConnectionForEachClientGoesOnOpeningAfterItsAttemptIsGone() {
        // For this one, nothing is opening, because its request was not sent.
        Connections.Seat unsent = take();
        unsent.end();
        assertFalse(unsent.opens());
        Connections.Seat first = ask();
        Connections.Seat second = ask();
        first.end();
        second.end();
        assertTrue(first.opens());
        assertFalse(second.opens());
        assertFalse(first.connected());
        assertFalse(first.failed(new IOException("The attempt has ended"), false));
        assertFalse(first.opens());
        Connections.Seat next = ask();
        next.end();
        assertTrue(next.opens());
        Connections.Seat unanswered = lose();
        Connections.Seat trial = ask();
        Connections.Seat retry = take(unanswered);
        assertEquals(1, client(retry));
        assertTrue(trial.leaveUnopened());
        assertTrue(trial.opens());
        retry.end();
        assertFalse(retry.opens());
    }

    @Test
    void aConnectionThatIsOpenOrOfHttp11DoesNotGoOnOpening() {
        send().answered(HTTP_2);
        Connections.Seat connected = send();
        connected.end();
        assertFalse(connected.opens());
        send().answered(HTTP_1_1);
        Connections.Seat overHttp11 = ask();
        overHttp11.end();
        assertFalse(overHttp11.opens());
    }

    @Test
    void anAttemptGivesItsPlaceBackOnceHoweverItEnds() {
        List<Connections.Seat> onIt = fill(2);
        refuse(take()).end();
        onIt.get(0).answered(HTTP_2);
        // The connection has one free place now.
        for (Consumer<Connections.Seat> ends : List.<Consumer<Connections.Seat>>of(
                seat -> open(seat).answered(HTTP_2),
                seat -> assertFalse(open(seat).failed(RESET, false)),
                seat -> assertFalse(seat.failed(UNREACHED, false)),
                seat -> assertTrue(seat.leaveUnopened()),
                seat -> open(seat).end(),
                Connections.Seat::end)) {
            Connections.Seat only = take();
            assertTrue(only.hasPlace());
            assertTrue(take().waits());
            ends.accept(only);
            only.end();
            assertFalse(only.failed(new CancellationException(), false));
        }
        onIt.get(1).answered(HTTP_2);
        assertNoAttemptIsLeft();
    }

    @Test
    void anAttemptThatCannotBeSentGivesItsPlaceBack() throws Exception {
        for (int attempt = 0; attempt < 100; attempt++) {
            // The request has no address, so it cannot be built.
            Call call = new Call(connections, HttpRequest.newBuilder(), new byte[0], "key-1", Duration.ofSeconds(1),
                    SECOND, SECOND, true, null, Breaker.Permit.CLOSED);
            call.start();
            assertInstanceOf(IllegalStateException.class, call.ending.get(10, TimeUnit.SECONDS));
        }
        // None of them has a connection that goes on opening, so the next one may.
        Connections.Seat next = ask();
        next.end();
        assertTrue(next.opens());
        assertNoAttemptIsLeft();
    }

    @Test
    void theContractStatesTheLimitsOfThisClass() throws Exception {
        String contract = Files.readString(Path.of("CONTRACT.md")).replaceAll("\\s+", " ");
        assertEquals(SECOND, Connections.SILENCE_NANOS);
        assertEquals(SECOND, Connections.PAUSE_NANOS);
        assertEquals(SECOND, Connections.SHORTEST_WAIT_NANOS);
        assertEquals(50, Connections.OPENING_PART);
        // One attempt that got no answer in the default time is enough.
        long attempt = TimeUnit.MILLISECONDS.toNanos(Contract.ATTEMPT_TIMEOUT_MS);
        assertTrue(Connections.LONG_SILENCE_NANOS < attempt && Connections.LONG_SILENCE_NANOS > attempt - 2 * SECOND);
        long opening = TimeUnit.NANOSECONDS.toSeconds(Connections.OPENING_NANOS);
        long longSilence = TimeUnit.NANOSECONDS.toSeconds(Connections.LONG_SILENCE_NANOS);
        long fresh = TimeUnit.NANOSECONDS.toSeconds(Connections.FRESH_NANOS);
        long hangingWait = TimeUnit.NANOSECONDS.toSeconds(Connections.HANGING_WAIT_NANOS);
        for (String phrase : List.of(
                "or until it has been silent for " + longSilence + " seconds",
                "silent on the first one for " + longSilence + " seconds",
                "its last " + Connections.MANY_ERRORS + " answers were errors that the breaker does not count",
                "at most " + Connections.MAX_TRIALS + " of the attempts that wait",
                "still wait after " + TimeUnit.NANOSECONDS.toMillis(Connections.LOOK_NANOS) + " ms",
                "less than " + TimeUnit.NANOSECONDS.toMillis(Connections.ANSWERING_NANOS) + " ms",
                "already waited for " + opening + " seconds, or for a quarter",
                "While LexQ takes more than half of an attempt's time for an answer",
                "a slow one raises that time by at most a quarter and 1 ms",
                "otherwise after " + opening + " seconds, or after three quarters",
                "less than " + Connections.TIMES_THE_OPENING + " times the time that the last connection took to open goes back sooner",
                "less than " + Connections.TIMES_THE_OPENING + " times the time that the last connection took to open stays",
                "its last answer is " + fresh + " seconds old",
                "at least " + fresh + " seconds old",
                "used the second one for " + fresh + " seconds",
                "While " + Connections.MAX_REPLACED + " of them are left",
                "only after " + longSilence + " seconds of silence",
                "up to " + TimeUnit.NANOSECONDS.toMinutes(Connections.LONGEST_WAIT_NANOS) + " minutes",
                "at least " + hangingWait + " seconds while")) {
            assertTrue(contract.contains(phrase), "CONTRACT.md does not say: " + phrase);
        }
    }

    /** Once a connection is empty, it is unknown how many places it has, so any number of attempts may ask. */
    private void assertNoAttemptIsLeft() {
        Connections.Seat last = send();
        refuse(take()).end();
        last.answered(HTTP_2);
        for (int attempt = 0; attempt < 3; attempt++) {
            assertTrue(take().hasPlace());
        }
    }
}
