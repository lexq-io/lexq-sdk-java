package io.lexq.sdk;

import java.io.Serializable;
import java.time.Duration;
import java.util.Optional;
import java.util.OptionalInt;

/** One attempt of a call that did not return a decision. {@link LexqException#attempts()} lists them. */
public final class Attempt implements Serializable {
    private static final long serialVersionUID = 1L;

    /** How an attempt ended. */
    public enum Outcome {
        /**
         * The whole answer did not arrive within the time the attempt had: its own timeout, or what
         * was left of the call's deadline.
         */
        TIMEOUT,
        /**
         * The attempt could not connect, the connection broke, or the JDK's HTTP client rejected the
         * reply.
         */
        CONNECTION,
        /** An answer came back that is not a decision. */
        RESPONSE
    }

    private final Outcome outcome;
    private final Integer status;
    private final String errorCode;
    private final Duration duration;

    Attempt(Outcome outcome, Integer status, String errorCode, Duration duration) {
        this.outcome = outcome;
        this.status = status;
        this.errorCode = errorCode;
        this.duration = duration;
    }

    /** How the attempt ended. */
    public Outcome outcome() {
        return outcome;
    }

    /** The HTTP status, when an answer came back. */
    public OptionalInt status() {
        return status == null ? OptionalInt.empty() : OptionalInt.of(status);
    }

    /** LexQ's {@code errorCode}, when the answer carried one. */
    public Optional<String> errorCode() {
        return Optional.ofNullable(errorCode);
    }

    /** How long the attempt took. */
    public Duration duration() {
        return duration;
    }

    @Override
    public String toString() {
        StringBuilder out = new StringBuilder("Attempt[outcome=").append(outcome);
        if (status != null) {
            out.append(", status=").append(status.intValue());
        }
        if (errorCode != null) {
            out.append(", errorCode=").append(errorCode);
        }
        return out.append(", duration=").append(duration).append(']').toString();
    }
}
