package com.example.consumer;

import com.mymarz.annotation.Marz;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.Import;
import org.springframework.util.ClassUtils;

import static org.assertj.core.api.Assertions.assertThat;

/** Which beans for health and metrics exist. Runs with every class path, so it does not use Micrometer or Actuator. */
class ObservabilityTest {

    private static final String METRICS = "marzSourceMetrics";
    private static final String HEALTH = "marzSourcesHealthIndicator";

    static class Limits {
        @Marz(key = "rate.limit.max-requests", source = "file://config/marz.yml")
        volatile int limit;
    }

    @EnableAutoConfiguration
    @Import(Limits.class)
    static class App {}

    @Test
    @DisplayName("the class path and the properties decide, and the application starts in every case")
    void beans() {
        boolean metrics = Boolean.getBoolean("expect.metrics");
        boolean actuator = Boolean.getBoolean("expect.actuator");
        assertThat(ClassUtils.isPresent("io.micrometer.core.instrument.MeterRegistry", null))
                .as("Micrometer on the class path").isEqualTo(metrics);

        assertBeans(metrics, false);
        assertBeans(metrics, actuator, "--marz.health.enabled=true");
        assertBeans(false, false, "--marz.metrics.enabled=false", "--marz.health.enabled=false");
        assertBeans(false, false, "--marz.enabled=false", "--marz.health.enabled=true");
    }

    private static void assertBeans(boolean metrics, boolean health, String... arguments) {
        try (var context = new SpringApplicationBuilder(App.class).run(arguments)) {
            assertThat(context.containsBean(METRICS)).as(METRICS).isEqualTo(metrics);
            assertThat(context.containsBean(HEALTH)).as(HEALTH).isEqualTo(health);
        }
    }
}
