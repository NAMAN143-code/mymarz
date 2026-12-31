package com.example.consumer;

import com.mymarz.annotation.Marz;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** The meters of an application with Micrometer. Compiled only if it is on the class path. */
class MetricsTest {

    static class Limits {
        @Marz(key = "limit")
        volatile int limit;
    }

    @EnableAutoConfiguration
    @Import(Limits.class)
    static class App {
        @Bean SimpleMeterRegistry meterRegistry() { return new SimpleMeterRegistry(); }
    }

    private static double checks(MeterRegistry registry, String outcome) {
        return registry.get("marz.source.checks").tags("transport", "http", "outcome", outcome).functionTimer().count();
    }

    @Test
    @DisplayName("the meters count each request and each change, and do not contain the location")
    void meters() throws Exception {
        AtomicInteger valid = new AtomicInteger();
        AtomicInteger failed = new AtomicInteger();
        AtomicInteger limit = new AtomicInteger(3);
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            byte[] body = ("limit: " + limit.get()).getBytes();
            boolean available = limit.get() > 0;
            exchange.sendResponseHeaders(available ? 200 : 503, available ? body.length : -1);
            if (available) exchange.getResponseBody().write(body);
            exchange.close();
            (available ? valid : failed).incrementAndGet();
        });
        server.start();
        try (var context = new SpringApplicationBuilder(App.class).run("--marz.safety-net-interval-ms=1000",
                "--marz.default-source=http://127.0.0.1:" + server.getAddress().getPort() + "/path-marker?token=query-marker")) {
            MeterRegistry registry = context.getBean(MeterRegistry.class);
            var updates = registry.get("marz.source.updates").tags("transport", "http", "outcome", "applied").functionCounter();
            assertThat(updates.count()).as("the load at startup is not an update").isZero();

            limit.set(4);
            await(() -> updates.count() == 1);
            assertThat(context.getBean(Limits.class).limit).isEqualTo(4);

            limit.set(0);
            await(() -> checks(registry, "failed") >= 2);
            assertThat(registry.get("marz.source.failing").tags("transport", "http").gauge().value()).isEqualTo(1);
            await(() -> checks(registry, "valid") == valid.get() && checks(registry, "failed") == failed.get());
            assertThat(updates.count()).isEqualTo(1);
            assertThat(registry.getMeters().stream().map(Meter::getId).filter(id -> id.getName().startsWith("marz")).toList())
                    .isNotEmpty().allSatisfy(id -> assertThat(id.toString()).doesNotContain("marker", "127.0.0.1"));
        } finally {
            server.stop(0);
        }
    }

    private static void await(java.util.concurrent.Callable<Boolean> condition) {
        Awaitility.await().pollInterval(Duration.ofMillis(50)).atMost(Duration.ofSeconds(20)).until(condition);
    }
}
