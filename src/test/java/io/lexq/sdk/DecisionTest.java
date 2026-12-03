package io.lexq.sdk;

import static io.lexq.sdk.FakeLexq.CALL_FIELDS;
import static io.lexq.sdk.FakeLexq.FALLBACK;
import static io.lexq.sdk.FakeLexq.decisionOf;
import static io.lexq.sdk.FakeLexq.errorOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** Returning a decision and the rules for numbers, in spec/SPEC.md. */
class DecisionTest {

    private static final String GROUP = "01f2b274-0000-4000-8000-000000000001";
    private static final String VERSION = "a6062090-0000-4000-8000-000000000001";
    private static final String RULE = "3b16ced1-0000-4000-8000-000000000001";

    /** The single-group response the Execution API reference shows, with its shortened IDs written out. */
    private static final String DOCUMENTED = "{\"traceId\":\"2e31f2b8-6c1d-4b8e-9f00-000000000001\","
            + "\"executedAt\":\"2026-04-27T09:44:10.512384Z\",\"totalProcessingTimeMs\":3,"
            + "\"inputFacts\":{\"userId\":\"user_abc\",\"paymentAmount\":150000,\"customerTier\":\"VIP\"},"
            + "\"inputContexts\":{\"channel\":\"mobile-app\"},"
            + "\"mutatedFacts\":{\"paymentAmount\":135000},\"generatedVariables\":{\"paymentAmount__delta\":-15000},"
            + "\"executionTraces\":[{\"policyGroupId\":\"" + GROUP + "\",\"policyVersionId\":\"" + VERSION
            + "\",\"ruleId\":\"" + RULE + "\",\"ruleName\":\"VIP 10% Discount\",\"matched\":true,"
            + "\"matchExpression\":\"(customerTier == 'VIP') && (paymentAmount >= 100000)\","
            + "\"generatedActions\":[{\"type\":\"MUTATE_FACT\",\"parameters\":{\"method\":\"PERCENTAGE\",\"operand\":10,"
            + "\"operator\":\"SUB\",\"targetVar\":\"paymentAmount\"}}]}],"
            + "\"decisionTraces\":[{\"ruleId\":\"" + RULE + "\",\"ruleName\":\"VIP 10% Discount\",\"policyGroupId\":\""
            + GROUP + "\",\"policyVersionId\":\"" + VERSION + "\",\"status\":\"SELECTED\",\"reasonCode\":\"FINAL_WINNER\","
            + "\"reasonDetail\":null}]}";

    private static DecisionResult<String> decide(String data) throws Exception {
        try (FakeLexq lexq = FakeLexq.start(FakeLexq.decision(data))) {
            return decisionOf(lexq.client().build().execute("group-1", Map.of(), FALLBACK));
        }
    }

    private static LexqException refusedDecision(String data) throws Exception {
        try (FakeLexq lexq = FakeLexq.start(FakeLexq.decision(data))) {
            return errorOf(lexq.client().build().execute("group-1", Map.of(), FALLBACK));
        }
    }

    private static BigDecimal n(String text) {
        return new BigDecimal(text);
    }

    @Test
    void theDecisionCarriesTheResponseTheExecutionApiReferenceShows() throws Exception {
        DecisionResult<String> decision = decide(DOCUMENTED);
        assertEquals(Source.LEXQ, decision.source());
        assertEquals("2e31f2b8-6c1d-4b8e-9f00-000000000001", decision.traceId());
        assertEquals("2026-04-27T09:44:10.512384Z", decision.executedAt());
        assertEquals(3, decision.totalProcessingTimeMs());
        assertEquals(Map.of("userId", "user_abc", "paymentAmount", n("150000"), "customerTier", "VIP"),
                decision.inputFacts());
        assertEquals(Map.of("channel", "mobile-app"), decision.inputContexts());
        assertEquals(Map.of("paymentAmount", n("135000")), decision.mutatedFacts());
        assertEquals(Map.of("paymentAmount__delta", n("-15000")), decision.generatedVariables());
        assertEquals(List.of(Map.of("policyGroupId", GROUP, "policyVersionId", VERSION, "ruleId", RULE,
                "ruleName", "VIP 10% Discount", "matched", true,
                "matchExpression", "(customerTier == 'VIP') && (paymentAmount >= 100000)",
                "generatedActions", List.of(Map.of("type", "MUTATE_FACT", "parameters", Map.of("method", "PERCENTAGE",
                        "operand", n("10"), "operator", "SUB", "targetVar", "paymentAmount"))))),
                decision.executionTraces());
        Map<String, Object> trace = new LinkedHashMap<>();
        trace.put("ruleId", RULE);
        trace.put("ruleName", "VIP 10% Discount");
        trace.put("policyGroupId", GROUP);
        trace.put("policyVersionId", VERSION);
        trace.put("status", "SELECTED");
        trace.put("reasonCode", "FINAL_WINNER");
        trace.put("reasonDetail", null);
        assertEquals(List.of(trace), decision.decisionTraces());
    }

