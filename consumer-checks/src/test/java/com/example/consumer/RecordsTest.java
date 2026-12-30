package com.example.consumer;

import com.mymarz.annotation.Marz;
import com.mymarz.annotation.MarzType;
import com.mymarz.core.MarzEvent;
import com.sun.net.httpserver.HttpServer;
import org.awaitility.Awaitility;
import org.awaitility.core.ThrowingRunnable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.context.event.EventListener;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/** Several settings as one record, from a file and over HTTP. */
class RecordsTest {

    private static final Path FILE = Path.of("target/live/records.yml");

    record Bounds(int min, int max) {
        Bounds {
            if (min > max) throw new IllegalArgumentException("min is greater than max");
        }

        boolean contain(int value) {
            return value >= min && value <= max;
        }
    }

    static class Requests {
        @Marz(key = "bounds", type = MarzType.RECORD, defaultValue = "{\"min\": 0, \"max\": 0}")
        private volatile Bounds bounds;
        @Marz(key = "marker")
        volatile int marker;
        final List<MarzEvent> changes = new CopyOnWriteArrayList<>();

        boolean accepts(int value) {
            Bounds current = bounds; // read once, so that both limits come from one document
            return current.contain(value);
        }

        @EventListener
        void onChange(MarzEvent event) {
            if (event.getKey().equals("bounds") && !event.isFailure()) changes.add(event);
        }
    }

    @EnableAutoConfiguration
    @Import(Requests.class)
    static class App {}

    private interface Publisher {
        void publish(String document) throws IOException;
    }

    private static void eventually(ThrowingRunnable check) {
        Awaitility.await().atMost(Duration.ofSeconds(30)).untilAsserted(check);
    }

    private static ConfigurableApplicationContext run(String source, Class<?>... beans) {
        return new SpringApplicationBuilder(beans).properties("marz.default-source=" + source, "marz.safety-net-interval-ms=500").run();
    }

    /** Replace the file at once, so that no part of it is ever read. */
    private static void write(String document) throws IOException {
        Files.move(Files.writeString(FILE.resolveSibling("records.tmp"), document), FILE,
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    @BeforeEach
    void directory() throws IOException {
        Files.createDirectories(FILE.getParent());
    }

    @Test
    @DisplayName("a map in a YAML file is one record")
    void nestedFile() throws IOException {
        write("bounds: {min: 1, max: 5}\nmarker: 1\n");
        nested("file://" + FILE, RecordsTest::write);
    }

    @Test
    @DisplayName("an object in a JSON response is one record")
    void nestedHttp() throws IOException {
        try (Server server = new Server("{\"bounds\": {\"min\": 1, \"max\": 5}, \"marker\": 1}")) {
            nested(server.uri, yaml -> server.document = yaml.replace("bounds:", "{\"bounds\":").replace("min", "\"min\"")
                    .replace("max", "\"max\"").replace("\nmarker", ", \"marker\"").replace("\n", "}"));
        }
    }

    private static void nested(String source, Publisher publisher) throws IOException {
        try (var context = run(source, App.class)) {
            Requests requests = context.getBean(Requests.class);
            assertThat(List.of(requests.accepts(5), requests.accepts(6))).containsExactly(true, false);

            publisher.publish("bounds: {min: 8, max: 5}\nmarker: 2\n");
            eventually(() -> assertThat(requests.marker).isEqualTo(2));
            assertThat(requests.accepts(5)).as("the last valid record").isTrue();

            publisher.publish("bounds: {min: 2, max: 9}\nmarker: 3\n");
            eventually(() -> assertThat(requests.accepts(9)).isTrue());
            assertThat(requests.accepts(1)).isFalse();
            eventually(() -> assertThat(requests.changes).hasSize(1));
        }
    }

    private static final class Server implements AutoCloseable {
        private final HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        private final String uri;
        private volatile String document;

        Server(String document) throws IOException {
            this.document = document;
            server.createContext("/", exchange -> {
                byte[] body = this.document.getBytes(StandardCharsets.UTF_8);
                try (exchange) {
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            server.start();
            uri = "http://127.0.0.1:" + server.getAddress().getPort() + "/config";
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
