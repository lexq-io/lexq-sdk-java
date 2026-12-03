package io.lexq.sdk;

/**
 * A response body that {@link JsonReader} does not read: one that is not JSON, or JSON past one of
 * the reader's limits. The message says what is wrong, gives the offset when the body is UTF-8, and
 * never quotes the body.
 */
final class UnreadableJsonException extends Exception {
    private static final long serialVersionUID = 1L;

    private final String limit;

    UnreadableJsonException(String message) {
        this(message, null);
    }

    UnreadableJsonException(String message, String limit) {
        super(message);
        this.limit = limit;
    }

    /**
     * What the body holds past a limit, as words that can follow "with" in a message, or
     * {@code null} when the body is not JSON.
     */
    String limit() {
        return limit;
    }
}
