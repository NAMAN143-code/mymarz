package com.example.consumer;

import com.mymarz.annotation.Marz;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.Import;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;

/** The real platform client against a local server, with a dummy key. */
class PlatformTest {

    private static final String KEY = "dummy-key";

    static class Settings {
        @Marz(key = "remote.limit")
        volatile int remote = 1;
        @Marz(key = "rate.limit.max-requests", source = "file://config/marz.yml")
        volatile int local;
    }

    @EnableAutoConfiguration
    @Import(Settings.class)
    static class App {}

    private static String update(String key, String value) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(KEY.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String hmac = HexFormat.of().formatHex(mac.doFinal((key + ":" + value).getBytes(StandardCharsets.UTF_8)));
        return """
                {"type":"CONFIG_UPDATE","changeId":"c1","key":"%s","value":"%s","hmac":"%s"}""".formatted(key, value, hmac);
    }

    @Test
    @DisplayName("the client starts, registers, applies a change, and registers again after losing the connection")
    void startUpdateReconnect() throws Exception {
        try (FakePlatform platform = new FakePlatform();
             var context = new SpringApplicationBuilder(App.class).run(
                     "--marz.platform.api-key=" + KEY,
                     "--marz.platform.endpoint=" + platform.endpoint(),
                     "--marz.platform.heartbeat-interval-ms=5000", // the minimum; a failed heartbeat reveals a lost connection
                     "--marz.platform.reconnect-max-delay-ms=100")) {
            Settings settings = context.getBean(Settings.class);
            assertThat(context.containsBean("platformHealthIndicator")).isEqualTo(Boolean.getBoolean("expect.actuator"));
            platform.await("\"REGISTER\"");

            platform.send(update("remote.limit", "5"));
            platform.await("CONFIG_ACK");
            assertThat(settings.remote).isEqualTo(5);

            platform.send(update("remote.limit", "many"));
            platform.await("TYPE_MISMATCH");
            assertThat(settings.remote).isEqualTo(5);

            platform.send(update("rate.limit.max-requests", "1"));
            platform.await("SOURCE_NOT_ALLOWED");
            assertThat(settings.local).isEqualTo(200);

            platform.drop();
            platform.await("\"REGISTER\"");
            platform.send(update("remote.limit", "6"));
            platform.await("CONFIG_ACK");
            assertThat(settings.remote).isEqualTo(6);
        }
    }
}
