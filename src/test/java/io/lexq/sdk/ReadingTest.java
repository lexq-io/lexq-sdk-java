package io.lexq.sdk;

import static io.lexq.sdk.FakeLexq.FALLBACK;
import static io.lexq.sdk.FakeLexq.decisionOf;
import static io.lexq.sdk.FakeLexq.errorOf;
import static io.lexq.sdk.FakeLexq.json;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import org.junit.jupiter.api.Test;

/** Reading a response, in spec/SPEC.md. */
class ReadingTest {

    /** The error of one call, with retries off, to a server that answers with {@code responder}. */
    private static LexqException errorFor(FakeLexq.Responder responder) throws Exception {
        try (FakeLexq lexq = FakeLexq.start(responder)) {
            return errorOf(lexq.client().retries(false).build().execute("group-1", Map.of(), FALLBACK));
        }
    }

    @Test
    void theBodyIsReadForEveryStatusAndTheCodeAndMessageArriveWithTheStatus() throws Exception {
        for (int status : List.of(400, 404, 409, 500, 503)) {
            LexqException error = errorFor(json(status,
                    "{\"result\":\"ERROR\",\"errorCode\":\"P-015\",\"message\":\"Required fact is missing\"}"));
            assertEquals(Reason.RESPONSE, error.reason());
            assertEquals(OptionalInt.of(status), error.status());
            assertEquals(Optional.of("P-015"), error.errorCode());
            assertEquals("LexQ answered " + status + " P-015: Required fact is missing", error.getMessage());
        }
    }

    @Test
    void aRedirectIsNeverFollowedAndKeepsItsStatusAndCode() throws Exception {
        for (int status : List.of(301, 302, 303, 307, 308)) {
            try (FakeLexq lexq = FakeLexq.start(json(status, "{\"result\":\"ERROR\",\"errorCode\":\"C-999\"}",
                    Map.of("Location", "/elsewhere")), FakeLexq.decision())) {
                LexqException error = errorOf(lexq.client().build().execute("group-1", Map.of(), FALLBACK));
                assertEquals(OptionalInt.of(status), error.status());
                assertEquals(Optional.of("C-999"), error.errorCode());
                assertEquals("LexQ answered " + status + " C-999, a redirect, which the client does not follow",
                        error.getMessage());
                assertEquals(1, lexq.received.size());
            }
        }
    }

    @Test
    void aBodyThatIsNotJsonIsAFailureThatKeepsItsStatus() throws Exception {
        LexqException error = errorFor(FakeLexq.text(502, "<html>Bad Gateway</html>"));
        assertEquals(Reason.RESPONSE, error.reason());
        assertEquals(OptionalInt.of(502), error.status());
        assertEquals(Optional.empty(), error.errorCode());
        assertEquals("LexQ answered 502 with a body that is not JSON", error.getMessage());
        assertEquals("LexQ answered 200 with JSON that is not an object",
                errorFor(json(200, "[{\"result\":\"SUCCESS\"}]")).getMessage());
    }

    @Test
    void lexqsMessageStaysOnOneLineAndWithinTheLimit() throws Exception {
        String message = "\u3000 first\r\nsecond\u2028third\u202Efourth\u0000\uD800fifth \u00A0";
        assertEquals("LexQ answered 400 P-001: first second third fourth fifth",
                errorFor(FakeLexq.json(400, envelope("P-001", message))).getMessage());

        String exact = "m".repeat(Contract.MAX_MESSAGE_LENGTH);
        assertEquals("LexQ answered 400 P-001: " + exact, errorFor(json(400, envelope("P-001", exact))).getMessage());
        assertEquals("LexQ answered 400 P-001: " + exact + "...",
                errorFor(json(400, envelope("P-001", exact + "m"))).getMessage());
        // A cut never splits a surrogate pair.
        String pair = "m".repeat(Contract.MAX_MESSAGE_LENGTH - 1) + "\uD83D\uDE00";
        assertEquals("LexQ answered 400 P-001: " + "m".repeat(Contract.MAX_MESSAGE_LENGTH - 1) + "...",
                errorFor(json(400, envelope("P-001", pair))).getMessage());
        // A message that is all spaces and line breaks adds nothing.
        assertEquals("LexQ answered 400 P-001", errorFor(json(400, envelope("P-001", " \n "))).getMessage());
    }

    @Test
    void anErrorCodeOfTheWrongFormIsNotKept() throws Exception {
        String longest = "C".repeat(Contract.MAX_ERROR_CODE_LENGTH);
        assertEquals(Optional.of(longest), errorFor(json(400, envelope(longest, "m"))).errorCode());
        for (String code : List.of(longest + "C", "", "P-0\n15", "P 015", "P-015é")) {
            LexqException error = errorFor(json(400, envelope(code, "m")));
            assertEquals(Optional.empty(), error.errorCode(), code);
            assertEquals("LexQ answered 400: m", error.getMessage());
        }
        assertEquals(Optional.empty(),
                errorFor(json(400, "{\"result\":\"ERROR\",\"errorCode\":15,\"message\":\"m\"}")).errorCode());
    }

