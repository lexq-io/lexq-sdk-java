package io.lexq.sdk;

import static org.junit.jupiter.api.Assertions.fail;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A server on 127.0.0.1 that answers the nth request with the nth responder, and every request after
 * the last responder with the last one. No test calls LexQ.
 */
final class FakeLexq implements AutoCloseable {
    static final String API_KEY = "lexq_test_key_0123456789";
    static final Function<LexqException, String> FALLBACK = error -> "fallback";

    /**
     * The two fields LexQ writes about the call on every decision, as JSON text to put after
     * {@code traceId}. The client does not take a decision without them.
     */
    static final String CALL_FIELDS = "\"executedAt\":\"2026-04-27T09:44:10.512384Z\",\"totalProcessingTimeMs\":3";
    static final String DECISION_DATA = "{\"traceId\":\"trace-1\"," + CALL_FIELDS
            + ",\"inputFacts\":{\"paymentAmount\":150000},\"inputContexts\":{},\"mutatedFacts\":{},"
            + "\"generatedVariables\":{},\"executionTraces\":[],\"decisionTraces\":[]}";

    /** A request as the server received it. */
    record Received(String method, String rawPath, Headers headers, byte[] body, long atNanos) {
        String header(String name) {
            return headers.getFirst(name);
        }

        String text() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    /** Answers one request. */
    @FunctionalInterface
    interface Responder {
        void respond(HttpExchange exchange, FakeLexq server) throws Exception;
    }

    final List<Received> received = new CopyOnWriteArrayList<>();
    /** What a responder that writes slowly saw, such as the IOException of a closed connection. */
    final List<Throwable> writeFailures = new CopyOnWriteArrayList<>();
    private final HttpServer server;
    private final ExecutorService threads = Executors.newCachedThreadPool();
    private final CountDownLatch closed = new CountDownLatch(1);
    private final Responder[] responders;

    private FakeLexq(Responder[] responders) throws IOException {
        this.responders = responders;
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(threads);
        server.createContext("/", exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            received.add(new Received(exchange.getRequestMethod(), exchange.getRequestURI().getRawPath(),
                    exchange.getRequestHeaders(), body, System.nanoTime()));
            Responder responder = this.responders[Math.min(received.size(), this.responders.length) - 1];
            try {
                responder.respond(exchange, this);
            } catch (Exception e) {
                writeFailures.add(e);
            } finally {
                exchange.close();
            }
        });
        server.start();
    }

    static FakeLexq start(Responder... responders) throws IOException {
        if (responders.length == 0) {
            throw new IllegalArgumentException("no responder");
        }
        return new FakeLexq(responders);
    }

    String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** A client of this server, with the API key {@link #API_KEY}. */
    LexqClient.Builder client() {
        return LexqClient.builder(API_KEY).baseUrl(baseUrl());
    }

    /** Waits until the server has received {@code count} requests. */
    void awaitRequests(int count) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (received.size() < count) {
            if (System.nanoTime() > until) {
                fail("the server received " + received.size() + " requests, not " + count);
            }
            Thread.sleep(5);
        }
    }

    /** Waits until the server is closed, for a responder that never answers. */
    void awaitClose() throws InterruptedException {
        closed.await();
    }

    @Override
    public void close() {
        closed.countDown();
        server.stop(0);
        threads.shutdownNow();
    }

    static <T> DecisionResult<T> decisionOf(ExecuteResult<T> result) {
        if (result instanceof FallbackResult<T> fallback) {
            fail("expected LexQ's decision, got the fallback: " + fallback.error().getMessage());
        }
        return (DecisionResult<T>) result;
    }

    static <T> LexqException errorOf(ExecuteResult<T> result) {
        if (result instanceof DecisionResult<T> decision) {
            fail("expected the fallback, got LexQ's decision " + decision.traceId());
        }
        return ((FallbackResult<T>) result).error();
    }

    /**
     * Sends the status and the headers now, before any body. On JDK 25, this server sends the headers
     * only once the body is flushed.
     */
    static void sendHeaders(HttpExchange exchange, int status, long length) throws IOException {
        exchange.sendResponseHeaders(status, length);
        exchange.getResponseBody().flush();
    }

    /** A port nothing listens on, for a connection that fails. */
    static int closedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 0, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }

    /**
     * Reads one request and answers it with {@code reply}, which need not be HTTP, for an answer this
     * server cannot send.
     */
    static void replyOnce(ServerSocket server, String reply) {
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

    static Responder decision() {
        return decision(DECISION_DATA);
    }

    /** A decision. {@code data} is JSON text, so a test can write numbers as it likes. */
    static Responder decision(String data) {
        return json(200, "{\"result\":\"SUCCESS\",\"data\":" + data + "}");
    }

    /** LexQ's error envelope. */
    static Responder error(int status, String errorCode) {
        return error(status, errorCode, Map.of());
    }

    static Responder error(int status, String errorCode, Map<String, String> headers) {
        return json(status, "{\"result\":\"ERROR\",\"errorCode\":\"" + errorCode
                + "\",\"message\":\"LexQ error message\"}", headers);
    }

    static Responder json(int status, String text) {
        return json(status, text, Map.of());
    }

    static Responder json(int status, String text, Map<String, String> headers) {
        return bytes(status, "application/json", text.getBytes(StandardCharsets.UTF_8), headers);
    }

    static Responder text(int status, String text) {
        return bytes(status, "text/html", text.getBytes(StandardCharsets.UTF_8), Map.of());
    }

    static Responder bytes(int status, String contentType, byte[] body, Map<String, String> headers) {
        return (exchange, server) -> {
            exchange.getResponseHeaders().set("Content-Type", contentType);
            headers.forEach(exchange.getResponseHeaders()::set);
            exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        };
    }

    /** Never answers. */
    static Responder hang() {
        return (exchange, server) -> server.awaitClose();
    }

    /** Closes the connection without answering. */
    static Responder drop() {
        return (exchange, server) -> {};
    }

    /** Answers with {@code responder} after {@code millis} milliseconds. */
    static Responder after(long millis, Responder responder) {
        return (exchange, server) -> {
            Thread.sleep(millis);
            responder.respond(exchange, server);
        };
    }

    /**
     * Sends a 200 with its headers at once and then a byte of body every {@code millis} milliseconds,
     * until the client closes the connection or the server closes. A write that fails is kept in
     * {@link #writeFailures}.
     */
    static Responder trickle(long millis) {
        return (exchange, server) -> {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            sendHeaders(exchange, 200, 0);
            OutputStream out = exchange.getResponseBody();
            try {
                while (!server.closed.await(millis, TimeUnit.MILLISECONDS)) {
                    out.write(' ');
                    out.flush();
                }
            } catch (IOException e) {
                server.writeFailures.add(e);
            }
        };
    }
}
