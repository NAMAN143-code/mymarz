package com.mymarz.source;

import com.mymarz.core.ConfigSource;
import com.mymarz.core.FieldBinding;
import com.mymarz.core.MarzEvent;
import com.mymarz.core.MarzRegistry;
import com.mymarz.core.ObservedSource;
import com.mymarz.core.SourceFailure;
import com.mymarz.core.SourceStatus;
import com.mymarz.core.SourceStrategyResolver.Strategy;
import com.mymarz.type.NumericRange;
import com.mymarz.type.TypeCoercer;
import com.sun.net.httpserver.HttpServer;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** What the status of a file or HTTP source says after each check. The clock moves only when a test moves it. */
@Timeout(60)
class SourceStatusTest {

    private static final Instant START = Instant.parse("2030-01-01T00:00:00Z");
    private static final int MISSING = 404;

    private static final class ManualClock extends Clock {
        private volatile Instant now = START;
        @Override public Instant instant() { return now; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
    }

    /** A value whose comparison with 5 can fail. */
    static class Level {
        public int value;
        private boolean fails;

        public Level() {}

        Level(int value, boolean fails) {
            this.value = value;
            this.fails = fails;
        }

        @Override
        public boolean equals(Object other) {
            if (fails && other instanceof Level level && level.value == 5) throw new IllegalStateException("synthetic");
            return other instanceof Level level && level.value == value;
        }

        @Override
        public int hashCode() { return value; }
    }

    static class Settings {
        volatile int narrow = 3;
        volatile int wide = 3;
        volatile int other = 1;
        volatile Level first = new Level(4, false);
        volatile Level second = new Level(4, true);
    }

    @TempDir Path dir;

    private final ManualClock clock = new ManualClock();
    private final TypeCoercer coercer = new TypeCoercer();
    private MarzRegistry registry = new MarzRegistry(e -> { }, coercer);
    private final Settings bean = new Settings();

    /** The answer of the server: a status, a body and the ETag, if any. */
    private volatile int httpStatus = 200;
    private volatile String body = "";
    private volatile String etag;
    private volatile long delayMs;
    private final List<Integer> answers = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private Path file;
    private String uri;
    private ConfigSource source;

    @BeforeEach
    void startServer() throws IOException {
        file = dir.resolve("a.yml");
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                Thread.sleep(delayMs);
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                boolean same = etag != null && etag.equals(exchange.getRequestHeaders().getFirst("If-None-Match"));
                int status = same ? 304 : httpStatus;
                answers.add(status);
                if (etag != null) exchange.getResponseHeaders().add("ETag", etag);
                exchange.sendResponseHeaders(status, status == 200 && bytes.length > 0 ? bytes.length : -1);
                if (status == 200 && bytes.length > 0) exchange.getResponseBody().write(bytes);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
    }

    @AfterEach
    void stop() {
        if (source != null) source.stop();
        server.stop(0);
    }

    private void open(String kind) {
        if (kind.equals("file")) {
            uri = "file://" + file;
            source = new FileConfigSource(uri, new ConfigFormatParser(), registry, Strategy.DEGRADED_POLL, clock);
        } else {
            uri = "http://127.0.0.1:" + server.getAddress().getPort() + "/a.yml";
            source = new HttpConfigSource(uri, new ConfigFormatParser(), registry, 1,
                    new HttpSourceOptions(200, false, false), Duration.ofMillis(500), clock);
        }
    }

    private void bind() throws Exception {
        bind("narrow", "limit", "10");
        bind("wide", "limit", "");
        bind("other", "other", "");
    }

    private void bind(String name, String key, String max) throws Exception {
        Field field = Settings.class.getDeclaredField(name);
        field.setAccessible(true);
        registry.register(key, new FieldBinding(bean, "Settings", name, field, new AtomicReference<>(field.get(bean)),
                field.getType(), key, uri, false, "", uri, NumericRange.of("", max, field.getType(), coercer)));
    }

