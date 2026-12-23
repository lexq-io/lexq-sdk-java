package io.lexq.sdk;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;

/**
 * A server on localhost whose open connections a test can lose, and which can stop taking new ones. It speaks
 * TLS and, as LexQ does, HTTP/2 with every client that asks for it, unless the test wants HTTP/1.1 only.
 */
final class FakeNetwork implements AutoCloseable {
    /** How many requests it takes at once on an HTTP/2 connection. */
    static final int AT_ONCE = 120;
    /** Facts that get no answer. */
    static final Map<String, Object> UNANSWERED = Map.of("unanswered", true);
    /** Facts that get a {@code 400}. */
    static final Map<String, Object> REFUSED = Map.of("refused", true);
    /** Facts that get the headers of a {@code 200} whose body is larger than the client reads. */
    static final Map<String, Object> TOO_LARGE = Map.of("tooLarge", true);

    /** What the client gets for a request on a lost connection: nothing at all, or a reset. */
    enum Loss {
        SILENCE,
        RESET
    }

    /** The server's certificate, and the trust in it. */
    static final SSLContext TLS = tls();

    private interface Answer {
        void write() throws IOException;
    }

    private static final String DECISION = "{\"result\":\"SUCCESS\",\"data\":" + FakeLexq.DECISION_DATA + "}";
    private static final String ERROR = "{\"result\":\"ERROR\",\"errorCode\":\"P-015\",\"message\":\"A fact is missing\"}";
    private static final Pattern LENGTH = Pattern.compile("(?i)\r\ncontent-length: *(\\d+)");
    // The types and flags of HTTP/2 frames (RFC 9113, section 6).
    private static final int DATA = 0;
    private static final int HEADERS = 1;
    private static final int RST_STREAM = 3;
    private static final int SETTINGS = 4;
    private static final int END_STREAM = 1;
    private static final int ACK = 1;
    private static final int END_HEADERS = 4;
    /** {@code SETTINGS_MAX_CONCURRENT_STREAMS}: {@link #AT_ONCE}. */
    private static final byte[] TAKES_AT_ONCE = {0, 3, 0, 0, 0, AT_ONCE};
    /** {@code :status: 200} and {@code :status: 400}, entries 8 and 12 of the static table in RFC 7541. */
    private static final byte[] STATUS_200 = {(byte) 0x88};
    private static final byte[] STATUS_400 = {(byte) 0x8c};
    /** {@code :status: 200} with {@code content-length: 16777217}, whose name is entry 28. */
    private static final byte[] TOO_LARGE_200 = {(byte) 0x88, 0x0f, 0x0d, 8, '1', '6', '7', '7', '7', '2', '1', '7'};

    /** How many connections clients have opened. */
    final AtomicInteger opened = new AtomicInteger();
    /** How many requests have arrived with their whole body. */
    final AtomicInteger asked = new AtomicInteger();
    /** One permit for each HTTP/2 request that a client has reset. */
    final Semaphore resets = new Semaphore(0);
    /** One permit for each connection that a client has closed before it was open. */
    final Semaphore givenUp = new Semaphore(0);
    /** How long a new connection takes to open, or a negative number when it never does. */
    volatile long opensAfterMillis;
    /** Whether a connection that opens from now on brings a {@code 400} for every request. */
    volatile boolean newOnesBringErrors;
    private final boolean http2;
    private final AtomicInteger unanswered = new AtomicInteger();
    private final List<Answer> waiting = new ArrayList<>();
    private int awaited;
    private final ServerSocket listener = new ServerSocket(0, 1000, InetAddress.getLoopbackAddress());
    private final ExecutorService threads = Executors.newCachedThreadPool();
    private final Set<Socket> open = ConcurrentHashMap.newKeySet();
    private final Map<Socket, Loss> lost = new ConcurrentHashMap<>();

