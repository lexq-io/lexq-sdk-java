package io.lexq.sdk;

import static io.lexq.sdk.FakeLexq.API_KEY;
import static io.lexq.sdk.FakeLexq.FALLBACK;
import static io.lexq.sdk.FakeLexq.decision;
import static io.lexq.sdk.FakeLexq.decisionOf;
import static io.lexq.sdk.FakeLexq.error;
import static io.lexq.sdk.FakeLexq.errorOf;
import static io.lexq.sdk.FakeLexq.hang;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** Sending a request, in spec/SPEC.md. */
class SendingTest {

    @Test
    void withoutABaseUrlTheClientCallsTheBaseUrlInValuesJson() {
        LexqClient client = LexqClient.builder(API_KEY).build();
        assertEquals(URI.create(Contract.BASE_URL + "/api/v1/execution/groups/group-1"), client.uri("group-1"));
    }

    @Test
    void theRequestIsAJsonPostToTheGroupWithTheKeyInXApiKeyAndNoAuthorization() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(decision())) {
            decisionOf(lexq.client().build().execute("group-1", Map.of("a", 1), FALLBACK));
            FakeLexq.Received request = lexq.received.get(0);
            assertEquals("POST", request.method());
            assertEquals("/api/v1/execution/groups/group-1", request.rawPath());
            assertEquals("application/json", request.header("Content-Type"));
            assertEquals("application/json", request.header("Accept"));
            assertEquals(API_KEY, request.header("x-api-key"));
            assertNull(request.header("Authorization"));
            assertEquals("{\"facts\":{\"a\":1}}", request.text());
        }
    }

    @Test
    void theGroupIdIsEncodedIntoOnePathSegment() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(decision())) {
            decisionOf(lexq.client().build().execute("a b/c?d#e%f+g€", Map.of(), FALLBACK));
            assertEquals("/api/v1/execution/groups/a%20b%2Fc%3Fd%23e%25f%2Bg%E2%82%AC", lexq.received.get(0).rawPath());
        }
    }

    @Test
    void aPathInTheBaseUrlIsKeptInFrontOfTheApiPath() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(decision())) {
            LexqClient client = LexqClient.builder(API_KEY).baseUrl(lexq.baseUrl() + "/proxy/lexq//").build();
            decisionOf(client.execute("group-1", Map.of(), FALLBACK));
            assertEquals("/proxy/lexq/api/v1/execution/groups/group-1", lexq.received.get(0).rawPath());
        }
    }

    @Test
    void theBodyHoldsOnlyFactsAndContextsAndLeavesOutContextsWhenTheCallHasNone() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(decision())) {
            LexqClient client = lexq.client().build();
            decisionOf(client.execute("group-1",
                    ExecuteRequest.builder(Map.of("a", 1)).contexts(Map.of("channel", "web")).build(), FALLBACK));
            decisionOf(client.execute("group-1", Map.of("a", 1), FALLBACK));
            assertEquals("{\"facts\":{\"a\":1},\"contexts\":{\"channel\":\"web\"}}", lexq.received.get(0).text());
            assertEquals("{\"facts\":{\"a\":1}}", lexq.received.get(1).text());
        }
    }

    @Test
    void nullIsSentAsNullAtEveryLevelAndKeepsItsKey() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(decision())) {
            Map<String, Object> inner = new LinkedHashMap<>();
            inner.put("b", null);
            Map<String, Object> facts = new LinkedHashMap<>();
            facts.put("a", null);
            facts.put("inner", inner);
            facts.put("list", Arrays.asList(1, null));
            Map<String, Object> contexts = new LinkedHashMap<>();
            contexts.put("c", null);
            decisionOf(lexq.client().build().execute("group-1",
                    ExecuteRequest.builder(facts).contexts(contexts).build(), FALLBACK));
            assertEquals("{\"facts\":{\"a\":null,\"inner\":{\"b\":null},\"list\":[1,null]},\"contexts\":{\"c\":null}}",
                    lexq.received.get(0).text());
        }
    }

    @Test
    void anUnpairedSurrogateInAPropertyNameGoesOutAsAnEscapeAtEveryLevel() throws Exception {
        String high = String.valueOf((char) 0xd800);
        String low = String.valueOf((char) 0xdc00);
        try (FakeLexq lexq = FakeLexq.start(error(400, "C-005"))) {
            Map<String, Object> facts = new LinkedHashMap<>();
            facts.put(high + "t", 0);
            facts.put("outer", Map.of("k" + high, 1));
            facts.put("list", List.of(Map.of(low + "k", 2)));
            Map<String, Object> contexts = new LinkedHashMap<>();
            contexts.put(low + "c", "v");
            contexts.put("n", Map.of("x" + high, true));
            // LexQ refuses such a property name, and the client sends it anyway.
            LexqException refused = errorOf(lexq.client().build().execute("group-1",
                    ExecuteRequest.builder(facts).contexts(contexts).build(), FALLBACK));
            assertEquals("{\"facts\":{\"\\ud800t\":0,\"outer\":{\"k\\ud800\":1},\"list\":[{\"\\udc00k\":2}]},"
                    + "\"contexts\":{\"\\udc00c\":\"v\",\"n\":{\"x\\ud800\":true}}}", lexq.received.get(0).text());
            assertEquals(Reason.RESPONSE, refused.reason());
            assertEquals("C-005", refused.errorCode().orElseThrow());
        }
    }

    @Test
    void anUnpairedSurrogateInAValueGoesOutAsAnEscapeAndComesBackAsItWasSent() throws Exception {
        String high = String.valueOf((char) 0xd800);
        String low = String.valueOf((char) 0xdc00);
        // LexQ writes the escapes in upper case.
        String data = "{\"traceId\":\"trace-1\"," + FakeLexq.CALL_FIELDS
                + ",\"inputFacts\":{\"outer\":{\"v\":\"a\\uD800b\"},\"list\":[\"\\uDC00\"]},"
                + "\"inputContexts\":{\"c\":\"\\uD800\",\"n\":{\"v\":\"x\\uDC00\"}},"
                + "\"mutatedFacts\":{},\"generatedVariables\":{},\"executionTraces\":[],\"decisionTraces\":[]}";
        try (FakeLexq lexq = FakeLexq.start(decision(data))) {
            Map<String, Object> facts = new LinkedHashMap<>();
            facts.put("outer", Map.of("v", "a" + high + "b"));
            facts.put("list", List.of(low));
            Map<String, Object> contexts = new LinkedHashMap<>();
            contexts.put("c", high);
            contexts.put("n", Map.of("v", "x" + low));
            DecisionResult<String> decision = decisionOf(lexq.client().build().execute("group-1",
                    ExecuteRequest.builder(facts).contexts(contexts).build(), FALLBACK));
            assertEquals("{\"facts\":{\"outer\":{\"v\":\"a\\ud800b\"},\"list\":[\"\\udc00\"]},"
                    + "\"contexts\":{\"c\":\"\\ud800\",\"n\":{\"v\":\"x\\udc00\"}}}", lexq.received.get(0).text());
            assertEquals(facts, decision.inputFacts());
            assertEquals(contexts, decision.inputContexts());
        }
    }

    @Test
    void trafficKeyStaysWhereTheCallerPutIt() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(decision())) {
            LexqClient client = lexq.client().build();
            decisionOf(client.execute("group-1",
                    ExecuteRequest.builder(Map.of()).contexts(Map.of("trafficKey", "k")).build(), FALLBACK));
            decisionOf(client.execute("group-1", Map.of("trafficKey", "k"), FALLBACK));
            assertEquals("{\"facts\":{},\"contexts\":{\"trafficKey\":\"k\"}}", lexq.received.get(0).text());
            assertEquals("{\"facts\":{\"trafficKey\":\"k\"}}", lexq.received.get(1).text());
        }
    }

    @Test
    void aGroupIdThatAUrlCannotCarryIsAProgrammingErrorAndSendsNothing() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(decision())) {
            LexqClient client = lexq.client().build();
            for (String groupId : List.of("", ".", "..", "a\uD800", "\uDC00b")) {
                assertThrows(IllegalArgumentException.class, () -> client.execute(groupId, Map.of(), FALLBACK), groupId);
                assertThrows(IllegalArgumentException.class, () -> client.executeAsync(groupId, Map.of(), FALLBACK),
                        groupId);
            }
            assertThrows(NullPointerException.class, () -> client.execute(null, Map.of(), FALLBACK));
            assertEquals(0, lexq.received.size());
            // A surrogate pair is a character, and "..." is an ordinary ID.
            decisionOf(client.execute("\uD83D\uDE00", Map.of(), FALLBACK));
            decisionOf(client.execute("...", Map.of(), FALLBACK));
            assertEquals("/api/v1/execution/groups/%F0%9F%98%80", lexq.received.get(0).rawPath());
            assertEquals("/api/v1/execution/groups/...", lexq.received.get(1).rawPath());
        }
    }

    @Test
    void plainHttpIsAcceptedOnlyForLocalhostAnd127001AndTheIpv6Loopback() {
        for (String url : List.of("http://localhost", "http://LOCALHOST:8080", "http://127.0.0.1:1/x", "http://[::1]",
                "https://api.lexq.io", "HTTPS://example.com:8443/base/")) {
            assertDoesNotThrow(() -> LexqClient.builder(API_KEY).baseUrl(url).build(), url);
        }
        for (String url : List.of("http://example.com", "http://127.0.0.2", "http://[::2]", "http://localhost.example.com",
                "ftp://localhost", "api.lexq.io", "/api", "https://", "mailto:a@b.c", "https://exa mple.com",
                "https://user:secret@api.lexq.io", "https://api.lexq.io/?a=1", "https://api.lexq.io/#a",
                "https://api.lexq.io:65536")) {
            IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                    () -> LexqClient.builder(API_KEY).baseUrl(url), url);
            assertFalse(thrown.getMessage().contains("secret"), thrown.getMessage());
        }
        assertThrows(NullPointerException.class, () -> LexqClient.builder(API_KEY).baseUrl(null));
    }

    @Test
    void anApiKeyThatIsNotPrintableAsciiWithoutSpacesThrows() {
        for (String key : List.of("", "lexq key", "lexq\tkey", "lexq\nkey", "lexqé")) {
            IllegalArgumentException thrown =
                    assertThrows(IllegalArgumentException.class, () -> LexqClient.builder(key), key);
            assertEquals("apiKey must be a LexQ API key: printable ASCII with no spaces", thrown.getMessage());
        }
        assertThrows(NullPointerException.class, () -> LexqClient.builder(null));
    }

    @Test
    void theApiKeyNeverReachesAnErrorOrTheClientsText() throws Exception {
        try (FakeLexq lexq = FakeLexq.start(error(503, "P-999"), hang())) {
            LexqClient client = lexq.client().attemptTimeout(Duration.ofMillis(100)).build();
            List<LexqException> errors = new ArrayList<>();
            errors.add(errorOf(client.execute("group-1", ExecuteRequest.builder(Map.of()).retries(false).build(),
                    FALLBACK)));
            errors.add(errorOf(client.execute("group-1",
                    ExecuteRequest.builder(Map.of()).deadline(Duration.ofMillis(200)).build(), FALLBACK)));
            errors.add(errorOf(client.execute("group-1", Map.of("a", Double.NaN), FALLBACK)));
            LexqClient unreachable = LexqClient.builder(API_KEY).baseUrl("http://127.0.0.1:" + FakeLexq.closedPort())
                    .retries(false).build();
            errors.add(errorOf(unreachable.execute("group-1", Map.of(), FALLBACK)));
            for (LexqException error : errors) {
                for (Throwable thrown = error; thrown != null; thrown = thrown.getCause()) {
                    assertFalse(String.valueOf(thrown).contains(API_KEY), String.valueOf(thrown));
                }
                assertFalse(error.attempts().toString().contains(API_KEY));
            }
            assertFalse(client.toString().contains(API_KEY));
        }
    }

    @Test
    void anErrorNeverCarriesAFactValue() throws Exception {
        String secret = "4111-1111-1111-1111";
        try (FakeLexq lexq = FakeLexq.start(error(400, "P-015"))) {
            LexqClient client = lexq.client().build();
            Map<String, Object> facts = new LinkedHashMap<>();
            facts.put("card", secret);
            facts.put("amount", new BigDecimal("150000"));
            LexqException answered = errorOf(client.execute("group-1", facts, FALLBACK));
            facts.put("bad", Double.NaN);
            LexqException refused = errorOf(client.execute("group-1", facts, FALLBACK));
            assertEquals(Reason.INVALID_INPUT, refused.reason());
            for (LexqException error : List.of(answered, refused)) {
                for (Throwable thrown = error; thrown != null; thrown = thrown.getCause()) {
                    assertFalse(String.valueOf(thrown).contains(secret), String.valueOf(thrown));
                    assertFalse(String.valueOf(thrown).contains("150000"), String.valueOf(thrown));
                }
            }
        }
    }

    @Test
    void anErrorNeverCarriesARawReply() throws Exception {
        String marker = "reply-marker-5d1c";
        List<LexqException> errors = new ArrayList<>();
        // What comes back is not HTTP, so the call ends with CONNECTION. The JDK's HTTP client quotes
        // a status line that is not HTTP in the message of the exception it throws.
        try (ServerSocket notHttp = new ServerSocket(0, 0, InetAddress.getLoopbackAddress())) {
            Thread replying = new Thread(() -> replyOnce(notHttp, "NOT HTTP " + marker + "\r\n\r\n"));
            replying.setDaemon(true);
            replying.start();
            LexqClient client = LexqClient.builder(API_KEY).baseUrl("http://127.0.0.1:" + notHttp.getLocalPort())
                    .retries(false).build();
            errors.add(errorOf(client.execute("group-1", Map.of(), FALLBACK)));
        }
        // What comes back is HTTP but not JSON, so the call ends with RESPONSE.
        try (FakeLexq lexq = FakeLexq.start(FakeLexq.text(502, "<html>" + marker + "</html>"))) {
            errors.add(errorOf(lexq.client().retries(false).build().execute("group-1", Map.of(), FALLBACK)));
        }
        assertEquals(Reason.CONNECTION, errors.get(0).reason());
        assertEquals(Reason.RESPONSE, errors.get(1).reason());
        for (LexqException error : errors) {
            // What a logger writes for the error: its stack trace, with every cause.
            StringWriter logged = new StringWriter();
            error.printStackTrace(new PrintWriter(logged));
            assertFalse(logged.toString().contains(marker), logged.toString());
        }
    }

    /** Reads one request and answers it with {@code reply}, which need not be HTTP. */
    private static void replyOnce(ServerSocket server, String reply) {
        try (Socket socket = server.accept()) {
            socket.setSoTimeout(5000);
            InputStream in = socket.getInputStream();
            StringBuilder head = new StringBuilder();
            int read;
            while (head.indexOf("\r\n\r\n") < 0 && (read = in.read()) >= 0) {
                head.append((char) read);
            }
            Matcher length = Pattern.compile("(?i)\r\ncontent-length: *(\\d+)").matcher(head);
            in.readNBytes(length.find() ? Integer.parseInt(length.group(1)) : 0);
            socket.getOutputStream().write(reply.getBytes(StandardCharsets.US_ASCII));
            socket.shutdownOutput();
            // Waits for the client to close its end, so the reply is read before the connection ends.
            in.readAllBytes();
        } catch (IOException e) {
            // The client closed the connection, or did not within the timeout.
        }
    }

    @Test
    void theClientRefusesToStartOnAndroid() {
        String vm = System.getProperty("java.vm.name");
        try {
            System.setProperty("java.vm.name", "Dalvik");
            IllegalStateException thrown =
                    assertThrows(IllegalStateException.class, () -> LexqClient.builder(API_KEY).build());
            assertTrue(thrown.getMessage().contains("Android"), thrown.getMessage());
        } finally {
            System.setProperty("java.vm.name", vm);
        }
        assertDoesNotThrow(() -> LexqClient.builder(API_KEY).build());
    }
}