    /** Change the document of both kinds of source. A null means that there is none. */
    private void document(String content) throws IOException {
        if (content == null) {
            httpStatus = MISSING;
            Files.deleteIfExists(file);
        } else {
            httpStatus = 200;
            body = content;
            Files.writeString(file, content);
        }
    }

    /** One minute later, check the source once. */
    private SourceStatus check() {
        clock.now = clock.now.plusSeconds(60);
        if (source instanceof FileConfigSource f) f.safetyNetPoll();
        else ((HttpConfigSource) source).poll();
        return status();
    }

    private SourceStatus status() {
        return ((ObservedSource) source).status();
    }

    private static Instant minute(int minutes) {
        return START.plusSeconds(60L * minutes);
    }

    private static void assertTimes(SourceStatus status, Instant check, Instant success, Instant change) {
        assertThat(status.lastCheck()).as("last check").isEqualTo(check);
        assertThat(status.lastSuccess()).as("last success").isEqualTo(success);
        assertThat(status.lastChange()).as("last change").isEqualTo(change);
    }

    @ParameterizedTest(name = "{0}: {1}")
    @CsvSource(nullValues = "none", value = {
            "file, none, NOT_FOUND", "file, '', none", "file, '# nothing', none", "file, '[', INVALID", "file, 'limit: 4', none",
            "http, none, HTTP_STATUS", "http, '', none", "http, '{}', none", "http, '<html>', INVALID", "http, 'limit: 4', none"})
    @DisplayName("the load at startup is a check, but not a change")
    void startup(String kind, String document, SourceFailure failure) throws Exception {
        document(document);
        open(kind);
        SourceStatus status = status();
        assertTimes(status, START, failure == null ? START : null, null);
        assertThat(status.failure()).isEqualTo(failure);
        assertThat(status.isFailing()).isEqualTo(failure != null);
        assertThat(status.consecutiveFailures()).isEqualTo(failure == null ? 0 : 1);
        assertThat(status.timeSinceSuccess(minute(1))).isEqualTo(
                failure == null ? java.util.Optional.of(Duration.ofMinutes(1)) : java.util.Optional.empty());
        assertThat(status.totals().validChecks() + status.totals().failedChecks()).isEqualTo(1);
        assertThat(status.totals().applied()).isZero();
        if (source instanceof HttpConfigSource http) assertThat(http.getConsecutiveFailures()).as("polling").isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"file", "http"})
    @DisplayName("failures leave the last success and change, an unchanged document ends them, and a change is a change")
    void lifecycle(String kind) throws Exception {
        document("limit: 4\nother: 1\n");
        open(kind);
        bind();

        document(null);
        for (int i = 1; i <= 4; i++) {
            SourceStatus failing = check();
            assertTimes(failing, minute(i), START, null);
            assertThat(failing.consecutiveFailures()).isEqualTo(i);
            assertThat(failing.timeSinceSuccess(clock.now)).contains(Duration.ofMinutes(i));
        }
        assertThat(source.resolve("limit")).isEqualTo("4");

        document("limit: 4\nother: 1\n");
        SourceStatus recovered = check();
        assertTimes(recovered, minute(5), minute(5), null);
        assertThat(recovered.isFailing()).isFalse();
        assertThat(recovered.consecutiveFailures()).isZero();

        document("limit: 5\nother: 2\n");
        assertTimes(check(), minute(6), minute(6), minute(6));
        SourceStatus unchanged = check();
        assertTimes(unchanged, minute(7), minute(7), minute(6));
        assertThat(unchanged.totals().validChecks()).isEqualTo(4);
        assertThat(unchanged.totals().failedChecks()).isEqualTo(4);
        assertThat(unchanged.totals().applied()).isEqualTo(2);
        assertThat(unchanged.totals().validCheckTime()).isPositive();
        assertThat(unchanged.totals().failedCheckTime()).isPositive();
    }

