package com.mymarz.source;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for {@link ConfigFormatParser}.
 */
class ConfigFormatParserTest {

    private ConfigFormatParser parser;

    @BeforeEach
    void setUp() {
        parser = new ConfigFormatParser();
    }

    // -------------------------------------------------------------------------
    // YAML parsing
    // -------------------------------------------------------------------------

    @Nested
    @DisplayName("YAML parsing")
    class YamlParsing {

        @Test
        @DisplayName("parses flat YAML keys")
        void parseFlatYaml() {
            String content = "feature.dark-mode.enabled: true\nfeature.checkout.v2: false\n";
            Map<String, String> result = parser.parse(content, "config.yml");
            assertThat(result)
                    .containsEntry("feature.dark-mode.enabled", "true")
                    .containsEntry("feature.checkout.v2", "false");
        }

        @Test
        @DisplayName("flattens nested YAML to dot-notation")
        void parseNestedYaml() {
            String content = "feature:\n  dark-mode:\n    enabled: true\n  checkout:\n    v2: false\n";
            Map<String, String> result = parser.parse(content, "config.yml");
            assertThat(result)
                    .containsEntry("feature.dark-mode.enabled", "true")
                    .containsEntry("feature.checkout.v2", "false");
        }

        @Test
        @DisplayName("flattens YAML lists to indexed keys")
        void parseYamlWithLists() {
            String content = "servers:\n  - alpha\n  - beta\n  - gamma\n";
            Map<String, String> result = parser.parse(content, "config.yml");
            assertThat(result)
                    .containsEntry("servers.0", "alpha")
                    .containsEntry("servers.1", "beta")
                    .containsEntry("servers.2", "gamma");
        }

        @Test
        @DisplayName("flattens nested maps inside YAML lists")
        void parseYamlWithNestedMapsInLists() {
            String content = "databases:\n  - host: db1.example.com\n    port: 5432\n  - host: db2.example.com\n    port: 5433\n";
            Map<String, String> result = parser.parse(content, "config.yml");
            assertThat(result)
                    .containsEntry("databases.0.host", "db1.example.com")
                    .containsEntry("databases.0.port", "5432")
                    .containsEntry("databases.1.host", "db2.example.com")
                    .containsEntry("databases.1.port", "5433");
        }

        @Test
        @DisplayName("returns empty map for empty YAML")
        void parseEmptyYaml() {
            assertThat(parser.parse("", "config.yml")).isEmpty();
            assertThat(parser.parse(null, "config.yml")).isEmpty();
        }

        @Test
        @DisplayName("returns empty map for non-map YAML root")
        void parseNonMapRootYaml() {
            assertThat(parser.parse("- item1\n- item2\n", "config.yml")).isEmpty();
        }
    }

    // -------------------------------------------------------------------------
    // JSON parsing
    // -------------------------------------------------------------------------

    @Nested
    @DisplayName("JSON parsing")
    class JsonParsing {

        @Test
        @DisplayName("parses flat JSON")
        void parseFlatJson() {
            String content = "{\"feature.dark-mode.enabled\": \"true\", \"timeout\": \"30\"}";
            Map<String, String> result = parser.parse(content, "config.json");
            assertThat(result)
                    .containsEntry("feature.dark-mode.enabled", "true")
                    .containsEntry("timeout", "30");
        }

        @Test
        @DisplayName("flattens nested JSON to dot-notation")
        void parseNestedJson() {
            String content = "{\"feature\": {\"checkout\": {\"v2\": true}}, \"timeout\": 30}";
            Map<String, String> result = parser.parse(content, "config.json");
            assertThat(result)
                    .containsEntry("feature.checkout.v2", "true")
                    .containsEntry("timeout", "30");
        }

        @Test
        @DisplayName("returns empty map for invalid JSON")
        void parseInvalidJson() {
            assertThat(parser.parse("not json at all", "config.json")).isEmpty();
        }
    }

    // -------------------------------------------------------------------------
    // Properties parsing
    // -------------------------------------------------------------------------

    @Nested
    @DisplayName(".properties parsing")
    class PropertiesParsing {

        @Test
        @DisplayName("parses standard .properties format")
        void parseProperties() {
            String content = "feature.dark-mode.enabled=true\nfeature.checkout.v2=false\ntimeout=30\n";
            Map<String, String> result = parser.parse(content, "config.properties");
            assertThat(result)
                    .containsEntry("feature.dark-mode.enabled", "true")
                    .containsEntry("feature.checkout.v2", "false")
                    .containsEntry("timeout", "30");
        }

        @Test
        @DisplayName("ignores comments in .properties")
        void ignoresComments() {
            String content = "# This is a comment\nkey=value\n";
            Map<String, String> result = parser.parse(content, "config.properties");
            assertThat(result).containsEntry("key", "value").doesNotContainKey("# This is a comment");
        }
    }

    // -------------------------------------------------------------------------
    // Strict parsing
    // -------------------------------------------------------------------------

    @Nested
    @DisplayName("Strict parsing")
    class StrictParsing {

