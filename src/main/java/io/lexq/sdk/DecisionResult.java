package io.lexq.sdk;

import java.util.List;
import java.util.Map;

/**
 * LexQ's decision: every field of LexQ's {@code data}, which {@link #data()} holds, and the fields
 * that the methods name.
 *
 * <p>The client merges nothing, so the facts come back in the three layers LexQ sends.
 * {@link #inputFacts()} holds the facts as LexQ received them. {@link #mutatedFacts()} holds the new
 * value of each fact the request sent that a rule changed, so a fact whose value did not change is
 * only in {@code inputFacts}. {@link #generatedVariables()} holds the keys the request did not send,
 * such as a {@code SET_FACT} target. A {@code MUTATE_FACT} that changes {@code paymentAmount} also
 * adds {@code paymentAmount__delta} there: the net change from the value the request sent, not the new
 * value. To send a decision's facts in a later call, take each value from {@code mutatedFacts} or
 * {@code generatedVariables} when it is there and from {@code inputFacts} otherwise, and leave out the
 * keys that end in {@code __delta}: LexQ answers {@code 400} ({@code P-068}) when such a key is
 * directly under {@code facts}.
 *
 * <p>A {@code BLOCK} action does not fail the call. It writes {@code isBlocked: true} and
 * {@code blockReason}, and the layer they arrive in depends on what the request sent, so check all
 * three:
 *
 * <pre>{@code
 * boolean blocked = Stream.of(decision.generatedVariables(), decision.mutatedFacts(), decision.inputFacts())
 *         .anyMatch(layer -> Boolean.TRUE.equals(layer.get("isBlocked")));
 * }</pre>
 *
 * <p>Send an earlier block under another key, such as {@code previouslyBlocked}: a request that sends
 * {@code isBlocked: true} looks blocked whether or not a {@code BLOCK} ran.
 *
 * <p>A map keeps the order of LexQ's keys, and a key whose value is JSON {@code null} maps to
 * {@code null}. A nested object is a {@code Map<String, Object>}, a list is a {@code List<Object>},
 * and every number is a {@link java.math.BigDecimal} with the digits and the scale LexQ wrote, so
 * {@code 1.50} stays {@code 1.50}. Compare two numbers with {@code compareTo}: {@code equals} is false
 * between {@code 20} and {@code 20.0}. A value that holds a LexQ enum, such as {@code status} in
 * {@link #decisionTraces()}, is a {@code String}, or {@code null}, and LexQ can add values. None of
 * the maps and lists can be changed.
 *
 * @param <T> the type of the fallback's value, which this result does not hold
 */
public final class DecisionResult<T> implements ExecuteResult<T> {
    private final Map<String, Object> data;
    private final String traceId;
    private final String executedAt;
    private final long totalProcessingTimeMs;
    private final Map<String, Object> inputFacts;
    private final Map<String, Object> inputContexts;
    private final Map<String, Object> mutatedFacts;
    private final Map<String, Object> generatedVariables;
    private final List<Map<String, Object>> executionTraces;
    private final List<Map<String, Object>> decisionTraces;

    DecisionResult(Map<String, Object> data, String traceId, String executedAt, long totalProcessingTimeMs,
            Map<String, Object> inputFacts, Map<String, Object> inputContexts, Map<String, Object> mutatedFacts,
            Map<String, Object> generatedVariables, List<Map<String, Object>> executionTraces,
            List<Map<String, Object>> decisionTraces) {
        this.data = data;
        this.traceId = traceId;
        this.executedAt = executedAt;
        this.totalProcessingTimeMs = totalProcessingTimeMs;
        this.inputFacts = inputFacts;
        this.inputContexts = inputContexts;
        this.mutatedFacts = mutatedFacts;
        this.generatedVariables = generatedVariables;
        this.executionTraces = executionTraces;
        this.decisionTraces = decisionTraces;
    }

    /** {@link Source#LEXQ}, even when LexQ's {@code data} has a field named {@code source}. */
    @Override
    public Source source() {
        return Source.LEXQ;
    }

    /**
     * Every field of LexQ's {@code data}, as LexQ sent it. A field LexQ adds after this release is
     * here before this class names it.
     */
    public Map<String, Object> data() {
        return data;
    }

    /**
     * The execution's audit handle. Store it with the record the decision applies to. A repeat that
     * LexQ answered from the idempotency key has the first call's {@code traceId} and
     * {@code executedAt}.
     */
    public String traceId() {
        return traceId;
    }

    /** When LexQ ran the decision, as LexQ wrote it, such as {@code 2026-04-27T09:44:10.512384Z}. */
    public String executedAt() {
        return executedAt;
    }

    /** How long LexQ took to run the decision, in milliseconds. */
    public long totalProcessingTimeMs() {
        return totalProcessingTimeMs;
    }

    /** The facts as LexQ received them. */
    public Map<String, Object> inputFacts() {
        return inputFacts;
    }

    /** The {@code contexts} the request sent, or an empty map when it sent none. */
    public Map<String, Object> inputContexts() {
        return inputContexts;
    }

    /** The new value of each fact the request sent that a rule changed. */
    public Map<String, Object> mutatedFacts() {
        return mutatedFacts;
    }

    /** The keys the request did not send, such as a {@code SET_FACT} target and the {@code __delta} keys. */
    public Map<String, Object> generatedVariables() {
        return generatedVariables;
    }

    /** How LexQ evaluated each rule, as LexQ wrote each entry. Empty when LexQ sent none. */
    public List<Map<String, Object>> executionTraces() {
        return executionTraces;
    }

    /** Why each rule LexQ evaluated fired or did not, as LexQ wrote each entry. Empty when LexQ sent none. */
    public List<Map<String, Object>> decisionTraces() {
        return decisionTraces;
    }

    /**
     * The {@code traceId} only, because the facts can hold personal data. It stays on one line: a
     * character that could break the line or change how it reads is written as a
     * {@code \}{@code uXXXX} escape.
     */
    @Override
    public String toString() {
        return "DecisionResult[traceId=" + Text.escaped(traceId) + "]";
    }
}