    @ParameterizedTest
    @ValueSource(strings = {"file", "http"})
    @DisplayName("a setting that only some fields accepted stays pending until all of them take a value")
    void partialChange(String kind) throws Exception {
        document("limit: 3\n");
        open(kind);
        bind();

        document("limit: 50\n");
        SourceStatus partial = check();
        assertThat(List.of(bean.narrow, bean.wide)).containsExactly(3, 50);
        assertTimes(partial, minute(1), minute(1), minute(1));
        assertThat(partial.pendingSettings()).isEqualTo(1);
        assertThat(partial.isFailing()).isFalse();

        SourceStatus retried = check();
        assertTimes(retried, minute(2), minute(2), minute(1));
        assertThat(retried.pendingSettings()).isEqualTo(1);

        for (String rejected : List.of("limit: [", "")) {
            document(rejected);
            SourceStatus failing = check();
            assertThat(failing.failure()).isEqualTo(rejected.isEmpty() ? SourceFailure.BLANK : SourceFailure.INVALID);
            assertThat(failing.pendingSettings()).isEqualTo(1);
            assertThat(failing.lastChange()).isEqualTo(minute(1));
        }

        document("limit: 7\n");
        SourceStatus resolved = check();
        assertThat(List.of(bean.narrow, bean.wide)).containsExactly(7, 7);
        assertTimes(resolved, minute(5), minute(5), minute(5));
        assertThat(resolved.pendingSettings()).isZero();
        assertThat(resolved.totals()).extracting(t -> List.of(t.applied(), t.partial(), t.rejected()))
                .isEqualTo(List.of(1L, 1L, 1L));
    }

    private static String level(int value) {
        return "level: '{\"value\":" + value + "}'\nother: " + value + "\n";
    }

    private List<Integer> levels() {
        return List.of(bean.first.value, bean.second.value, bean.other);
    }

    @ParameterizedTest(name = "{0}, field that fails first: {1}")
    @CsvSource({"file, true", "file, false", "http, true", "http, false", "http with ETag, true", "http with ETag, false"})
    @DisplayName("a field whose comparison fails is pending, and all fields follow when the change is undone")
    void failedComparison(String kind, boolean failingFirst) throws Exception {
        boolean tagged = kind.endsWith("ETag");
        List<MarzEvent> events = new CopyOnWriteArrayList<>();
        registry = new MarzRegistry(e -> events.add((MarzEvent) e), coercer);
        etag = tagged ? "v4" : null;
        document(level(4));
        open(kind);
        bind(failingFirst ? "second" : "first", "level", "");
        bind(failingFirst ? "first" : "second", "level", "");
        bind("other", "other", "");
        bean.other = 4;

        etag = tagged ? "v5" : null;
        document(level(5));
        SourceStatus partial = check();
        assertThat(levels()).containsExactly(5, 4, 5);
        assertTimes(partial, minute(1), minute(1), minute(1));
        assertThat(partial.pendingSettings()).isEqualTo(1);
        assertThat(events).hasSize(3);

        SourceStatus retried = check(); // the document is the same, but it is read again
        assertThat(retried.pendingSettings()).isEqualTo(1);
        assertThat(retried.lastChange()).isEqualTo(minute(1));

        etag = tagged ? "v4" : null;
        document(level(4));
        SourceStatus undone = check();
        assertThat(levels()).containsExactly(4, 4, 4);
        assertTimes(undone, minute(3), minute(3), minute(3));
        assertThat(undone.pendingSettings()).isZero();
        assertThat(events).filteredOn(e -> !e.isFailure()).hasSize(4);
        assertThat(check().lastChange()).as("unchanged").isEqualTo(minute(3));

        etag = tagged ? "v7" : null;
        document(level(7));
        SourceStatus last = check();
        assertThat(levels()).containsExactly(7, 7, 7);
        assertThat(events).filteredOn(e -> !e.isFailure()).hasSize(7);
        assertThat(events).filteredOn(MarzEvent::isFailure).hasSize(2);
        assertThat(last.totals()).extracting(t -> List.of(t.applied(), t.partial(), t.rejected()))
                .isEqualTo(List.of(5L, 1L, 1L));
    }

