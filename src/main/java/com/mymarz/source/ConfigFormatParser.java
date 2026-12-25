package com.mymarz.source;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mymarz.core.Redaction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.error.MarkedYAMLException;

import java.io.StringReader;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

/**
 * Parses configuration content (YAML, JSON, .properties) into a
 * flattened {@code Map<String, String>} using dot-notation keys.
 *
 * <p>Format is detected from the URI file extension first, then by
 * content sniffing if no extension is present.</p>
 *
 * @since 1.0.0
 */
public class ConfigFormatParser {

    private static final Logger log = LoggerFactory.getLogger(ConfigFormatParser.class);
    private static final ObjectMapper JSON_MAPPER = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS); // by default it stops after the first value

    /**
     * Parse config content into a flat key-value map.
     *
     * @param content raw file/response content
     * @param uri     source URI (used for format detection)
     * @return flattened dot-notation key-value map; empty map on error
     * @deprecated an empty result can mean "no settings" or "broken document". Use
     *             {@link #parseStrict} and keep the previous settings when it throws.
     */
    @Deprecated(since = "0.1.3")
    public Map<String, String> parse(String content, String uri) {
        try {
            return parseStrict(content, uri);
        } catch (ConfigParseException e) {
            log.error("Failed to parse config from '{}': {}", Redaction.uri(uri), e.getMessage());
            return Collections.emptyMap();
        }
    }

    /**
     * Parse config content into a flat key-value map, or fail.
     *
     * <p>A blank document, a document with only comments and an empty map are valid and have
     * no settings. A syntax error, content after the document, or a root that is not a map
     * (including an explicit null) is a failure.</p>
     *
     * @param content raw file/response content
     * @param uri     source URI (used for format detection)
     * @return flattened dot-notation key-value map
     * @throws ConfigParseException if the document is not valid configuration; the message
     *                              does not quote the document
     */
    public Map<String, String> parseStrict(String content, String uri) {
        if (content == null || content.isBlank()) {
            return Collections.emptyMap();
        }
        String format = detectFormat(uri, content);
        try {
            return switch (format) {
                case "json"       -> parseJson(content);
                case "properties" -> parseProperties(content);
                default           -> parseYaml(content);
            };
        } catch (ConfigParseException e) {
            throw e;
        } catch (Exception | StackOverflowError e) { // the latter from a self-referencing YAML anchor
            throw new ConfigParseException("invalid " + format + position(e));
        }
    }

    private static String position(Throwable e) {
        if (e instanceof MarkedYAMLException yaml && yaml.getProblemMark() != null) {
            return " at line " + (yaml.getProblemMark().getLine() + 1)
                    + ", column " + (yaml.getProblemMark().getColumn() + 1);
        }
        if (e instanceof JsonProcessingException json && json.getLocation() != null) {
            return " at line " + json.getLocation().getLineNr()
                    + ", column " + json.getLocation().getColumnNr();
        }
        return "";
    }

    // -------------------------------------------------------------------------
    // Format parsers
    // -------------------------------------------------------------------------

    private Map<String, String> parseYaml(String content) {
        Yaml yaml = new Yaml();
        Object loaded = yaml.load(content);
        // load() returns null both without a document and for a null root; compose() tells them apart.
        if (loaded == null && yaml.compose(new StringReader(content)) == null) {
            return Collections.emptyMap(); // only comments
        }
        if (!(loaded instanceof Map)) {
            throw new ConfigParseException("invalid yaml: the document root is not a map");
        }
        Map<String, String> result = new LinkedHashMap<>();
        flatten("", (Map<?, ?>) loaded, result);
        return result;
    }

    private Map<String, String> parseJson(String content) throws Exception {
        Map<String, Object> raw = JSON_MAPPER.readValue(
                content, new TypeReference<Map<String, Object>>() {});
        if (raw == null) {
            throw new ConfigParseException("invalid json: the document root is not a map");
        }
        Map<String, String> result = new LinkedHashMap<>();
        flatten("", raw, result);
        return result;
    }

    private Map<String, String> parseProperties(String content) throws Exception {
        Properties props = new Properties();
        props.load(new StringReader(content));
        Map<String, String> result = new LinkedHashMap<>();
        for (String key : props.stringPropertyNames()) {
            result.put(key, props.getProperty(key));
        }
        return result;
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private void flatten(String prefix, Map<?, ?> map, Map<String, String> result) {
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String key = prefix.isEmpty()
                    ? String.valueOf(entry.getKey())
                    : prefix + "." + entry.getKey();
            Object value = entry.getValue();
            if (value instanceof Map) {
                flatten(key, (Map<?, ?>) value, result);
            } else if (value instanceof java.util.List<?> list) {
                flattenList(key, list, result);
            } else if (value != null) {
                result.put(key, String.valueOf(value));
            }
        }
    }

    private void flattenList(String prefix, java.util.List<?> list, Map<String, String> result) {
        for (int i = 0; i < list.size(); i++) {
            String key = prefix + "." + i;
            Object item = list.get(i);
            if (item instanceof Map) {
                flatten(key, (Map<?, ?>) item, result);
            } else if (item instanceof java.util.List<?> nested) {
                flattenList(key, nested, result);
            } else if (item != null) {
                result.put(key, String.valueOf(item));
            }
        }
    }

    /**
     * Detect config format from URI extension, falling back to content sniffing.
     */
    static String detectFormat(String uri, String content) {
        if (uri != null) {
            String lower = uri.toLowerCase();
            if (lower.endsWith(".yml") || lower.endsWith(".yaml")) return "yaml";
            if (lower.endsWith(".json"))                           return "json";
            if (lower.endsWith(".properties"))                     return "properties";
        }
        // Content sniffing
        if (content != null) {
            String trimmed = content.trim();
            if (trimmed.startsWith("{"))              return "json";
            if (trimmed.contains(": ") || trimmed.contains(":\n")) return "yaml";
            if (trimmed.contains("="))               return "properties";
        }
        return "yaml"; // safe default
    }
}
