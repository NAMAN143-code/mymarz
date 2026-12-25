package com.example.consumer;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mymarz.annotation.Marz;
import com.mymarz.source.ConfigFormatParser;
import com.mymarz.source.ConfigParseException;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.Import;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The application decides which Jackson version is used. The starter has to work with it. */
class JacksonTest {

    private static final Path FILE = Path.of("target/live/jackson.json");

    private final ConfigFormatParser parser = new ConfigFormatParser();

    @Test
    @DisplayName("the application gets the Jackson version it manages, for all three modules")
    void versions() {
        String expected = System.getProperty("expect.jackson");
        assertThat(version(ObjectMapper.class)).as("jackson-databind").isEqualTo(expected);
        assertThat(version(JsonFactory.class)).as("jackson-core").isEqualTo(expected);
        // Since 2.20, Annotations has no patch releases: 2.21.10 goes with Annotations 2.21.
        assertThat(version(JsonProperty.class)).as("jackson-annotations")
                .isIn(expected, expected.substring(0, expected.lastIndexOf('.')));
    }

    private static String version(Class<?> type) {
        return type.getPackage().getImplementationVersion(); // from the manifest of the JAR in use
    }

    @Test
    @DisplayName("a JSON document is flattened with its numbers and text intact")
    void parsing() {
        String json = """
                {"a": {"b": [1, {"c": true}]}, "big": 12345678901234567890, "ratio": 0.25,
                 "text": "caf\\u00e9 \\"x\\"", "none": null, "empty": {}}""";
        assertThat(parser.parseStrict(json, "a.json")).isEqualTo(Map.of(
                "a.b.0", "1", "a.b.1.c", "true", "big", "12345678901234567890", "ratio", "0.25",
                "text", "caf\u00e9 \"x\""));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"a\": s3cr3t}", "{\"a\": \"s3cr3t", "{\"a\": 1,}", "{'a': 1}", "{\"a\": 01}",
            "{\"a\": NaN}", "{\"a\": 1} s3cr3t", "{\"a\": 1} {}", "[1]", "\"s3cr3t\"", "null"})
    @DisplayName("an invalid JSON document is rejected without quoting it")
    void invalidDocuments(String json) {
        assertThatThrownBy(() -> parser.parseStrict(json, "a.json")).isInstanceOf(ConfigParseException.class)
                .hasMessageStartingWith("invalid json").hasMessageNotContaining("s3cr3t").hasNoCause();
    }

    @Test
    @DisplayName("a JSON document that is nested too deeply is rejected")
    void nestingLimit() {
        String json = "{\"a\":".repeat(5000) + "1" + "}".repeat(5000);
        assertThatThrownBy(() -> parser.parseStrict(json, "a.json")).isInstanceOf(ConfigParseException.class);
    }

    record Limits(int max, List<String> regions) {}

    static class Settings {
        @Marz(key = "limits", source = "file://target/live/jackson.json")
        volatile Limits limits;
        @Marz(key = "names", source = "file://target/live/jackson.json")
        volatile List<String> names;
        @Marz(key = "weights", source = "file://target/live/jackson.json", defaultValue = "{\"eu\": 1}")
        volatile Map<String, Object> weights;
        @Marz(key = "marker", source = "file://target/live/jackson.json")
        volatile int marker;
    }

    @EnableAutoConfiguration
    @Import(Settings.class)
    static class App {}

    @Test
    @DisplayName("JSON values are converted to objects, and one that does not fit keeps the last value")
    void conversion() throws IOException {
        Files.createDirectories(FILE.getParent());
        Files.writeString(FILE, """
                {"limits": "{\\"max\\": 5, \\"regions\\": [\\"eu\\", \\"us\\"]}", "names": "[\\"a\\", \\"b\\"]", "marker": 1}""");
        try (var context = new SpringApplicationBuilder(App.class).run()) {
            Settings settings = context.getBean(Settings.class);
            assertThat(settings.limits).isEqualTo(new Limits(5, List.of("eu", "us")));
            assertThat(settings.names).containsExactly("a", "b");
            assertThat(settings.weights).isEqualTo(Map.of("eu", 1));

            Files.writeString(FILE, """
                    {"limits": "{\\"max\\": \\"many\\"}", "names": "[\\"c\\"]", "marker": 2}""");
            Awaitility.await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
                assertThat(settings.marker).isEqualTo(2);
                assertThat(settings.names).containsExactly("c");
            });
            assertThat(settings.limits).isEqualTo(new Limits(5, List.of("eu", "us")));
        }
    }
}
