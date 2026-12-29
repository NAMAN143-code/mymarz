package com.example.consumer;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.mymarz.annotation.Marz;
import com.mymarz.core.MarzRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Import;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** What reaches the platform over a real connection when a setting has an unusual value. */
@ExtendWith(OutputCaptureExtension.class)
class ReportingTest {

    private static final Path FILE = Path.of("target/live/reporting.yml");
    private static final ObjectMapper STRICT = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    static class Rates extends LinkedHashMap<Integer, Double> {}

    static class Settings {
        @Marz(key = "rates")
        volatile Rates[] rates;
        @Marz(key = "symbols")
        volatile char[] symbols;
        @Marz(key = "secret", sensitive = true)
        volatile char[] secret;
        @Marz(key = "sibling")
        volatile int sibling;
    }

    @EnableAutoConfiguration
    @Import(Settings.class)
    static class App {}

    private static ConfigurableApplicationContext start(FakePlatform platform, String document) throws Exception {
        Files.createDirectories(FILE.getParent());
        Files.writeString(FILE, document);
        return new SpringApplicationBuilder(App.class).run(
                "--marz.default-source=file://" + FILE,
                "--marz.platform.api-key=dummy-key",
                "--marz.platform.endpoint=" + platform.endpoint(),
                "--marz.platform.heartbeat-interval-ms=5000",
                "--marz.platform.reconnect-max-delay-ms=100");
    }

    private static JsonNode registered(FakePlatform platform, String key) throws Exception {
        for (JsonNode field : STRICT.readTree(platform.await("\"REGISTER\"")).path("fields")) {
            if (field.path("key").asText().equals(key)) return field;
        }
        throw new AssertionError(key + " is not registered");
    }

    private static JsonNode heartbeat(FakePlatform platform) throws Exception {
        platform.received.clear();
        return STRICT.readTree(platform.await("\"HEARTBEAT\""));
    }

    @ParameterizedTest(name = "{0} = {1}")
    @CsvSource(quoteCharacter = '`', textBlock = """
            rates,   [{"10":1.5}],      [{"10":1.5}]
            symbols, "\uD83D\uDE80",    "\uD83D\uDE80"
            sibling, 5,                 5""")
    @DisplayName("a value that is there at startup arrives in both messages, over one connection")
    void atStartup(String key, String raw, String json) throws Exception {
        try (FakePlatform platform = new FakePlatform();
             var context = start(platform, "sibling: 5\nsecret: '\"hidden\"'\n" + (key.equals("sibling") ? "" : key + ": '" + raw + "'\n"))) {
            assertThat(registered(platform, key).get("currentValue")).isEqualTo(STRICT.readTree(json));
            JsonNode values = heartbeat(platform).path("values");
            assertThat(values.get(key)).isEqualTo(STRICT.readTree(json));
            assertThat(values.get("sibling").intValue()).isEqualTo(5);
            assertThat(values.get("secret").textValue()).isEqualTo("***");
            assertThat(platform.connections).hasValue(1);
        }
    }

    @Test
    @DisplayName("a value that cannot be sent is named, does not stop the other settings, and is sent again once it can be")
    void afterStartup(CapturedOutput output) throws Exception {
        try (FakePlatform platform = new FakePlatform();
             var context = start(platform, "sibling: 5\nsymbols: '\"abc\"'\nsecret: '\"hidden\"'\n")) {
            assertThat(registered(platform, "symbols").get("currentValue").textValue()).isEqualTo("abc");
            MarzRegistry registry = context.getBean(MarzRegistry.class);

            // Half of a character has no UTF-8 encoding.
            registry.onSourceChange("platform://marz", Map.of("symbols", "\"marker\\uD83D\"", "secret", "\"\\uD83D\""));
            JsonNode message = heartbeat(platform);
            assertThat(message.path("values").has("symbols")).isFalse();
            assertThat(message.path("values").path("secret").textValue()).isEqualTo("***");
            assertThat(message.path("values").path("sibling").intValue()).isEqualTo(5);
            assertThat(message.path("unsupported")).isEqualTo(STRICT.readTree("[\"symbols\"]"));

            registry.onSourceChange("platform://marz", Map.of("symbols", "\"\\uD83D\\uDE80\""));
            message = heartbeat(platform);
            assertThat(message.path("values").path("symbols").textValue()).isEqualTo("\uD83D\uDE80");
            assertThat(message.has("unsupported")).isFalse();
            assertThat(platform.connections).hasValue(1);
        }
        assertThat(output).contains("'symbols' cannot be sent to the platform").doesNotContain("hidden", "Failed to send");
    }
}
