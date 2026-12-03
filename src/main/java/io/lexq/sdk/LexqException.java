package io.lexq.sdk;

import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * Why a call could not get LexQ's decision. The fallback receives it, and
 * {@link FallbackResult#error()} holds it.
 *
 * <p>It never carries the API key, a value from the facts or the contexts, or a raw response body,
 * and its message is one line. Branch on {@link #reason()} and {@link #errorCode()}, not on the
 * message, which can change.
 *
 * <p>Keep {@link #idempotencyKey()} to repeat the call. When LexQ finished the call's decision and it
 * succeeded, a repeat with that key within 24 hours returns that decision instead of running it
 * again, unless a fault on LexQ's side keeps LexQ from finding it.
 * <a href="https://docs.lexq.io/api/execution#retrying-a-failed-call">Retrying a Failed
 * Call</a> says what a repeat gets otherwise.
 */
public final class LexqException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final Reason reason;
    private final Integer status;
    private final String errorCode;
    private final String traceId;
    private final List<Attempt> attempts;
    private final String idempotencyKey;

    LexqException(String message, Reason reason, Integer status, String errorCode, String traceId,
            List<Attempt> attempts, String idempotencyKey, Throwable cause) {
        super(message, cause);
        this.reason = reason;
        this.status = status;
        this.errorCode = errorCode;
        this.traceId = traceId;
        this.attempts = List.copyOf(attempts);
        this.idempotencyKey = idempotencyKey;
    }

    /** Why the call ended with the fallback. */
    public Reason reason() {
        return reason;
    }

    /** The HTTP status of the answer that ended the call, when the reason is {@link Reason#RESPONSE}. */
    public OptionalInt status() {
        return status == null ? OptionalInt.empty() : OptionalInt.of(status);
    }

    /**
     * LexQ's {@code errorCode}, such as {@code P-015} or {@code I-001}, when the answer that ended the
     * call carried one. The client keeps a code only when it is 1 to 32 ASCII letters, digits,
     * hyphens, or underscores. Compare it as a whole string.
     */
    public Optional<String> errorCode() {
        return Optional.ofNullable(errorCode);
    }

    /**
     * The trace ID of the failed execution, when the answer that ended the call carried one in
     * {@code data.traceId}. LexQ sends one for a failed execution it recorded in its execution
     * history, except in a {@code 500} with {@code C-004}. Store it as you would a decision's
     * {@link DecisionResult#traceId()}. The client keeps a trace ID only when it is 1 to 64 ASCII
     * letters, digits, hyphens, or underscores.
     */
    public Optional<String> traceId() {
        return Optional.ofNullable(traceId);
    }

    /** Every attempt, in order. Empty when nothing was sent. */
    public List<Attempt> attempts() {
        return attempts;
    }

    /**
     * The {@code Idempotency-Key} the call used, whether the caller passed it or the client generated
     * it. Empty when the key itself is why nothing was sent, because a key that cannot go in a header
     * could also break a log line.
     */
    public Optional<String> idempotencyKey() {
        return Optional.ofNullable(idempotencyKey);
    }
}
