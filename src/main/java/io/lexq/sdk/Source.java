package io.lexq.sdk;

/** Where a call's result came from. {@link ExecuteResult#source()} holds it. */
public enum Source {
    /** LexQ's decision, in a {@link DecisionResult}. */
    LEXQ,
    /** The fallback's value, in a {@link FallbackResult}, because the call could not get LexQ's decision. */
    FALLBACK
}
