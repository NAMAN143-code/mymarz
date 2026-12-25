package com.mymarz.source;

import com.mymarz.core.FieldBinding;
import com.mymarz.core.MarzEvent;
import com.mymarz.core.MarzRegistry;
import com.mymarz.core.SourceStrategyResolver;
import com.mymarz.type.NumericRange;
import com.mymarz.type.TypeCoercer;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** What a source does after a value was rejected by the range of a field, for files and HTTP. */
class RejectedValueRecoveryTest {

    static class Settings {
        volatile int narrow = 50;
        volatile int wide = 50;
        volatile int other = 1;
    }

    @TempDir Path dir;

    private final TypeCoercer coercer = new TypeCoercer();
    private final List<MarzEvent> events = new ArrayList<>();
    private final MarzRegistry registry = new MarzRegistry(e -> events.add((MarzEvent) e), coercer);
    private final Settings bean = new Settings();

    private volatile String document;
    private HttpServer server;
    private Runnable poll;
    private ConfigCache cache;

    private interface ConfigCache { Map<String, String> state(); }

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            byte[] body = document.getBytes(StandardCharsets.UTF_8);
            String etag = "\"" + document.hashCode() + "\"";
            boolean unchanged = etag.equals(exchange.getRequestHeaders().getFirst("If-None-Match"));
            exchange.getResponseHeaders().add("ETag", etag);
            exchange.sendResponseHeaders(unchanged ? 304 : 200, unchanged ? -1 : body.length);
            if (!unchanged) exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private void open(String kind, String initial) throws Exception {
        document = initial;
        String uri;
        if (kind.equals("file")) {
            Path file = Files.writeString(dir.resolve("a.yml"), initial);
            uri = "file://" + file;
            FileConfigSource source = new FileConfigSource(uri, new ConfigFormatParser(), registry,
                    SourceStrategyResolver.Strategy.DEGRADED_POLL);
            cache = source::getCachedState;
            poll = () -> {
                try {
                    Files.writeString(file, document);
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
                source.safetyNetPoll();
            };
        } else {
            uri = "http://127.0.0.1:" + server.getAddress().getPort() + "/a.yml";
            HttpConfigSource source = new HttpConfigSource(uri, new ConfigFormatParser(), registry, 1);
            cache = source::getCachedState;
            poll = source::poll;
        }
        bind("narrow", "limit", "100", uri);
        bind("wide", "limit", "", uri);
        bind("other", "other", "", uri);
    }

    private void bind(String fieldName, String key, String max, String uri) throws Exception {
        Field field = Settings.class.getDeclaredField(fieldName);
        field.setAccessible(true); // as the bean post-processor does
        registry.register(key, new FieldBinding(bean, "Settings", fieldName, field,
                new AtomicReference<>(field.get(bean)), int.class, key, uri, false, "50", uri,
                NumericRange.of("", max, int.class, coercer)));
    }

    private void change(String content) {
        document = content;
        poll.run();
    }

    @ParameterizedTest
    @ValueSource(strings = {"file", "http"})
    @DisplayName("a rejected value stays pending while its siblings advance, and the next valid one applies")
    void recovery(String kind) throws Exception {
        open(kind, "limit: 50\nother: 1\n");

        change("limit: 500\nother: 2\n");
        assertThat(bean.narrow).isEqualTo(50);
        assertThat(bean.other).isEqualTo(2);
        assertThat(cache.state()).isEqualTo(Map.of("limit", "50", "other", "2"));

        events.clear();
        poll.run();
        assertThat(events).as("retried").singleElement().matches(MarzEvent::isFailure);

        change("limit: 60\nother: 2\n");
        assertThat(bean.narrow).isEqualTo(60);
        assertThat(bean.wide).isEqualTo(60);
        assertThat(cache.state()).isEqualTo(Map.of("limit", "60", "other", "2"));

        events.clear();
        poll.run();
        assertThat(events).as("nothing left to retry").isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"file", "http"})
    @DisplayName("undoing a change that only some fields accepted reaches the fields that accepted it")
    void undo(String kind) throws Exception {
        open(kind, "limit: 50\nother: 1\n");

        change("limit: 500\nother: 1\n");
        assertThat(bean.narrow).isEqualTo(50);
        assertThat(bean.wide).isEqualTo(500);

        change("limit: 50\nother: 1\n");
        assertThat(bean.narrow).isEqualTo(50);
        assertThat(bean.wide).isEqualTo(50);
    }

    @ParameterizedTest
    @ValueSource(strings = {"file", "http"})
    @DisplayName("removing a new key that only some fields accepted restores the defaults")
    void undoNewKey(String kind) throws Exception {
        open(kind, "other: 1\n");

        change("other: 1\nlimit: 500\n");
        assertThat(bean.wide).isEqualTo(500);

        change("other: 1\n");
        assertThat(bean.narrow).isEqualTo(50);
        assertThat(bean.wide).isEqualTo(50);
        assertThat(cache.state()).isEqualTo(Map.of("other", "1"));
    }
}