    @Test
    void theDecisionHoldsEveryFieldOfLexqsData() throws Exception {
        DecisionResult<String> decision = decide(DOCUMENTED);
        assertEquals(List.of("traceId", "executedAt", "totalProcessingTimeMs", "inputFacts", "inputContexts",
                "mutatedFacts", "generatedVariables", "executionTraces", "decisionTraces"),
                new ArrayList<>(decision.data().keySet()));
        assertEquals(n("3"), decision.data().get("totalProcessingTimeMs"));
        assertEquals(decision.inputFacts(), decision.data().get("inputFacts"));
    }

    @Test
    void aFieldLexqAddsLaterReachesTheCallerWithItsNumbersExact() throws Exception {
        DecisionResult<String> decision = decide("{\"traceId\":\"t\"," + CALL_FIELDS
                + ",\"riskScore\":{\"value\":1.50},\"executionTraces\":[{\"weight\":0.10}]}");
        BigDecimal value = (BigDecimal) ((Map<?, ?>) decision.data().get("riskScore")).get("value");
        assertEquals("1.50", value.toString());
        assertEquals("0.10", decision.executionTraces().get(0).get("weight").toString());
    }

    @Test
    void sourceIsTheClientsEvenWhenLexqsDataHasAFieldNamedSource() throws Exception {
        DecisionResult<String> decision = decide("{\"traceId\":\"t\"," + CALL_FIELDS + ",\"source\":\"fallback\"}");
        assertEquals(Source.LEXQ, decision.source());
        assertEquals("fallback", decision.data().get("source"));
    }

    @Test
    void keysThatOtherParsersTreatAsInstructionsStayOrdinaryKeys() throws Exception {
        DecisionResult<String> decision = decide("{\"traceId\":\"t\"," + CALL_FIELDS
                + ",\"@class\":\"java.lang.Runtime\",\"inputFacts\":{\"@type\":\"java.net.URL\",\"__proto__\":{}}}");
        assertEquals("java.lang.Runtime", decision.data().get("@class"));
        assertEquals("java.net.URL", decision.inputFacts().get("@type"));
        assertEquals(Map.of(), decision.inputFacts().get("__proto__"));
    }

    @Test
    void theFactLayersComeBackAsLexqSentThemEachOnItsOwn() throws Exception {
        DecisionResult<String> decision = decide("{\"traceId\":\"t\"," + CALL_FIELDS
                + ",\"inputFacts\":{\"paymentAmount\":150000,\"tier\":\"VIP\"},\"mutatedFacts\":{\"paymentAmount\":135000},"
                + "\"generatedVariables\":{\"paymentAmount__delta\":-15000,\"coupon\":\"VIP10\"}}");
        assertEquals(Map.of("paymentAmount", n("150000"), "tier", "VIP"), decision.inputFacts());
        assertEquals(Map.of("paymentAmount", n("135000")), decision.mutatedFacts());
        assertEquals(Map.of("paymentAmount__delta", n("-15000"), "coupon", "VIP10"), decision.generatedVariables());
    }

    @Test
    void theBlockCheckOfTheDocumentationFindsABlockInEveryLayer() throws Exception {
        for (String layer : List.of("generatedVariables", "mutatedFacts", "inputFacts")) {
            DecisionResult<String> decision = decide("{\"traceId\":\"t\"," + CALL_FIELDS + ",\"" + layer
                    + "\":{\"isBlocked\":true,\"blockReason\":\"Young account\"}}");
            boolean blocked = Stream.of(decision.generatedVariables(), decision.mutatedFacts(), decision.inputFacts())
                    .anyMatch(facts -> Boolean.TRUE.equals(facts.get("isBlocked")));
            assertTrue(blocked, layer);
        }
        DecisionResult<String> notBlocked = decide("{\"traceId\":\"t\"," + CALL_FIELDS
                + ",\"inputFacts\":{\"isBlocked\":false}}");
        assertFalse(Stream.of(notBlocked.generatedVariables(), notBlocked.mutatedFacts(), notBlocked.inputFacts())
                .anyMatch(facts -> Boolean.TRUE.equals(facts.get("isBlocked"))));
    }

