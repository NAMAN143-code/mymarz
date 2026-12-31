package com.example.consumer;

import com.mymarz.annotation.Marz;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.CompositeHealth;
import org.springframework.boot.actuate.health.HealthEndpoint;
import org.springframework.boot.actuate.health.Status;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.Import;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** The health endpoint of an application with Actuator. Compiled only if it is on the class path. */
class HealthTest {

    static class Limits {
        @Marz(key = "limit", source = "file://target/live/health.yml", defaultValue = "3")
        volatile int limit;
    }

    @EnableAutoConfiguration
    @Import(Limits.class)
    static class App {}

    @Test
    @DisplayName("a broken source is shown when enabled, and changes neither the overall status nor the probes")
    void endpoint() throws Exception {
        Path file = Path.of("target/live/health.yml");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "limit: [");
        for (boolean enabled : new boolean[] {false, true}) {
            try (var context = new SpringApplicationBuilder(App.class).run("--marz.health.enabled=" + enabled,
                    "--management.endpoint.health.probes.enabled=true", "--management.endpoint.health.show-details=always")) {
                HealthEndpoint endpoint = context.getBean(HealthEndpoint.class);
                assertThat(endpoint.health().getStatus()).isEqualTo(Status.UP);
                assertThat(endpoint.healthForPath("liveness").getStatus()).isEqualTo(Status.UP);
                assertThat(endpoint.healthForPath("readiness").getStatus()).isEqualTo(Status.UP);
                var components = ((CompositeHealth) endpoint.health()).getComponents();
                assertThat(components.containsKey("marzSources")).isEqualTo(enabled);
                if (enabled) assertThat(components.get("marzSources").getStatus()).isEqualTo(new Status("DEGRADED"));
            }
        }
    }
}
