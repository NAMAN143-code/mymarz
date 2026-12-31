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
import java.util.concurrent.atomic.AtomicInteger;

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

    record Limits(@Marz(key = "quota.min") int min, @Marz(key = "burst.max", max = "1000", sensitive = true) int max) {
        Limits {
            if (min > max) throw new IllegalArgumentException("min is greater than max");
        }
    }

    static class Quota {
        @Marz(key = "limits", type = MarzType.RECORD)
        volatile Limits limits;
        @Marz(key = "burst.max")
        volatile int single;
        @Marz(key = "marker")
        volatile int marker;
        final List<MarzEvent> changes = new CopyOnWriteArrayList<>();

        @EventListener
        void onChange(MarzEvent event) {
            if (event.getKey().equals("limits") && !event.isFailure()) changes.add(event);
        }

        String text() {
            Limits current = limits;
            return current == null ? "none" : current.min + "," + current.max;
        }
    }

    @EnableAutoConfiguration
    @Import(Requests.class)
    static class App {}

    @EnableAutoConfiguration
    @Import(Quota.class)
    static class MappedApp {}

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

    @Test
    @DisplayName("settings in different places of a YAML file are one record")
    void mappedFile() throws IOException {
        write(settings(1, 10, 1));
        mapped("file://" + FILE, RecordsTest::write, () -> { });
    }

    @Test
    @DisplayName("settings in different places of a response are one record, also with 304 responses")
    void mappedHttp() throws IOException {
        try (Server server = new Server(json(settings(1, 10, 1)))) {
            mapped(server.uri, yaml -> server.document = json(yaml), () -> eventually(() -> assertThat(server.notModified).hasPositiveValue()));
        }
    }

    private static String settings(int min, int max, int marker) {
        return "quota.min: " + min + "\nburst.max: " + max + "\nmarker: " + marker + "\n";
    }

    private static String json(String yaml) {
        return "{" + yaml.strip().replaceAll("(?m)^([a-z.]+):", "\"$1\":").replace("\n", ",") + "}";
    }

    private static void mapped(String source, Publisher publisher, Runnable unchangedCheck) throws IOException {
        try (var context = run(source, MappedApp.class)) {
            Quota quota = context.getBean(Quota.class);
            assertThat(quota.text()).isEqualTo("1,10");
            Limits captured = quota.limits;

            publisher.publish(settings(1, 12, 2));
            eventually(() -> assertThat(quota.text()).isEqualTo("1,12"));
            assertThat(captured.max).as("read before the change").isEqualTo(10);
            Limits published = quota.limits;

            publisher.publish(settings(20, 12, 3));
            eventually(() -> assertThat(quota.marker).isEqualTo(3));
            publisher.publish("quota.min: 20\nmarker: 4\n");
            eventually(() -> assertThat(quota.marker).isEqualTo(4));
            publisher.publish(settings(1, 12, 5));
            eventually(() -> assertThat(quota.marker).isEqualTo(5));
            assertThat(quota.limits).as("the last valid record").isSameAs(published);

            publisher.publish(settings(20, 30, 6));
            eventually(() -> assertThat(quota.text()).isEqualTo("20,30"));
            eventually(() -> assertThat(quota.single).isEqualTo(30));
            eventually(() -> assertThat(quota.changes).hasSize(2));
            unchangedCheck.run();
            assertThat(quota.changes).hasSize(2);
            assertThat(quota.changes).allSatisfy(event -> assertThat(event.getNewValue()).isEqualTo("***"));
        }
    }

    private static final class Server implements AutoCloseable {
        private final HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        private final String uri;
        private volatile String document;
        private final AtomicInteger notModified = new AtomicInteger();

        Server(String document) throws IOException {
            this.document = document;
            server.createContext("/", exchange -> {
                String current = this.document;
                byte[] body = current.getBytes(StandardCharsets.UTF_8);
                String tag = "\"" + Integer.toHexString(current.hashCode()) + "\"";
                try (exchange) {
                    if (tag.equals(exchange.getRequestHeaders().getFirst("If-None-Match"))) {
                        exchange.sendResponseHeaders(304, -1);
                        notModified.incrementAndGet();
                        return;
                    }
                    exchange.getResponseHeaders().set("ETag", tag);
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