    FakeNetwork(boolean http2) throws IOException {
        this.http2 = http2;
        threads.execute(() -> {
            while (true) {
                try {
                    Socket socket = listener.accept();
                    opened.incrementAndGet();
                    open.add(socket);
                    threads.execute(() -> serve(socket));
                } catch (IOException e) {
                    // The test is over, or it wants no new connections.
                    return;
                }
            }
        });
    }

    String baseUrl() {
        return "https://localhost:" + listener.getLocalPort();
    }

    /** A client that is built while the JVM trusts this server, which it does not do before or afterwards. */
    LexqClient client(UnaryOperator<LexqClient.Builder> options) throws Exception {
        SSLContext before = SSLContext.getDefault();
        SSLContext.setDefault(TLS);
        try {
            return options.apply(LexqClient.builder(FakeLexq.API_KEY).baseUrl(baseUrl())).build();
        } finally {
            SSLContext.setDefault(before);
        }
    }

    /** Loses every connection that is open now. */
    void lose(Loss loss) {
        open.forEach(socket -> lost.put(socket, loss));
    }

    /** Loses one of the connections that are open now. */
    void loseOne(Loss loss) {
        lost.put(open.iterator().next(), loss);
    }

    /** Refuses every new connection from now on, and keeps the open ones. */
    void refuseConnections() throws IOException {
        listener.close();
    }

    /** Holds back the next answers until this many requests wait for one. */
    synchronized void answerOnceAllWait(int requests) {
        awaited = requests;
    }