    @Test
    void theCodeIsReadFromErrorCodeNotCode() throws Exception {
        LexqException error = errorFor(json(400, "{\"result\":\"ERROR\",\"code\":\"P-015\",\"message\":\"m\"}"));
        assertEquals(Optional.empty(), error.errorCode());
    }

    @Test
    void onlyA2xxWithResultSuccessCarriesADecision() throws Exception {
        String data = FakeLexq.DECISION_DATA;
        assertEquals("LexQ answered 500 with result SUCCESS, which only a 2xx status can carry",
                errorFor(json(500, "{\"result\":\"SUCCESS\",\"data\":" + data + "}")).getMessage());
        assertEquals("LexQ answered 200 without result SUCCESS",
                errorFor(json(200, "{\"data\":" + data + "}")).getMessage());
        assertEquals("LexQ answered 200 P-001 without result SUCCESS: m",
                errorFor(json(200, "{\"result\":\"ERROR\",\"errorCode\":\"P-001\",\"message\":\"m\",\"data\":"
                        + data + "}")).getMessage());
        assertEquals("LexQ answered 200 without result SUCCESS",
                errorFor(json(200, "{\"result\":\"success\",\"data\":" + data + "}")).getMessage());
        assertEquals("LexQ answered 200 with result SUCCESS but no data",
                errorFor(json(200, "{\"result\":\"SUCCESS\"}")).getMessage());
        assertEquals("LexQ answered 200 with result SUCCESS but no data",
                errorFor(json(200, "{\"result\":\"SUCCESS\",\"data\":[]}")).getMessage());
        assertEquals(OptionalInt.of(201), errorFor(json(201, "{\"result\":\"ERROR\"}")).status());
    }

    @Test
    void aBodyAsLargeAsTheLimitIsReadAndALargerOneIsAFailureThatKeepsItsStatus() throws Exception {
        String envelope = envelope("P-001", "m");
        byte[] exact = padded(envelope, Contract.MAX_RESPONSE_BYTES);
        assertEquals(Optional.of("P-001"),
                errorFor(FakeLexq.bytes(400, "application/json", exact, Map.of())).errorCode());

        String decision = "{\"result\":\"SUCCESS\",\"data\":" + FakeLexq.DECISION_DATA + "}";
        try (FakeLexq lexq = FakeLexq.start(
                FakeLexq.bytes(200, "application/json", padded(decision, Contract.MAX_RESPONSE_BYTES), Map.of()))) {
            decisionOf(lexq.client().build().execute("group-1", Map.of(), FALLBACK));
        }

        LexqException error = errorFor(chunked(200, padded(decision, Contract.MAX_RESPONSE_BYTES + 1)));
        assertEquals(Reason.RESPONSE, error.reason());
        assertEquals(OptionalInt.of(200), error.status());
        assertEquals(Optional.empty(), error.errorCode());
        assertEquals("LexQ answered 200 with a body larger than " + Contract.MAX_RESPONSE_BYTES + " bytes",
                error.getMessage());
    }

    @Test
    void aBodyDeclaredLargerThanTheLimitIsNotRead() throws Exception {
        // The server declares the length and then sends nothing, so reading the body would wait
        // until the attempt timed out.
        FakeLexq.Responder declared = (exchange, server) -> {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            FakeLexq.sendHeaders(exchange, 503, Contract.MAX_RESPONSE_BYTES + 1L);
            server.awaitClose();
        };
        try (FakeLexq lexq = FakeLexq.start(declared)) {
            LexqClient client = lexq.client().retries(false).build();
            long started = System.nanoTime();
            LexqException error = errorOf(client.execute("group-1",
                    ExecuteRequest.builder(Map.of()).deadline(Duration.ofSeconds(5)).build(), FALLBACK));
            long elapsedMillis = (System.nanoTime() - started) / 1_000_000;
            assertEquals(Reason.RESPONSE, error.reason());
            assertEquals(OptionalInt.of(503), error.status());
            assertEquals("LexQ answered 503 with a body larger than " + Contract.MAX_RESPONSE_BYTES + " bytes",
                    error.getMessage());
            assertTrue(elapsedMillis < 2_000, "ended after " + elapsedMillis + " ms");
        }
    }

    static String envelope(String errorCode, String message) {
        return "{\"result\":\"ERROR\",\"errorCode\":" + quoted(errorCode) + ",\"message\":" + quoted(message) + "}";
    }

    /** The text as a JSON string, written by the client's own writer. */
    private static String quoted(String text) {
        String body = new String(JsonWriter.body(Map.of("s", text), null), StandardCharsets.UTF_8);
        return body.substring("{\"facts\":{\"s\":".length(), body.length() - 2);
    }

    /** The JSON text followed by spaces, to exactly {@code length} bytes. */
    private static byte[] padded(String json, int length) {
        byte[] text = json.getBytes(StandardCharsets.UTF_8);
        byte[] bytes = Arrays.copyOf(text, length);
        Arrays.fill(bytes, text.length, length, (byte) ' ');
        return bytes;
    }

    /** A body sent without a Content-Length, so the client finds its size only by reading it. */
    private static FakeLexq.Responder chunked(int status, byte[] body) {
        return (exchange, server) -> {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, 0);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            } catch (java.io.IOException e) {
                // The client stops reading past the limit and closes the connection.
            }
        };
    }
}
