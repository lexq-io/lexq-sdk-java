package io.lexq.sdk;

/** Why a call ended with the fallback. {@link LexqException#reason()} holds it. */
public enum Reason {
    /** The circuit breaker is open, so nothing was sent. */
    BREAKER_OPEN,
    /**
     * The client refused to send the request, so nothing was sent. The facts or the contexts hold a
     * value the client does not send, or nest deeper than LexQ allows, or the idempotency key is
     * empty or cannot go in a header unchanged. The exception's cause says which.
     */
    INVALID_INPUT,
    /** The call's deadline ran out before LexQ's whole answer arrived. */
    DEADLINE,
    /**
     * The last attempt did not get its whole answer within its own timeout, which ended before the
     * call's deadline, and no retry followed.
     */
    TIMEOUT,
    /**
     * The last attempt could not connect, the connection broke, or the JDK's HTTP client rejected the
     * reply. The message names the class of the exception that ended the attempt, such as
     * {@code java.net.ConnectException}, and the error has no cause: that exception's message can
     * quote a reply that is not valid HTTP. It is also the reason when so many calls wait for LexQ that the
     * attempt gets no place on a connection, and then the message names {@code java.io.IOException}, or when
     * the JVM cannot start a thread that the attempt needs, and then it names
     * {@code java.lang.OutOfMemoryError}.
     */
    CONNECTION,
    /**
     * An answer came back that is not a decision. {@link LexqException#status()} holds its HTTP
     * status, and {@link LexqException#errorCode()} holds LexQ's code when the answer carried one.
     */
    RESPONSE
}