    @Test
    void aLayerTheContextsOrATraceListThatLexqLeavesOutOrSendsAsNullIsEmpty() throws Exception {
        for (String data : List.of("{\"traceId\":\"t\"," + CALL_FIELDS + "}",
                "{\"traceId\":\"t\"," + CALL_FIELDS + ",\"inputFacts\":null,\"inputContexts\":null,\"mutatedFacts\":null,"
                        + "\"generatedVariables\":null,\"executionTraces\":null,\"decisionTraces\":null}")) {
            DecisionResult<String> decision = decide(data);
            assertEquals(Map.of(), decision.inputFacts());
            assertEquals(Map.of(), decision.inputContexts());
            assertEquals(Map.of(), decision.mutatedFacts());
            assertEquals(Map.of(), decision.generatedVariables());
            assertEquals(List.of(), decision.executionTraces());
            assertEquals(List.of(), decision.decisionTraces());
        }
    }

    @Test
    void aDecisionThatIsMissingAFieldOrHasOneOfTheWrongTypeIsAFailureThatNamesWhatIsWrong() throws Exception {
        String layers = ",\"inputFacts\":{},\"executionTraces\":[]";
        Map<String, String> broken = new LinkedHashMap<>();
        broken.put("{" + CALL_FIELDS + layers + "}", "without a traceId");
        broken.put("{\"traceId\":\"\"," + CALL_FIELDS + "}", "without a traceId");
        broken.put("{\"traceId\":7," + CALL_FIELDS + "}", "without a traceId");
        broken.put("{\"traceId\":\"t\",\"totalProcessingTimeMs\":3}", "without executedAt");
        broken.put("{\"traceId\":\"t\",\"executedAt\":\"x\",\"totalProcessingTimeMs\":\"3\"}",
                "whose totalProcessingTimeMs is not a number");
        broken.put("{\"traceId\":\"t\",\"executedAt\":\"x\"}", "whose totalProcessingTimeMs is not a number");
        broken.put("{\"traceId\":\"t\",\"executedAt\":\"x\",\"totalProcessingTimeMs\":3.5}",
                "whose totalProcessingTimeMs is not a whole number that a long holds");
        broken.put("{\"traceId\":\"t\",\"executedAt\":\"x\",\"totalProcessingTimeMs\":1E+19}",
                "whose totalProcessingTimeMs is not a whole number that a long holds");
        broken.put("{\"traceId\":\"t\"," + CALL_FIELDS + ",\"inputFacts\":[]}", "whose inputFacts is not an object");
        broken.put("{\"traceId\":\"t\"," + CALL_FIELDS + ",\"inputContexts\":\"x\"}",
                "whose inputContexts is not an object");
        broken.put("{\"traceId\":\"t\"," + CALL_FIELDS + ",\"mutatedFacts\":1}", "whose mutatedFacts is not an object");
        broken.put("{\"traceId\":\"t\"," + CALL_FIELDS + ",\"generatedVariables\":true}",
                "whose generatedVariables is not an object");
        broken.put("{\"traceId\":\"t\"," + CALL_FIELDS + ",\"executionTraces\":{}}",
                "whose executionTraces is not a list of objects");
        broken.put("{\"traceId\":\"t\"," + CALL_FIELDS + ",\"decisionTraces\":[{},1]}",
                "whose decisionTraces is not a list of objects");
        for (Map.Entry<String, String> entry : broken.entrySet()) {
            LexqException error = refusedDecision(entry.getKey());
            assertEquals(Reason.RESPONSE, error.reason(), entry.getKey());
            assertEquals(OptionalInt.of(200), error.status(), entry.getKey());
            assertEquals("LexQ answered 200 with result SUCCESS but a decision " + entry.getValue(), error.getMessage(),
                    entry.getKey());
        }
        assertEquals(3, decide("{\"traceId\":\"t\",\"executedAt\":\"x\",\"totalProcessingTimeMs\":3.0}")
                .totalProcessingTimeMs());
    }

    @Test
    void aValueThatHoldsALexqEnumArrivesAsLexqSentIt() throws Exception {
        DecisionResult<String> decision = decide("{\"traceId\":\"t\"," + CALL_FIELDS
                + ",\"decisionTraces\":[{\"status\":null},{\"status\":\"A_STATUS_ADDED_LATER\"},{}]}");
        assertNull(decision.decisionTraces().get(0).get("status"));
        assertEquals("A_STATUS_ADDED_LATER", decision.decisionTraces().get(1).get("status"));
        assertFalse(decision.decisionTraces().get(2).containsKey("status"));
    }