    /** Waits until this many requests with {@link #UNANSWERED} have arrived. */
    void awaitUnanswered(int requests) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (unanswered.get() < requests) {
            if (System.nanoTime() > until) {
                throw new AssertionError(unanswered.get() + " requests have arrived, not " + requests);
            }
            Thread.sleep(5);
        }
    }

    @Override
    public void close() throws IOException {
        listener.close();
        for (Socket socket : open) {
            socket.close();
        }
        threads.shutdownNow();
    }

    private void serve(Socket socket) {
        try (socket) {
            socket.setTcpNoDelay(true);
            if (opensAfterMillis < 0) {
                try {
                    socket.getInputStream().transferTo(OutputStream.nullOutputStream());
                } finally {
                    givenUp.release();
                }
                return;
            }
            Thread.sleep(opensAfterMillis);
            boolean bringsErrors = newOnesBringErrors;
            SSLSocket tls = (SSLSocket) TLS.getSocketFactory().createSocket(socket, null, true);
            SSLParameters parameters = tls.getSSLParameters();
            parameters.setApplicationProtocols(http2 ? new String[] {"h2", "http/1.1"} : new String[] {"http/1.1"});
            tls.setSSLParameters(parameters);
            tls.startHandshake();
            DataInputStream in = new DataInputStream(new BufferedInputStream(tls.getInputStream()));
            if (tls.getApplicationProtocol().equals("h2")) {
                serveHttp2(socket, in, tls.getOutputStream(), bringsErrors);
            } else {
                serveHttp11(socket, in, tls.getOutputStream(), bringsErrors);
            }
        } catch (IOException | InterruptedException e) {
            // The client or the test closed the connection.
        } finally {
            open.remove(socket);
        }
    }

    private void serveHttp11(Socket socket, DataInputStream in, OutputStream out, boolean bringsErrors)
            throws IOException {
        while (true) {
            StringBuilder request = new StringBuilder();
            while (request.indexOf("\r\n\r\n") < 0) {
                request.append((char) in.readUnsignedByte());
            }
            Matcher length = LENGTH.matcher(request);
            String body = new String(in.readNBytes(length.find() ? Integer.parseInt(length.group(1)) : 0),
                    StandardCharsets.UTF_8);
            if (isLost(socket, in)) {
                return;
            }
            boolean refused = bringsErrors || body.contains("refused");
            answer(body, () -> {
                String text = refused ? ERROR : DECISION;
                out.write(("HTTP/1.1 " + (refused ? "400 Bad Request" : "200 OK") + "\r\nContent-Length: "
                        + text.length() + "\r\n\r\n" + text).getBytes(StandardCharsets.US_ASCII));
            });
        }
    }

    private void serveHttp2(Socket socket, DataInputStream in, OutputStream out, boolean bringsErrors)
            throws IOException {
        write(out, SETTINGS, 0, 0, TAKES_AT_ONCE);
        in.readNBytes("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".length());
        Map<Integer, String> bodies = new HashMap<>();
        while (true) {
            int length = in.readUnsignedByte() << 16 | in.readUnsignedShort();
            int type = in.readUnsignedByte();
            int flags = in.readUnsignedByte();
            int stream = in.readInt();
            byte[] payload = in.readNBytes(length);
            if (isLost(socket, in)) {
                return;
            }
            if (type == SETTINGS && (flags & ACK) == 0) {
                write(out, SETTINGS, ACK, 0, new byte[0]);
            } else if (type == RST_STREAM) {
                resets.release();
            } else if (type == DATA) {
                bodies.merge(stream, new String(payload, StandardCharsets.UTF_8), String::concat);
                if ((flags & END_STREAM) != 0) {
                    String body = bodies.remove(stream);
                    answer(body, () -> {
                        if (body.contains("tooLarge")) {
                            write(out, HEADERS, END_HEADERS, stream, TOO_LARGE_200);
                            return;
                        }
                        boolean refused = bringsErrors || body.contains("refused");
                        write(out, HEADERS, END_HEADERS, stream, refused ? STATUS_400 : STATUS_200);
                        write(out, DATA, END_STREAM, stream,
                                (refused ? ERROR : DECISION).getBytes(StandardCharsets.US_ASCII));
                    });
                }
            }
        }
    }

    private void answer(String body, Answer answer) throws IOException {
        asked.incrementAndGet();
        if (body.contains("unanswered")) {
            unanswered.incrementAndGet();
            return;
        }
        List<Answer> ready;
        synchronized (this) {
            waiting.add(answer);
            if (waiting.size() < awaited) {
                return;
            }
            awaited = 0;
            ready = List.copyOf(waiting);
            waiting.clear();
        }
        for (Answer each : ready) {
            each.write();
        }
    }

    private static void write(OutputStream out, int type, int flags, int stream, byte[] payload) throws IOException {
        byte[] frame = ByteBuffer.allocate(9 + payload.length).putShort((short) (payload.length >> 8))
                .put((byte) payload.length).put((byte) type).put((byte) flags).putInt(stream).put(payload).array();
        synchronized (out) {
            out.write(frame);
        }
    }

    /** Whether the connection is lost. A silent one is read to its end, and one with a reset is closed. */
    private boolean isLost(Socket socket, DataInputStream in) throws IOException {
        Loss loss = lost.get(socket);
        if (loss == Loss.SILENCE) {
            in.transferTo(OutputStream.nullOutputStream());
        } else if (loss == Loss.RESET) {
            // With no time to linger, closing the socket sends a reset.
            socket.setSoLinger(true, 0);
        }
        return loss != null;
    }

    /** The JDK's keytool makes the certificate, so the repository holds no private key. */
    private static SSLContext tls() {
        char[] password = "changeit".toCharArray();
        try {
            Path folder = Files.createTempDirectory("lexq-sdk-java");
            Path file = folder.resolve("localhost.p12");
            Process keytool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                    "-genkeypair", "-alias", "localhost", "-keyalg", "EC", "-dname", "CN=localhost",
                    "-ext", "SAN=dns:localhost", "-storetype", "PKCS12", "-keystore", file.toString(),
                    "-storepass", new String(password)).redirectErrorStream(true).start();
            String output = new String(keytool.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (keytool.waitFor() != 0) {
                throw new IllegalStateException("keytool failed: " + output);
            }
            KeyStore store = KeyStore.getInstance(file.toFile(), password);
            Files.delete(file);
            Files.delete(folder);
            KeyManagerFactory identity = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            identity.init(store, password);
            TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trust.init(store);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(identity.getKeyManagers(), trust.getTrustManagers(), null);
            return context;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
