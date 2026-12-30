package com.mymarz.source;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mymarz.core.Redaction;
import com.mymarz.core.SourceDocument;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.error.MarkedYAMLException;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;
import org.yaml.snakeyaml.nodes.Tag;

import java.io.IOException;
import java.io.StringReader;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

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

    /**
     * Parse config content, and keep what the flat settings do not tell about its structure.
     *
     * @param content raw file/response content
     * @param uri     source URI (used for format detection)
     * @return the settings that {@link #parseStrict} returns, together with their duplicates and entries without a value
     * @throws ConfigParseException as for {@link #parseStrict}
     * @since 0.1.3
     */
    public SourceDocument parseDocument(String content, String uri) {
        Map<String, String> settings = parseStrict(content, uri);
        return settings instanceof ParsedSettings parsed
                ? new SourceDocument(parsed, parsed.duplicates, parsed.valueless)
                : new SourceDocument(settings, Set.of(), Set.of());
    }

    /** The settings of a nested document. If two entries have the same key, the last one is used. */
    private static final class ParsedSettings extends LinkedHashMap<String, String> {
        private static final long serialVersionUID = 1L;
        private final HashSet<String> duplicates = new HashSet<>();
        private final HashSet<String> valueless = new HashSet<>();

        void add(String key, Object value) {
            if (value == null) valueless.add(key);
            else if (put(key, String.valueOf(value)) != null) duplicates.add(key);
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
        ParsedSettings result = new ParsedSettings();
        flatten("", (Map<?, ?>) loaded, result);
        findDuplicates("", yaml.compose(new StringReader(content)), result.duplicates);
        return result;
    }

    private Map<String, String> parseJson(String content) throws Exception {
        Map<String, Object> raw = JSON_MAPPER.readValue(
                content, new TypeReference<Map<String, Object>>() {});
        if (raw == null) {
            throw new ConfigParseException("invalid json: the document root is not a map");
        }
        ParsedSettings result = new ParsedSettings();
        flatten("", raw, result);
        try (JsonParser tokens = JSON_MAPPER.createParser(content)) {
            tokens.nextToken();
            findDuplicates("", tokens, result.duplicates);
        }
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
    private void flatten(String prefix, Map<?, ?> map, ParsedSettings result) {
        if (map.isEmpty() && !prefix.isEmpty()) result.add(prefix, null);
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String key = prefix.isEmpty()
                    ? String.valueOf(entry.getKey())
                    : prefix + "." + entry.getKey();
            Object value = entry.getValue();
            if (value instanceof Map) {
                flatten(key, (Map<?, ?>) value, result);
            } else if (value instanceof java.util.List<?> list) {
                flattenList(key, list, result);
            } else {
                result.add(key, value);
            }
        }
    }

    private void flattenList(String prefix, java.util.List<?> list, ParsedSettings result) {
        if (list.isEmpty()) result.add(prefix, null);
        for (int i = 0; i < list.size(); i++) {
            String key = prefix + "." + i;
            Object item = list.get(i);
            if (item instanceof Map) {
                flatten(key, (Map<?, ?>) item, result);
            } else if (item instanceof java.util.List<?> nested) {
                flattenList(key, nested, result);
            } else {
                result.add(key, item);
            }
        }
    }

    /** Collect the keys that a map has more than once. The parser uses the last one without saying so. */
    private static void findDuplicates(String prefix, Node node, Set<String> duplicates) {
        if (node instanceof MappingNode map) {
            Set<String> names = new HashSet<>();
            for (NodeTuple entry : map.getValue()) {
                if (!(entry.getKeyNode() instanceof ScalarNode name)) continue;
                String key = prefix + name.getValue();
                if (!names.add(key) && !name.getTag().equals(Tag.MERGE)) duplicates.add(key);
                findDuplicates(key + ".", entry.getValueNode(), duplicates);
            }
        } else if (node instanceof SequenceNode list) {
            for (int i = 0; i < list.getValue().size(); i++) {
                findDuplicates(prefix + i + ".", list.getValue().get(i), duplicates);
            }
        }
    }

    /** The same for JSON, from the current token to the end of its value. */
    private static void findDuplicates(String prefix, JsonParser tokens, Set<String> duplicates) throws IOException {
        if (tokens.currentToken() == JsonToken.START_OBJECT) {
            Set<String> names = new HashSet<>();
            while (tokens.nextToken() != JsonToken.END_OBJECT) {
                String key = prefix + tokens.currentName();
                if (!names.add(key)) duplicates.add(key);
                tokens.nextToken();
                findDuplicates(key + ".", tokens, duplicates);
            }
        } else if (tokens.currentToken() == JsonToken.START_ARRAY) {
            for (int i = 0; tokens.nextToken() != JsonToken.END_ARRAY; i++) {
                findDuplicates(prefix + i + ".", tokens, duplicates);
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
