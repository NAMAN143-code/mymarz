package com.mymarz.source;

import com.mymarz.core.FieldBinding;
import com.mymarz.core.MarzEvent;
import com.mymarz.core.MarzRegistry;
import com.mymarz.type.NumericRange;
import com.mymarz.type.TypeCoercer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** Responses that are too large, too slow or incomplete, from a server that writes each byte as told. */
@Timeout(60)
@ExtendWith(OutputCaptureExtension.class)
class HttpLimitsTest {

    /** Writes a response. It returns early, or fails, when the client has closed the connection. */
    private interface Answer {
        void write(OutputStream out) throws Exception;
    }

    static class Settings {
        volatile int narrow = 3;
        volatile int wide = 3;
    }

    private static final Duration LONG = Duration.ofSeconds(20);

    private final TypeCoercer coercer = new TypeCoercer();
    private final List<MarzEvent> events = new CopyOnWriteArrayList<>();
    private final MarzRegistry registry = new MarzRegistry(e -> events.add((MarzEvent) e), coercer);
    private final Settings bean = new Settings();
    /** The If-None-Match header of each request, or "none". */
    private final List<String> conditions = new CopyOnWriteArrayList<>();
    private final CountDownLatch testEnded = new CountDownLatch(1);
    private final AtomicReference<CountDownLatch> clientClosed = new AtomicReference<>(new CountDownLatch(1));
    private volatile Answer answer;
    private ServerSocket server;
    private String uri;

    @BeforeEach
    void startServer() throws IOException {
        server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        uri = "http://user-marker:pass-marker@127.0.0.1:" + server.getLocalPort() + "/config?token=query-marker";
        daemon(() -> {
            while (!server.isClosed()) {
                Socket socket = server.accept();
                daemon(() -> serve(socket));
            }
        });
    }

    @AfterEach
    void stopServer() throws IOException {
        testEnded.countDown();
        server.close();
    }

    private interface Task {
        void run() throws Exception;
    }

    private static void daemon(Task task) {
        Thread thread = new Thread(() -> {
            try {
                task.run();
            } catch (Exception connectionEnded) {
                // the client or the test has closed it
            }
        }, "test-server");
        thread.setDaemon(true);
        thread.start();
    }

    private void serve(Socket socket) throws Exception {
        try (socket) {
            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            String condition = "none";
            for (String line = in.readLine(); !line.isEmpty(); line = in.readLine()) {
                if (line.toLowerCase().startsWith("if-none-match:")) condition = line.substring(14).trim();
            }
            conditions.add(condition);
            CountDownLatch closed = clientClosed.get();
            daemon(() -> {
                try {
                    while (in.read() >= 0) { }
                } finally {
                    closed.countDown();
                }
            });
            answer.write(socket.getOutputStream());
            socket.getOutputStream().flush();
        }
    }

    private static byte[] head(String status, String... headers) {
        return ("HTTP/1.1 " + status + "\r\nConnection: close\r\n" + String.join("", List.of(headers).stream()
                .map(header -> header + "\r\n").toList()) + "\r\n").getBytes(StandardCharsets.US_ASCII);
    }