    @Test
    void noMapOrListOfTheDecisionCanBeChanged() throws Exception {
        DecisionResult<String> decision = decide(DOCUMENTED);
        assertThrows(UnsupportedOperationException.class, () -> decision.data().put("a", 1));
        assertThrows(UnsupportedOperationException.class, () -> decision.inputFacts().put("a", 1));
        assertThrows(UnsupportedOperationException.class, () -> decision.inputContexts().clear());
        assertThrows(UnsupportedOperationException.class, () -> decision.mutatedFacts().remove("paymentAmount"));
        assertThrows(UnsupportedOperationException.class, () -> decision.generatedVariables().put("a", 1));
        assertThrows(UnsupportedOperationException.class, () -> decision.executionTraces().clear());
        assertThrows(UnsupportedOperationException.class, () -> decision.decisionTraces().get(0).put("a", 1));
        DecisionResult<String> empty = decide("{\"traceId\":\"t\"," + CALL_FIELDS + "}");
        assertThrows(UnsupportedOperationException.class, () -> empty.inputFacts().put("a", 1));
        assertThrows(UnsupportedOperationException.class, () -> empty.decisionTraces().add(Map.of()));
    }

    @Test
    void theTextOfADecisionHoldsOnlyItsTraceIdOnOneLine() throws Exception {
        assertEquals("DecisionResult[traceId=t\\u000aINFO]",
                decide("{\"traceId\":\"t\\nINFO\"," + CALL_FIELDS + ",\"inputFacts\":{\"card\":\"4111\"}}").toString());
    }

    @Test
    void anAmountWithMoreThan34SignificantDigitsGoesOutAndComesBackWithEveryDigit() throws Exception {
        BigDecimal amount = n("1234567890123456789012345678901234.5678");
        assertTrue(amount.precision() > 34);
        try (FakeLexq lexq = FakeLexq.start(echo())) {
            DecisionResult<String> decision =
                    decisionOf(lexq.client().build().execute("group-1", Map.of("amount", amount), FALLBACK));
            assertEquals("{\"facts\":{\"amount\":1234567890123456789012345678901234.5678}}", lexq.received.get(0).text());
            BigDecimal back = (BigDecimal) decision.inputFacts().get("amount");
            assertEquals(amount.unscaledValue(), back.unscaledValue());
            assertEquals(amount.scale(), back.scale());
        }
    }

    @Test
    void everyNumberComesBackWithTheDigitsAndTheScaleLexqWroteAndGoesBackOutTheSame() throws Exception {
        String facts = "{\"a\":1.50,\"b\":1E+400,\"c\":0.0000001,\"d\":-0.0,\"e\":20,\"f\":20.0,\"g\":[1e2]}";
        DecisionResult<String> decision = decide("{\"traceId\":\"t\"," + CALL_FIELDS + ",\"inputFacts\":" + facts + "}");
        Map<String, Object> read = decision.inputFacts();
        assertEquals("1.50", read.get("a").toString());
        assertEquals("1E+400", read.get("b").toString());
        assertEquals(7, ((BigDecimal) read.get("c")).scale());
        assertEquals(0, ((BigDecimal) read.get("e")).compareTo((BigDecimal) read.get("f")));
        assertFalse(read.get("e").equals(read.get("f")));
        try (FakeLexq lexq = FakeLexq.start(FakeLexq.decision())) {
            decisionOf(lexq.client().build().execute("group-1", read, FALLBACK));
            assertEquals("{\"facts\":{\"a\":1.50,\"b\":1E+400,\"c\":1E-7,\"d\":0.0,\"e\":20,\"f\":20.0,\"g\":[1E+2]}}",
                    lexq.received.get(0).text());
        }
    }

    @Test
    void aStringIsSentAsAStringNotAsANumber() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(FakeLexq.decision())) {
            decisionOf(lexq.client().build().execute("group-1", Map.of("amount", "150000"), FALLBACK));
            assertEquals("{\"facts\":{\"amount\":\"150000\"}}", lexq.received.get(0).text());
        }
    }

    /** A decision whose inputFacts are the facts the request sent, as LexQ echoes them. */
    private static FakeLexq.Responder echo() {
        return (exchange, server) -> {
            String request = server.received.get(server.received.size() - 1).text();
            String facts = request.substring("{\"facts\":".length(), request.length() - 1);
            byte[] body = ("{\"result\":\"SUCCESS\",\"data\":{\"traceId\":\"t\"," + CALL_FIELDS + ",\"inputFacts\":"
                    + facts + "}}").getBytes(StandardCharsets.UTF_8);
            FakeLexq.bytes(200, "application/json", body, Map.of()).respond(exchange, server);
        };
    }

    @Test
    void theExampleOfTheDocumentationCompiles() {
        // The pattern in ExecuteResult's documentation, checked by the compiler of this test.
        ExecuteResult<String> result = new FallbackResult<>("fallback",
                new LexqException("m", Reason.DEADLINE, null, null, null, List.of(), "k", null));
        String seen;
        if (result instanceof DecisionResult<String> decision) {
            seen = decision.traceId();
        } else if (result instanceof FallbackResult<String> fallback) {
            seen = fallback.value();
        } else {
            seen = null;
        }
        assertEquals("fallback", seen);
        assertEquals("FallbackResult[reason=DEADLINE]", result.toString());
    }
}