    @ParameterizedTest
    @ValueSource(strings = {"file", "http", "http with ETag"})
    @DisplayName("if applying the settings fails as a whole, they are applied again, also if the change is undone")
    void undoneAfterFailingRegistry(String kind) throws Exception {
        boolean tagged = kind.endsWith("ETag");
        AtomicBoolean broken = new AtomicBoolean();
        registry = new MarzRegistry(e -> { }, coercer) {
            @Override public Set<String> onSourceChange(String sourceId, Map<String, String> changedKeys) {
                Set<String> failed = super.onSourceChange(sourceId, changedKeys);
                if (broken.get()) throw new IllegalStateException();
                return failed;
            }
        };
        etag = tagged ? "v1" : null;
        document("other: 1\n");
        open(kind);
        bind("other", "other", "");

        broken.set(true);
        etag = tagged ? "v2" : null;
        document("other: 2\n");
        assertThat(check().pendingSettings()).isEqualTo(1);
        assertThat(bean.other).isEqualTo(2);

        broken.set(false);
        etag = tagged ? "v1" : null;
        document("other: 1\n");
        assertThat(check().pendingSettings()).isZero();
        assertThat(bean.other).isEqualTo(1);
    }

    @Test
    @DisplayName("a file that cannot be read is a failure, not an unchanged file")
    void unreadableFile() throws Exception {
        document("limit: 4\n");
        open("file");
        Files.delete(file);
        Files.createDirectory(file); // reading a directory fails, whatever the permissions of the user
        assertThat(check().failure()).isEqualTo(SourceFailure.UNREADABLE);
        assertThat(source.isAvailable()).as("unchanged").isTrue();

        Files.delete(file);
        Files.write(file, new byte[] {(byte) 0xff});
        assertThat(check().failure()).isEqualTo(SourceFailure.INVALID);
    }

    @Test
    @DisplayName("each kind of HTTP failure has its own reason, and a skipped poll is not a check")
    void httpFailures() throws Exception {
        document("limit: 4\n");
        open("http");

        httpStatus = 503;
        assertThat(check().failure()).isEqualTo(SourceFailure.HTTP_STATUS);
        document("note: " + "x".repeat(300));
        assertThat(check().failure()).isEqualTo(SourceFailure.TOO_LARGE);
        document("<html></html>");
        assertThat(check().failure()).isEqualTo(SourceFailure.INVALID);
        delayMs = 1500;
        assertThat(check().failure()).isEqualTo(SourceFailure.TIMEOUT);
        server.stop(0);
        SourceStatus last = check();
        assertThat(last.failure()).isEqualTo(SourceFailure.CONNECTION);
        assertThat(last.consecutiveFailures()).isEqualTo(5);
        assertThat(source.isAvailable()).as("unchanged").isTrue();

        assertThat(check()).as("in backoff").isSameAs(last);
    }

    @Test
    @DisplayName("a conditional 304 and an unchanged 200 are successful checks without a change")
    void unchangedResponses() throws Exception {
        etag = "\"1\"";
        document("limit: 4\n");
        open("http");
        bind();
        assertTimes(check(), minute(1), minute(1), null);
        etag = "\"2\"";
        assertTimes(check(), minute(2), minute(2), null);
        assertThat(answers).containsExactly(200, 304, 200);
    }

