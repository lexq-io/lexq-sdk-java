package io.lexq.sdk;

import java.math.BigDecimal;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Reads what one attempt came back with. */
final class Answers {
    private Answers() {}

    /** What one attempt came back with. */
    sealed interface Outcome {}

    /** LexQ's decision. */
    record Decided(DecisionResult<?> decision) implements Outcome {}

    /** No whole answer within the time the attempt had. */
    record TimedOut() implements Outcome {}

    /** The attempt could not connect, the connection broke, or the JDK's HTTP client rejected the reply. */
    record Unreached(Throwable cause) implements Outcome {}

    /**
     * An answer that is not a decision. {@code errorCode} and {@code traceId} are {@code null} when
     * the body carried none of the right form, and {@code retryAfter} when the response had no
     * {@code Retry-After}.
     */
    record Answered(int status, String errorCode, String traceId, String message, String retryAfter)
            implements Outcome {}

    // LexQ's codes look like P-015 or ACT-033. A value that is not a short token, such as text with
    // a line break, is not kept as a code.
    private static final Pattern ERROR_CODE = Pattern.compile("[A-Za-z0-9_-]{1," + Contract.MAX_ERROR_CODE_LENGTH + "}");
    // The trace ID of a failed execution, kept only in the same kind of short token.
    private static final Pattern TRACE_ID = Pattern.compile("[A-Za-z0-9_-]{1," + Contract.MAX_TRACE_ID_LENGTH + "}");

    private static final String REDIRECT = ", a redirect, which the client does not follow";
    private static final String TOO_LARGE = " with a body larger than " + Contract.MAX_RESPONSE_BYTES + " bytes";
    private static final String NOT_JSON = " with a body that is not JSON";
    private static final String NOT_AN_OBJECT = " with JSON that is not an object";
    private static final String SUCCESS_WITHOUT_2XX = " with result SUCCESS, which only a 2xx status can carry";
    private static final String SUCCESS_WITHOUT_DATA = " with result SUCCESS but no data";
    private static final String NO_SUCCESS = " without result SUCCESS";

