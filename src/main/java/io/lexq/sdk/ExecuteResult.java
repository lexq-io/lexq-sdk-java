package io.lexq.sdk;

/**
 * What a call returns: LexQ's decision, or the fallback's value with the error. {@link #source()}
 * says which.
 *
 * <pre>{@code
 * ExecuteResult<Discount> result = lexq.execute(groupId, facts, error -> Discount.NONE);
 * if (result instanceof DecisionResult<Discount> decision) {
 *     // LexQ's decision. Store decision.traceId() with the order.
 * } else if (result instanceof FallbackResult<Discount> fallback) {
 *     // fallback.value() is what the fallback returned, and fallback.error() says why.
 * }
 * }</pre>
 *
 * @param <T> the type of the fallback's value
 */
public sealed interface ExecuteResult<T> permits DecisionResult, FallbackResult {
    /** {@link Source#LEXQ} for a {@link DecisionResult}, {@link Source#FALLBACK} for a {@link FallbackResult}. */
    Source source();
}
