package com.mymarz.source;

import com.mymarz.core.FieldBinding;
import com.mymarz.core.MarzEvent;
import com.mymarz.core.MarzRegistry;
import com.mymarz.core.SourceStrategyResolver.Strategy;
import com.mymarz.type.NumericRange;
import com.mymarz.type.TypeCoercer;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/** A source that becomes blank while the application runs changes nothing, for files and HTTP. */
class BlankReloadTest {

    static class Settings {
        volatile int narrow = 3;
        volatile int wide = 3;
    }

    /** Everything a source remembers between two reloads. The version is the checksum or the ETag. */
    private record SourceState(Object settings, Object pendingKeys, Object version) {}

    @TempDir Path dir;

    private final TypeCoercer coercer = new TypeCoercer();
    private final List<MarzEvent> events = new ArrayList<>();
    private final MarzRegistry registry = new MarzRegistry(e -> events.add((MarzEvent) e), coercer);
    private final Settings bean = new Settings();

    private volatile String document;
    private HttpServer server;
    private Object source;
    private String versionField;
    private Runnable reload;

    static Stream<Arguments> blankDocuments() {
        return Stream.of("file", "http").flatMap(kind ->
                Stream.of("", " \t\r\n\n").map(blank -> Arguments.of(kind, blank)));
    }

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            byte[] body = document.getBytes(StandardCharsets.UTF_8);
            String etag = "\"" + document.hashCode() + "\"";
            boolean unchanged = etag.equals(exchange.getRequestHeaders().getFirst("If-None-Match"));
            exchange.getResponseHeaders().add("ETag", etag);
            exchange.sendResponseHeaders(unchanged ? 304 : 200, unchanged || body.length == 0 ? -1 : body.length);
            if (!unchanged) exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private void open(String kind, String initial, String defaultValue) throws Exception {
        document = initial;
        String uri;
        if (kind.equals("file")) {
            Path file = Files.writeString(dir.resolve("a.yml"), initial);
            uri = "file://" + file;
            source = new FileConfigSource(uri, new ConfigFormatParser(), registry, Strategy.DEGRADED_POLL);
            versionField = "lastKnownChecksum";
            reload = () -> {
                try {
                    Files.writeString(file, document);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                // What the watcher calls. The poll compares checksums first, and the checksum of
                // an empty file is 0, which is also the mark for "retry", so it would not read it.
                ReflectionTestUtils.invokeMethod(source, "detectAndPushChanges");
            };
        } else {
            uri = "http://127.0.0.1:" + server.getAddress().getPort() + "/a.yml";
            HttpConfigSource http = new HttpConfigSource(uri, new ConfigFormatParser(), registry, 1);
            source = http;
            versionField = "lastEtag";
            reload = http::poll;
        }
        bind("narrow", "10", defaultValue, uri);
        bind("wide", "100", defaultValue, uri);
    }

    private void bind(String fieldName, String max, String defaultValue, String uri) throws Exception {
        Field field = Settings.class.getDeclaredField(fieldName);
        field.setAccessible(true); // as the bean post-processor does
        registry.register("limit", new FieldBinding(bean, "Settings", fieldName, field,
                new AtomicReference<>(field.get(bean)), int.class, "limit", uri, false, defaultValue, uri,
                NumericRange.of("", max, int.class, coercer)));
    }

    private void change(String content) {
        document = content;
        reload.run();
    }

    private SourceState state() {
        return new SourceState(ReflectionTestUtils.getField(source, "cachedState"),
                ReflectionTestUtils.getField(source, "pendingKeys"),
                ReflectionTestUtils.getField(source, versionField));
    }

    private void assertLimits(int narrow, int wide) {
        assertThat(bean.narrow).as("narrow").isEqualTo(narrow);
        assertThat(bean.wide).as("wide").isEqualTo(wide);
    }

    /** Reload a blank document more than once: nothing may change, and nothing may be published. */
    private void assertBlankIsIgnored(String blank) {
        SourceState before = state();
        int narrow = bean.narrow;
        int wide = bean.wide;
        events.clear();
        for (int i = 0; i < 3; i++) {
            change(blank);
            assertLimits(narrow, wide);
            assertThat(state()).isEqualTo(before);
        }
        assertThat(events).isEmpty();
    }

    /** Start without settings, then send a new key that only one of its two fields accepts. */
    private void openPartlyAccepted(String kind, String defaultValue) throws Exception {
        open(kind, "{}", defaultValue);
        change("limit: 50\n");
        assertLimits(3, 50);
        assertThat(state().settings()).isEqualTo(Map.of());
        assertThat(state().pendingKeys()).isEqualTo(Set.of("limit"));
    }

    @ParameterizedTest
    @MethodSource("blankDocuments")
    @DisplayName("a new key that only some fields accepted survives blank reloads, and the corrected value applies once")
    void partlyAcceptedThenCorrected(String kind, String blank) throws Exception {
        openPartlyAccepted(kind, "3");
        assertBlankIsIgnored(blank);

        change("limit: 7\n");
        reload.run();
        assertLimits(7, 7);
        assertThat(events).extracting(MarzEvent::isFailure, MarzEvent::getOldValue, MarzEvent::getNewValue)
                .containsExactly(tuple(false, 3, 7), tuple(false, 50, 7));
        assertThat(state().settings()).isEqualTo(Map.of("limit", "7"));
        assertThat(state().pendingKeys()).isEqualTo(Set.of());
    }

    @ParameterizedTest
    @MethodSource("blankDocuments")
    @DisplayName("an empty map after blank reloads still restores the declared defaults")
    void partlyAcceptedThenRemoved(String kind, String blank) throws Exception {
        openPartlyAccepted(kind, "3");
        assertBlankIsIgnored(blank);

        change("{}");
        reload.run();
        assertLimits(3, 3);
        assertThat(events).extracting(MarzEvent::isFailure, MarzEvent::getOldValue, MarzEvent::getNewValue)
                .containsExactly(tuple(false, 50, 3));
        assertThat(state().pendingKeys()).isEqualTo(Set.of());
    }

    @ParameterizedTest
    @MethodSource("blankDocuments")
    @DisplayName("fields without a declared default keep their values after blank reloads and an empty map")
    void withoutDefault(String kind, String blank) throws Exception {
        openPartlyAccepted(kind, "");
        assertBlankIsIgnored(blank);

        change("{}");
        assertLimits(3, 50);
        assertThat(events).isEmpty();
    }

    @ParameterizedTest
    @MethodSource("blankDocuments")
    @DisplayName("blank reloads keep the checksum or ETag of a fully accepted document")
    void fullyAccepted(String kind, String blank) throws Exception {
        open(kind, "{}", "3");
        change("limit: 5\n");
        assertLimits(5, 5);
        assertThat(state().version()).isNotNull().isNotEqualTo(0L);
        assertBlankIsIgnored(blank);

        change("limit: 5\n");
        assertThat(events).as("the same document again").isEmpty();
    }

    @ParameterizedTest
    @MethodSource("blankDocuments")
    @DisplayName("a source that is blank from the start is valid, and its first settings apply")
    void blankAtStartup(String kind, String blank) throws Exception {
        open(kind, blank, "3");
        reload.run();
        assertLimits(3, 3);
        assertThat(events).isEmpty();
        if (source instanceof HttpConfigSource http) assertThat(http.getConsecutiveFailures()).isZero();

        change("limit: 7\n");
        assertLimits(7, 7);
    }
}