        @ParameterizedTest
        @ValueSource(strings = {
                "{\"limit\":9} trailing text", "{\"limit\":9}}", "{\"limit\":9},", "{\"limit\":9} # note",
                "{\"limit\":9} {\"limit\":10}", "{\"limit\":9}\n{}", "{\"limit\":9} null", "{} []",
                "null", " null\n", "[]", "[{\"limit\":9}]", "\"text\"", "\"\"", "9", "true",
                "{", "{\"limit\":9", "{\"limit\":}", "{\"limit\":9,}"})
        @DisplayName("rejects JSON that is not exactly one complete object")
        void rejectsJson(String content) {
            assertRejected(content, "config.json", "invalid json");
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "null", "Null", "NULL", "~", "null\n", "# note\nnull # note\n", "--- null\n", "--- ~\n...\n",
                "!!null ''", "&root null", "---\n",
                "- limit\n", "[]", "text", "9", "true", "''",
                "limit: 9\n---\nlimit: 10\n", "null\n---\nlimit: 9\n", "limit: 9\n---\nnull\n",
                "limit: [9\n", "{limit: 9", "limit: \"9\n", "{limit: 9} trailing"})
        @DisplayName("rejects YAML that is not exactly one complete map")
        void rejectsYaml(String content) {
            assertRejected(content, "config.yml", "invalid yaml");
        }

        @Test
        @DisplayName("rejects an explicit null when the format is not known from the URI")
        void rejectsNullWithoutExtension() {
            assertRejected("null", "http://localhost/config", "invalid yaml");
        }

        @Test
        @DisplayName("rejects a malformed escape in .properties")
        void rejectsProperties() {
            assertRejected("limit=\\u00zz", "config.properties", "invalid properties");
        }

        @ParameterizedTest
        @ValueSource(strings = {"{\"limit\":9}", "{\"limit\":9} \t\r\n\n", "\n {\"limit\":9}\n"})
        @DisplayName("accepts whitespace around a JSON object")
        void acceptsJsonWhitespace(String content) {
            assertThat(parser.parseStrict(content, "config.json")).containsExactly(Map.entry("limit", "9"));
        }

        @ParameterizedTest
        @ValueSource(strings = {"limit: 9", "---\nlimit: 9\n...\n", "{limit: 9} # note\n", "limit: 9\nunset: null\n"})
        @DisplayName("accepts a single YAML map")
        void acceptsYamlMap(String content) {
            assertThat(parser.parseStrict(content, "config.yml")).containsExactly(Map.entry("limit", "9"));
        }

        @ParameterizedTest
        @ValueSource(strings = {"{}", "--- {}\n", "# note\n", "\n  # null\n# limit: 9\n", "", " \n"})
        @DisplayName("accepts YAML without a document, and an empty map, as no settings")
        void acceptsEmptyYaml(String content) {
            assertThat(parser.parseStrict(content, "config.yml")).isEmpty();
        }

        @Test
        @DisplayName("accepts an empty JSON object and comment-only .properties as no settings")
        void acceptsOtherEmptyDocuments() {
            assertThat(parser.parseStrict("{}\n", "config.json")).isEmpty();
            assertThat(parser.parseStrict("# note\n", "config.properties")).isEmpty();
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "{\"token\":\"s3cr3t\"} s3cr3t", "{\"token\":\"s3cr3t\"} \"s3cr3t\"", "{\"token\":\"s3cr3t\"} {\"s3cr3t\":1}"})
        @DisplayName("reports where the trailing JSON content is, but not what it is")
        void trailingContentIsNotQuoted(String content) {
            assertThatThrownBy(() -> parser.parseStrict(content, "config.json"))
                    .isInstanceOf(ConfigParseException.class)
                    .hasMessageContaining("invalid json at line 1, column ")
                    .hasMessageNotContaining("s3cr3t")
                    .hasNoCause();
        }

        private void assertRejected(String content, String uri, String message) {
            assertThatThrownBy(() -> parser.parseStrict(content, uri))
                    .isInstanceOf(ConfigParseException.class)
                    .hasMessageStartingWith(message)
                    .hasNoCause();
        }
    }

    // -------------------------------------------------------------------------
    // Format detection
    // -------------------------------------------------------------------------

    @Nested
    @DisplayName("Format detection")
    class FormatDetection {

        @Test
        @DisplayName("detects YAML from .yml extension")
        void detectYmlExtension() {
            assertThat(ConfigFormatParser.detectFormat("config.yml", null)).isEqualTo("yaml");
            assertThat(ConfigFormatParser.detectFormat("config.yaml", null)).isEqualTo("yaml");
        }

        @Test
        @DisplayName("detects JSON from .json extension")
        void detectJsonExtension() {
            assertThat(ConfigFormatParser.detectFormat("config.json", null)).isEqualTo("json");
        }

        @Test
        @DisplayName("detects properties from .properties extension")
        void detectPropertiesExtension() {
            assertThat(ConfigFormatParser.detectFormat("config.properties", null)).isEqualTo("properties");
        }

        @Test
        @DisplayName("falls back to content sniffing when no extension matches")
        void contentSniffing() {
            assertThat(ConfigFormatParser.detectFormat("config", "{\"key\":\"val\"}")).isEqualTo("json");
            assertThat(ConfigFormatParser.detectFormat("config", "key: value")).isEqualTo("yaml");
            assertThat(ConfigFormatParser.detectFormat("config", "key=value")).isEqualTo("properties");
        }

        @Test
        @DisplayName("defaults to yaml when format is ambiguous")
        void defaultsToYaml() {
            assertThat(ConfigFormatParser.detectFormat(null, null)).isEqualTo("yaml");
        }
    }
}
