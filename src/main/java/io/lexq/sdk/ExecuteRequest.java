package io.lexq.sdk;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;

/**
 * A call to one policy group with more than facts: contexts, an idempotency key, its own deadline,
 * or its own retry setting. Pass it to {@link LexqClient#execute(String, ExecuteRequest,
 * java.util.function.Function)}.
 *
 * <pre>{@code
 * ExecuteRequest request = ExecuteRequest.builder(Map.of("paymentAmount", new BigDecimal("150000")))
 *         .contexts(Map.of("trafficKey", customerKey))
 *         .idempotencyKey("checkout-" + orderId)
 *         .build();
 * }</pre>
 *
 * <p>The client reads the facts and the contexts when the call starts, before {@code execute} or
 * {@code executeAsync} returns, so a map changed after that changes nothing.
 */
public final class ExecuteRequest {
    private final Map<String, ?> facts;
    private final Map<String, ?> contexts;
    private final String idempotencyKey;
    private final Duration deadline;
    private final Long deadlineNanos;
    private final Boolean retries;

    private ExecuteRequest(Builder builder) {
        this.facts = builder.facts;
        this.contexts = builder.contexts;
        this.idempotencyKey = builder.idempotencyKey;
        this.deadline = builder.deadline;
        this.deadlineNanos = builder.deadlineNanos;
        this.retries = builder.retries;
    }

    /**
     * Starts a request with the facts the rules read, such as an order's amount and the customer's
     * tier. {@link LexqClient#execute(String, Map, java.util.function.Function)} says what the facts
     * can hold.
     *
     * @throws NullPointerException when {@code facts} is {@code null}
     */
    public static Builder builder(Map<String, ?> facts) {
        return new Builder(Objects.requireNonNull(facts, "facts"));
    }

    Map<String, ?> facts() {
        return facts;
    }

    Map<String, ?> contexts() {
        return contexts;
    }

    String idempotencyKey() {
        return idempotencyKey;
    }

    Duration deadline() {
        return deadline;
    }

    Long deadlineNanos() {
        return deadlineNanos;
    }

    Boolean retries() {
        return retries;
    }

    /** Builds an {@link ExecuteRequest}. Each method throws when its argument is {@code null} or out of range. */
    public static final class Builder {
        private final Map<String, ?> facts;
        private Map<String, ?> contexts;
        private String idempotencyKey;
        private Duration deadline;
        private Long deadlineNanos;
        private Boolean retries;

        private Builder(Map<String, ?> facts) {
            this.facts = facts;
        }

        /**
         * Request metadata, which LexQ stores with the execution. It takes the same values as the
         * facts. Put the A/B routing key here as {@code trafficKey}: LexQ reads
         * {@code contexts.trafficKey}, and a {@code trafficKey} in the facts is ignored, so the test
         * version receives no traffic. Make it a surrogate key or a keyed hash, never an email address
         * or a phone number, and keep other personal data out of the contexts too. Send
         * {@code trafficKey} as a string: LexQ routes a JSON number by the way it is written, so
         * {@code 109} and {@code 109.0} can get different versions. Values the rules read belong in
         * the facts. Without contexts, the request leaves them out.
         *
         * @throws NullPointerException when {@code contexts} is {@code null}
         */
        public Builder contexts(Map<String, ?> contexts) {
            this.contexts = Objects.requireNonNull(contexts, "contexts");
            return this;
        }

        /**
         * The {@code Idempotency-Key} for this call, sent unchanged on every attempt. Without one, the
         * client generates a random UUID for the call. A key must be one or more printable ASCII
         * characters with no space at either end, or the call goes to the fallback as
         * {@link Reason#INVALID_INPUT} without sending anything. LexQ accepts up to 255 characters and
         * answers a longer key with {@code 400} ({@code I-003}). LexQ stores the key with the
         * execution, so hash a long ID or one that is not ASCII, and keep personal data out of the key.
         *
         * <p>Pass your own key when you may cancel a call but still want its decision: a canceled call
         * does not report the key it used. If LexQ finished the canceled call's decision and it
         * succeeded, a repeat with the same key within 24 hours returns it, unless a fault on LexQ's
         * side keeps LexQ from finding it.
         *
         * @throws NullPointerException when {@code idempotencyKey} is {@code null}
         */
        public Builder idempotencyKey(String idempotencyKey) {
            this.idempotencyKey = Objects.requireNonNull(idempotencyKey, "idempotencyKey");
            return this;
        }

        /**
         * This call's deadline, in place of the client's. It covers every attempt and every wait
         * between attempts, but not the fallback.
         *
         * @throws NullPointerException when {@code deadline} is {@code null}
         * @throws IllegalArgumentException when {@code deadline} is not positive or is longer than
         *     {@code Long.MAX_VALUE} nanoseconds
         */
        public Builder deadline(Duration deadline) {
            this.deadlineNanos = LexqClient.nanos("deadline", deadline);
            this.deadline = deadline;
            return this;
        }

        /** Turns retries on or off for this call, in place of the client's setting. */
        public Builder retries(boolean retries) {
            this.retries = retries;
            return this;
        }

        /** The request. */
        public ExecuteRequest build() {
            return new ExecuteRequest(this);
        }
    }
}