    private static Answer ok(String body, String etag) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        return out -> {
            out.write(head("200 OK", "Content-Length: " + bytes.length, "ETag: " + etag));
            out.write(bytes);
        };
    }

    private static Answer chunked(byte[] body) {
        return out -> {
            out.write(head("200 OK", "Transfer-Encoding: chunked"));
            for (byte b : body) out.write(new byte[] {'1', '\r', '\n', b, '\r', '\n'});
            out.write("0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
        };
    }

    /** Send valid content, and then nothing until the client gives up. */
    private Answer stalled(byte[] head, String start) {
        return out -> {
            out.write(head);
            out.write(start.getBytes(StandardCharsets.UTF_8));
            out.flush();
            testEnded.await();
        };
    }

    private HttpConfigSource open(int maxBytes, Duration timeout) {
        return new HttpConfigSource(uri, new ConfigFormatParser(), registry, 1,
                new HttpSourceOptions(maxBytes, false, false), timeout, Clock.systemUTC());
    }

    private void bind() throws Exception {
        for (String name : List.of("narrow", "wide")) {
            Field field = Settings.class.getDeclaredField(name);
            field.setAccessible(true);
            registry.register("limit", new FieldBinding(bean, "Settings", name, field,
                    new AtomicReference<>(field.get(bean)), int.class, "limit", uri, false, "", uri,
                    NumericRange.of("", name.equals("narrow") ? "10" : "", int.class, coercer)));
        }
    }

    private void awaitClosedByClient() throws InterruptedException {
        assertThat(clientClosed.get().await(10, TimeUnit.SECONDS)).as("the client closes the connection").isTrue();
    }

    @ParameterizedTest(name = "{0} byte(s) from the limit, chunked: {1}, at startup: {2}")
    @CsvSource({"-1,false,true", "0,false,true", "1,false,true", "-1,true,true", "0,true,true", "1,true,true",
            "-1,false,false", "0,false,false", "1,false,false", "-1,true,false", "0,true,false", "1,true,false"})
    @DisplayName("the limit counts bytes, not characters")
    void sizeLimit(int excess, boolean chunked, boolean atStartup) {
        String body = "name: äöü€😀\n";
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        assertThat(bytes.length).isGreaterThan(body.length() + 1);
        Answer limited = chunked ? chunked(bytes) : ok(body, "A");
        answer = atStartup ? limited : ok("a: 1", "A");

        HttpConfigSource source = open(bytes.length - excess, LONG);
        if (!atStartup) {
            answer = limited;
            source.poll();
        }

        if (excess <= 0) assertThat(source.getCachedState()).isEqualTo(Map.of("name", "äöü€😀"));
        else assertThat(source.getCachedState()).isEqualTo(atStartup ? Map.of() : Map.of("a", "1"));
        assertThat(source.getConsecutiveFailures()).isEqualTo(excess > 0 && !atStartup ? 1 : 0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ISO-8859-1", "UTF-8", "UTF-16"})
    @DisplayName("the text is decoded with the charset of the response")
    void charset(String charset) {
        byte[] body = "name: äöü\n".getBytes(Charset.forName(charset));
        answer = out -> {
            out.write(head("200 OK", "Content-Type: text/plain; charset=" + charset, "Content-Length: " + body.length));
            out.write(body);
        };
        assertThat(open(100, LONG).getCachedState()).isEqualTo(Map.of("name", "äöü"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"announced", "chunked", "neither"})
    @DisplayName("a response that is too large is closed without waiting for the rest, and its start is not used")
    void largeResponseIsAborted(String framing, CapturedOutput output) throws Exception {
        answer = ok("limit: 3\n", "A");
        HttpConfigSource source = open(64, LONG);
        bind();
        String start = "limit: 9\n" + "# padding\n".repeat(10);
        answer = switch (framing) {
            case "announced" -> stalled(head("200 OK", "Content-Length: 5000000000"), "limit: 9\n");
            case "chunked" -> stalled(head("200 OK", "Transfer-Encoding: chunked"),
                    Integer.toHexString(start.length()) + "\r\n" + start + "\r\n");
            default -> stalled(head("200 OK"), start);
        };
        clientClosed.set(new CountDownLatch(1));

        long begin = System.nanoTime();
        source.poll();

        assertThat(Duration.ofNanos(System.nanoTime() - begin)).isLessThan(LONG.dividedBy(2));
        awaitClosedByClient();
        assertThat(bean.wide).isEqualTo(3);
        assertThat(source.getLastEtag()).isEqualTo("A");
        assertThat(source.getConsecutiveFailures()).isEqualTo(1);
        assertThat(events).isEmpty();
        assertThat(output).contains("larger than 64 bytes (marz.http.max-response-bytes)").doesNotContain("-marker", "padding");
    }

    @ParameterizedTest(name = "{0}, at startup: {1}")
    @CsvSource({"no headers,true", "body stalls,true", "body trickles,true", "error body stalls,true",
            "no headers,false", "body stalls,false", "body trickles,false", "error body stalls,false"})
    @DisplayName("a response that does not end in time is closed, and the next one is used")
    void timeLimit(String kind, boolean atStartup) throws Exception {
        Answer slow = switch (kind) {
            case "no headers" -> stalled(new byte[0], "");
            case "body stalls" -> stalled(head("200 OK", "Content-Length: 20"), "limit: 9\n");
            case "body trickles" -> out -> {
                out.write(head("200 OK", "Content-Length: 1000"));
                while (!testEnded.await(20, TimeUnit.MILLISECONDS)) {
                    out.write('#');
                    out.flush();
                }
            };
            default -> stalled(head("500 Internal Server Error", "Content-Length: 20"), "error");
        };
        answer = atStartup ? slow : ok("limit: 3\n", "A");
        // Long enough for a normal response on a slow machine
        HttpConfigSource source = open(2_000, Duration.ofSeconds(2));
        bind();
        if (!atStartup) {
            answer = slow;
            clientClosed.set(new CountDownLatch(1));
            source.poll();
            assertThat(source.getConsecutiveFailures()).isEqualTo(1);
        }
        awaitClosedByClient();
        assertThat(bean.wide).isEqualTo(3);
        assertThat(source.getCachedState()).isEqualTo(atStartup ? Map.of() : Map.of("limit", "3"));

        answer = ok("limit: 5\n", "B");
        source.poll();
        assertThat(bean.wide).isEqualTo(5);
        assertThat(source.getConsecutiveFailures()).isZero();
    }

    @Test
    @DisplayName("a response that ends too early is not used")
    void prematureEnd() throws Exception {
        answer = ok("limit: 3\n", "A");
        HttpConfigSource source = open(100, LONG);
        bind();
        answer = out -> {
            out.write(head("200 OK", "Content-Length: 50"));
            out.write("limit: 9\n".getBytes(StandardCharsets.US_ASCII));
        };
        source.poll();
        assertThat(bean.wide).isEqualTo(3);
        assertThat(source.getConsecutiveFailures()).isEqualTo(1);
        assertThat(source.getLastEtag()).isEqualTo("A");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("the body of an error is limited too, and the status is what counts")
    void largeError(boolean announced, CapturedOutput output) throws Exception {
        answer = ok("limit: 3\n", "A");
        HttpConfigSource source = open(64, LONG);
        answer = stalled(head("503 Unavailable", announced ? "Content-Length: 1000000" : "X: y"), "body-marker ".repeat(20));
        clientClosed.set(new CountDownLatch(1));
        source.poll();
        awaitClosedByClient();
        assertThat(source.getConsecutiveFailures()).isEqualTo(1);
        assertThat(output).contains("HTTP 503 from").doesNotContain("-marker");
    }

    @Test
    @DisplayName("redirects are not followed")
    void redirect() {
        answer = out -> out.write(head("302 Found", "Location: http://127.0.0.1:" + server.getLocalPort() + "/other",
                "Content-Length: 0"));
        HttpConfigSource source = open(100, LONG);
        source.poll();
        assertThat(conditions).hasSize(2);
        assertThat(source.getConsecutiveFailures()).isEqualTo(1);
    }

    @Test
    @DisplayName("a rejected response keeps the ETag, the values and the pending retry")
    void recovery(CapturedOutput output) throws Exception {
        String padding = "# " + "x".repeat(100) + "\n";
        answer = ok("limit: 7\n", "A");
        HttpConfigSource source = open(64, LONG);
        bean.narrow = 7;
        bean.wide = 7;
        bind();

        answer = ok("limit: 9\n" + padding, "B");
        source.poll();
        answer = ok("limit: 8\n", "C");
        source.poll();
        assertThat(events).hasSize(2).noneMatch(MarzEvent::isFailure);
        answer = out -> out.write(head("304 Not Modified", "ETag: C", "Content-Length: 1000000"));
        source.poll();
        assertThat(conditions).containsExactly("none", "A", "A", "C");
        assertThat(source.getLastEtag()).isEqualTo("C");
        assertThat(source.getConsecutiveFailures()).isZero();
        assertThat(events).hasSize(2);

        // Only one field accepts 50, so it is retried. A rejected response in between does not change that.
        answer = ok("limit: 50\n", "D");
        source.poll();
        assertThat(List.of(bean.narrow, bean.wide)).containsExactly(8, 50);
        events.clear();
        List<String> rejected = new ArrayList<>(List.of("", "limit: [", "limit: 7\n" + padding));
        for (String document : rejected) {
            answer = ok(document, "E");
            source.poll();
            assertThat(List.of(bean.narrow, bean.wide)).containsExactly(8, 50);
            assertThat(source.getLastEtag()).isNull();
        }
        assertThat(source.getConsecutiveFailures()).isEqualTo(3);
        assertThat(events).isEmpty();
        assertThat(registry.getSettingSnapshots()).isEmpty();

        answer = ok("limit: 7\n", "F");
        source.poll();
        assertThat(List.of(bean.narrow, bean.wide)).containsExactly(7, 7);
        assertThat(events).hasSize(2).noneMatch(MarzEvent::isFailure);
        assertThat(source.getLastEtag()).isEqualTo("F");
        assertThat(registry.getSettingSnapshots()).hasSize(1);
        assertThat(output).doesNotContain("-marker");
    }

    @Test
    @DisplayName("stop() aborts a request, which is not a failure, and polling can start again")
    void stopDuringRequest() throws Exception {
        answer = ok("limit: 3\n", "A");
        HttpConfigSource source = open(100, LONG);
        bind();
        answer = stalled(head("200 OK", "Content-Length: 50"), "limit: 9\n");
        clientClosed.set(new CountDownLatch(1));
        source.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (conditions.size() < 2 && System.nanoTime() < deadline) Thread.sleep(10);
        assertThat(conditions).hasSize(2);

        source.stop();
        awaitClosedByClient();
        assertThat(source.getConsecutiveFailures()).isZero();
        assertThat(bean.wide).isEqualTo(3);

        answer = ok("limit: 5\n", "B");
        source.start();
        try {
            while (bean.wide != 5 && System.nanoTime() < deadline) Thread.sleep(10);
            assertThat(bean.wide).isEqualTo(5);
        } finally {
            source.stop();
        }
    }

    @Test
    @DisplayName("an interrupted first load is reported to the caller")
    void interruptedAtStartup() {
        answer = ok("limit: 3\n", "A");
        Thread.currentThread().interrupt();
        HttpConfigSource source = open(100, LONG);
        assertThat(Thread.interrupted()).isTrue();
        assertThat(source.getCachedState()).isEmpty();
    }
}
