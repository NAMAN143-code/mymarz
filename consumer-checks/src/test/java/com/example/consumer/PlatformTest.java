package com.example.consumer;

import com.mymarz.annotation.Marz;
import com.mymarz.core.MarzEvent;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.support.DefaultSingletonBeanRegistry;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Import;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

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

    static class Shared {
        @Marz(key = "shared.token")
        volatile String ordinary;
        @Marz(key = "shared.token", source = "file://target/live/platform.yml", sensitive = true)
        volatile String careful;
        @Marz(key = "shared.limit")
        volatile int limit;
    }

    @EnableAutoConfiguration
    @Import(Shared.class)
    static class SharedApp {}

    @Test
    @DisplayName("an accepted value is not saved to a file where another field marks it sensitive")
    void sensitiveValueIsNotSaved() throws Exception {
        Path file = Path.of("target/live/platform.yml");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "keep: 1\n");
        try (FakePlatform platform = new FakePlatform();
             var context = new SpringApplicationBuilder(SharedApp.class).run(
                     "--marz.platform.api-key=" + KEY,
                     "--marz.platform.endpoint=" + platform.endpoint(),
                     "--marz.default-source=file://" + file,
                     "--marz.write-back-enabled=true")) {
            platform.await("\"REGISTER\"");
            platform.send(update("shared.token", "token-marker"));
            platform.await("CONFIG_ACK");
            assertThat(context.getBean(Shared.class).ordinary).isEqualTo("token-marker");

            // Values are saved in order, so the first one has been handled once the second is there.
            platform.send(update("shared.limit", "5"));
            Awaitility.await().atMost(Duration.ofSeconds(20))
                    .untilAsserted(() -> assertThat(Files.readString(file)).contains("limit: 5"));
            assertThat(Files.readString(file)).contains("keep: 1").doesNotContain("token");
        }
    }

    static class CarefulLogin {
        @Marz(key = "login.password", sensitive = true)
        volatile String password;
    }

    static class OrdinaryLogin {
        @Marz(key = "login.password")
        volatile String password;
    }

    @EnableAutoConfiguration
    @Import({CarefulLogin.class, OrdinaryLogin.class})
    static class LoginApp {}

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    @DisplayName("a setting stays masked for the platform, events and logs after its sensitive bean is destroyed")
    void sensitiveBeanIsDestroyed(CapturedOutput output) throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        try (FakePlatform platform = new FakePlatform();
             var context = new SpringApplicationBuilder(LoginApp.class)
                     .listeners((ApplicationListener<MarzEvent>) event -> events.add(event.toString()))
                     .run("--marz.platform.api-key=" + KEY,
                             "--marz.platform.endpoint=" + platform.endpoint(),
                             "--marz.platform.heartbeat-interval-ms=5000",
                             "--marz.platform.reconnect-max-delay-ms=100")) {
            platform.await("\"REGISTER\"");
            platform.send(update("login.password", "synthetic-1"));
            platform.await("CONFIG_ACK");

            ((DefaultSingletonBeanRegistry) context.getBeanFactory()).destroySingleton(CarefulLogin.class.getName());
            platform.send(update("login.password", "synthetic-2"));
            platform.await("CONFIG_ACK");
            assertThat(context.getBean(OrdinaryLogin.class).password).isEqualTo("synthetic-2");

            assertThat(platform.await("\"HEARTBEAT\"")).contains("\"login.password\":\"***\"").doesNotContain("synthetic");
            platform.drop();
            assertThat(platform.await("\"REGISTER\"")).contains("login.password", "***").doesNotContain("synthetic");
        }
        assertThat(events).hasSize(3).allSatisfy(event -> assertThat(event).contains("***").doesNotContain("synthetic"));
        assertThat(output).doesNotContain("synthetic");
    }
}
