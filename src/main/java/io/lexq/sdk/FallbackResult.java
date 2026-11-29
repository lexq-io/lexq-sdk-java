package io.lexq.sdk;

/**
 * The fallback's value, and why the call needed it.
 *
 * @param <T> the type of the fallback's value
 */
public final class FallbackResult<T> implements ExecuteResult<T> {
    private final T value;
    private final LexqException error;

    FallbackResult(T value, LexqException error) {
        this.value = value;
        this.error = error;
    }

    /** {@link Source#FALLBACK}. */
    @Override
    public Source source() {
        return Source.FALLBACK;
    }

    /** What the fallback returned, which is {@code null} if it returned {@code null}. */
    public T value() {
        return value;
    }

    /** Why the call could not get LexQ's decision. */
    public LexqException error() {
        return error;
    }

    @Override
    public String toString() {
        return "FallbackResult[reason=" + error.reason() + "]";
    }
}
