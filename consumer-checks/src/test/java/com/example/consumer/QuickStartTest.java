package com.example.consumer;

import com.mymarz.annotation.Marz;
import jakarta.annotation.PostConstruct;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.Import;
import org.springframework.stereotype.Service;
import org.springframework.util.ClassUtils;

import static org.assertj.core.api.Assertions.assertThat;

/** The quick start of the README, with and without Actuator. */
class QuickStartTest {

    @Service
    static class CheckoutService {
        @Marz(key = "feature.new-checkout.enabled", source = "file://config/marz.yml")
        private volatile boolean newCheckoutEnabled = false;

        @Marz(key = "rate.limit.max-requests", source = "file://config/marz.yml")
        private volatile int maxRequests = 100;

        private int copiedAtInit;

        @PostConstruct
        void init() {
            copiedAtInit = maxRequests;
        }
    }

    @EnableAutoConfiguration
    @Import(CheckoutService.class)
    static class App {}

    @Test
    @DisplayName("the application starts and reads its settings")
    void starts() {
        assertThat(ClassUtils.isPresent("org.springframework.boot.actuate.health.HealthIndicator", null))
                .as("Actuator on the class path").isEqualTo(Boolean.getBoolean("expect.actuator"));

        try (var context = new SpringApplicationBuilder(App.class).run()) {
            CheckoutService service = context.getBean(CheckoutService.class);
            assertThat(service.newCheckoutEnabled).isTrue();
            assertThat(service.maxRequests).isEqualTo(200);
            // Documented timing: values arrive after initialization callbacks.
            assertThat(service.copiedAtInit).isEqualTo(100);
        }
    }
}