    /**
     * What an answer is. {@code body} is {@code null} when it was larger than
     * {@link Contract#MAX_RESPONSE_BYTES}.
     */
    static Outcome classify(int status, byte[] body, String retryAfter) {
        boolean redirect = status >= 300 && status < 400;
        if (body == null) {
            return new Answered(status, null, null, said(status, null, redirect ? REDIRECT : TOO_LARGE, null),
                    retryAfter);
        }
        Object read;
        try {
            read = JsonReader.read(body);
        } catch (UnreadableJsonException e) {
            // A load balancer's error page or a wrong host's 404 is HTML.
            String problem = redirect ? REDIRECT : e.limit() != null ? " with " + e.limit() : NOT_JSON;
            return new Answered(status, null, null, said(status, null, problem, null), retryAfter);
        }
        if (!(read instanceof Map<?, ?> object)) {
            return new Answered(status, null, null, said(status, null, redirect ? REDIRECT : NOT_AN_OBJECT, null),
                    retryAfter);
        }
        String errorCode = object.get("errorCode") instanceof String code && ERROR_CODE.matcher(code).matches()
                ? code
                : null;
        // LexQ puts the trace ID of a failed execution it recorded in data.traceId, except in a 500
        // with C-004.
        String traceId = "ERROR".equals(object.get("result")) && object.get("data") instanceof Map<?, ?> failed
                && failed.get("traceId") instanceof String id && TRACE_ID.matcher(id).matches()
                ? id
                : null;
        String message = object.get("message") instanceof String text ? text : null;
        if (redirect) {
            return new Answered(status, errorCode, traceId, said(status, errorCode, REDIRECT, message), retryAfter);
        }
        boolean succeeded = status >= 200 && status < 300;
        if ("SUCCESS".equals(object.get("result"))) {
            if (!succeeded) {
                return new Answered(status, errorCode, null, said(status, errorCode, SUCCESS_WITHOUT_2XX, message),
                        retryAfter);
            }
            if (!(object.get("data") instanceof Map<?, ?> data)) {
                return new Answered(status, errorCode, null, said(status, errorCode, SUCCESS_WITHOUT_DATA, message),
                        retryAfter);
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> fields = (Map<String, Object>) data;
            Object decision = decision(fields);
            if (decision instanceof DecisionResult<?> result) {
                return new Decided(result);
            }
            return new Answered(status, errorCode, null,
                    said(status, errorCode, " with result SUCCESS but a decision " + decision, message), retryAfter);
        }
        if (succeeded) {
            return new Answered(status, errorCode, traceId, said(status, errorCode, NO_SUCCESS, message), retryAfter);
        }
        return new Answered(status, errorCode, traceId, said(status, errorCode, "", message), retryAfter);
    }

    /**
     * The error message for an answer: the status, the code, what is wrong, and LexQ's message on one
     * line and cut to {@link Contract#MAX_MESSAGE_LENGTH}.
     */
    private static String said(int status, String errorCode, String problem, String message) {
        StringBuilder out = new StringBuilder("LexQ answered ").append(status);
        if (errorCode != null) {
            out.append(' ').append(errorCode);
        }
        out.append(problem);
        String shown = message == null ? "" : Text.spaced(message);
        if (!shown.isEmpty()) {
            out.append(": ").append(Text.cut(shown, Contract.MAX_MESSAGE_LENGTH));
        }
        return out.toString();
    }

    /**
     * LexQ's decision with every field LexQ sent, or what is wrong with it. The client computes
     * nothing from the trace entries, so it checks only that each list holds objects.
     */
    private static Object decision(Map<String, Object> data) {
        if (!(data.get("traceId") instanceof String traceId) || traceId.isEmpty()) {
            return "without a traceId";
        }
        if (!(data.get("executedAt") instanceof String executedAt) || executedAt.isEmpty()) {
            return "without executedAt";
        }
        if (!(data.get("totalProcessingTimeMs") instanceof BigDecimal time)) {
            return "whose totalProcessingTimeMs is not a number";
        }
        long totalProcessingTimeMs;
        try {
            totalProcessingTimeMs = time.longValueExact();
        } catch (ArithmeticException e) {
            return "whose totalProcessingTimeMs is not a whole number that a long holds";
        }
        Map<String, Object> inputFacts = layer(data.get("inputFacts"));
        if (inputFacts == null) {
            return "whose inputFacts is not an object";
        }
        Map<String, Object> inputContexts = layer(data.get("inputContexts"));
        if (inputContexts == null) {
            return "whose inputContexts is not an object";
        }
        Map<String, Object> mutatedFacts = layer(data.get("mutatedFacts"));
        if (mutatedFacts == null) {
            return "whose mutatedFacts is not an object";
        }
        Map<String, Object> generatedVariables = layer(data.get("generatedVariables"));
        if (generatedVariables == null) {
            return "whose generatedVariables is not an object";
        }
        List<Map<String, Object>> executionTraces = traces(data.get("executionTraces"));
        if (executionTraces == null) {
            return "whose executionTraces is not a list of objects";
        }
        List<Map<String, Object>> decisionTraces = traces(data.get("decisionTraces"));
        if (decisionTraces == null) {
            return "whose decisionTraces is not a list of objects";
        }
        return new DecisionResult<>(data, traceId, executedAt, totalProcessingTimeMs, inputFacts, inputContexts,
                mutatedFacts, generatedVariables, executionTraces, decisionTraces);
    }

    /** A fact layer or the contexts, or {@code null} when it is not an object. A missing one is empty. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> layer(Object value) {
        if (value == null) {
            return Collections.emptyMap();
        }
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : null;
    }

    /** A trace list, or {@code null} when it is not a list of objects. A missing list is empty. */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> traces(Object value) {
        if (value == null) {
            return Collections.emptyList();
        }
        if (!(value instanceof List<?> list)) {
            return null;
        }
        for (Object entry : list) {
            if (!(entry instanceof Map<?, ?>)) {
                return null;
            }
        }
        return (List<Map<String, Object>>) list;
    }
}
