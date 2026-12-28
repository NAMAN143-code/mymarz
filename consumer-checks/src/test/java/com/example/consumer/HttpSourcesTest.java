package com.example.consumer;

import com.mymarz.annotation.Marz;
import com.sun.net.httpserver.HttpServer;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.Import;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The {@code marz.http.*} properties, set the way an application sets them. */
class HttpSourcesTest {

    static class Limits {
        @Marz(key = "limit", defaultValue = "3")
        volatile int limit;
    }

    @EnableAutoConfiguration
    @Import(Limits.class)
    static class App {}

    private final AtomicInteger requests = new AtomicInteger();
    private volatile String document = "limit: 10\n";
    private HttpServer server;
    private String uri;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            byte[] body = document.getBytes(StandardCharsets.US_ASCII);
            try (exchange) {
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } catch (IOException e) {
                // The application closes the connection when a document is too large.
            } finally {
                requests.incrementAndGet();
            }
        });
        server.start();
        uri = "http://127.0.0.1:" + server.getAddress().getPort() + "/config.yml";
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private SpringApplicationBuilder app(String... properties) {
        return new SpringApplicationBuilder(App.class).properties(properties)
                .properties("marz.default-source=" + uri, "marz.safety-net-interval-ms=500");
    }

    @Test
    @DisplayName("a document above the configured limit leaves the last value, and a later one is used")
    void limit() {
        try (var context = app("marz.http.max-response-bytes=64").run()) {
            Limits limits = context.getBean(Limits.class);
            assertThat(limits.limit).isEqualTo(10);

            document = "limit: 11\nnote: " + "x".repeat(100) + "\n";
            int before = requests.get();
            Awaitility.await().atMost(Duration.ofSeconds(30)).until(() -> requests.get() >= before + 2);
            assertThat(limits.limit).isEqualTo(10);

            document = "limit: 12\n";
            Awaitility.await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(limits.limit).isEqualTo(12));
        }
    }

    @Test
    @DisplayName("https-only stops the startup for plain HTTP, unless local servers are permitted")
    void httpsOnly() {
        assertThatThrownBy(() -> app("marz.http.https-only=true").run().close())
                .rootCause().hasMessageContaining("Use an https:// URL");
        assertThat(requests).hasValue(0);

        try (var context = app("marz.http.https-only=true", "marz.http.allow-loopback-http=true").run()) {
            assertThat(context.getBean(Limits.class).limit).isEqualTo(10);
        }
    }
}