    @Test
    @DisplayName("a 304 to a request without a condition says nothing about the settings")
    void unconditional304() throws Exception {
        httpStatus = 304;
        open("http");
        SourceStatus status = check();
        assertThat(status.failure()).isEqualTo(SourceFailure.HTTP_STATUS);
        assertThat(status.lastSuccess()).isNull();
        assertThat(((HttpConfigSource) source).getConsecutiveFailures()).as("polling").isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"file", "http"})
    @DisplayName("if applying the settings fails as a whole, the source is valid and the settings are pending")
    void failingRegistry(String kind) throws Exception {
        AtomicBoolean broken = new AtomicBoolean(true);
        registry = new MarzRegistry(e -> { }, coercer) {
            @Override public Set<String> onSourceChange(String sourceId, Map<String, String> changedKeys) {
                if (broken.get()) throw new IllegalStateException();
                super.onSourceChange(sourceId, changedKeys);
                return Set.of(); // not the type that the original method returns
            }
        };
        document("limit: 4\n");
        open(kind);
        bind();

        document("limit: 5\nother: 6\n");
        SourceStatus status = check();
        assertThat(status.isFailing()).isFalse();
        assertThat(status.pendingSettings()).isEqualTo(2);
        assertThat(status.lastChange()).isNull();

        broken.set(false);
        status = check();
        assertThat(status.pendingSettings()).isZero();
        assertThat(status.lastChange()).isEqualTo(minute(2));
        assertThat(status.totals().applied()).isEqualTo(2);
    }

    @Test
    @DisplayName("keys that no field uses, and values that a field already has, are not changes")
    void withoutEffect() throws Exception {
        document("limit: 4\n");
        open("file");
        bind();
        document("limit: 3\nunused: 1\n"); // the fields still have 3, their initial value
        SourceStatus status = check();
        assertThat(status.lastChange()).isNull();
        assertThat(status.totals().applied()).isZero();
    }

    @Test
    @DisplayName("stopping during a request is not a failure, and checks go on after a restart")
    void stopAndRestart() throws Exception {
        document("limit: 4\n");
        open("http");
        SourceStatus loaded = status();
        delayMs = 400;
        source.start();
        Awaitility.await().pollInterval(Duration.ofMillis(10)).atMost(20, TimeUnit.SECONDS)
                .until(() -> answers.size() > 1 || Thread.getAllStackTraces().keySet().stream()
                        .anyMatch(t -> t.getName().startsWith("marz-http-poll") && t.getState() == Thread.State.TIMED_WAITING));
        source.stop();
        assertThat(status().totals().failedChecks()).isZero();

        delayMs = 0;
        long before = status().totals().validChecks();
        source.start();
        Awaitility.await().atMost(20, TimeUnit.SECONDS).until(() -> status().totals().validChecks() > before);
        source.stop();
        assertThat(status().totals().failedChecks()).isZero();
        assertThat(status().lastChange()).isEqualTo(loaded.lastChange());
    }

    @Test
    @DisplayName("readers see one consistent state while the source is checked, and do not wait for a slow listener")
    void concurrentReaders() throws Exception {
        document("limit: 0\n");
        AtomicReference<SourceStatus> seenByListener = new AtomicReference<>();
        registry = new MarzRegistry(e -> {
            Thread reader = new Thread(() -> seenByListener.set(status()));
            reader.start();
            try {
                reader.join(10_000);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }, coercer);
        open("file");
        bind();
        AtomicBoolean done = new AtomicBoolean();
        List<SourceStatus> inconsistent = new CopyOnWriteArrayList<>();
        Thread reader = new Thread(() -> {
            long checks = 0;
            while (!done.get()) {
                SourceStatus s = status();
                boolean consistent = s.isFailing() == (s.consecutiveFailures() > 0)
                        && s.isFailing() != s.lastCheck().equals(s.lastSuccess())
                        && s.totals().validChecks() + s.totals().failedChecks() >= checks;
                checks = s.totals().validChecks() + s.totals().failedChecks();
                if (!consistent) inconsistent.add(s);
            }
        });
        reader.start();
        for (int i = 1; i <= 100; i++) {
            document(i % 3 == 0 ? "[" : "limit: " + i % 10 + "\n");
            check();
        }
        done.set(true);
        reader.join();
        assertThat(inconsistent).isEmpty();
        assertThat(seenByListener.get()).isNotNull();
    }
}
