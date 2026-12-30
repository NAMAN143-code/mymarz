package com.mymarz.platform;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.mymarz.autoconfigure.MarzProperties;
import com.mymarz.core.FieldBinding;
import com.mymarz.core.MarzRegistry;
import com.mymarz.type.TypeCoercer;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** How REGISTER and HEARTBEAT represent values. Every message is read by a parser that accepts only standard JSON. */
class ReportedValuesTest {

    private static final String SOURCE = "file:///a.yml";
    private static final String SOURCE_ID = "file:/a.yml";
    private static final ObjectMapper STRICT = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    static class Rates extends LinkedHashMap<Integer, Double> {}

    static class Settings {
        volatile double rate = 1.5;
        volatile float ratio = 1.5f;
        volatile int[] ports = {1};
        volatile double[] weights = {1};
        volatile String[] names = {"a"};
        volatile int[][] matrix = {{1}};
        volatile String text = "a";
        volatile Rates[] rates = {};
        volatile char[] symbols = {'a'};
        volatile int sibling = 5;
    }

    private final MarzRegistry registry = new MarzRegistry(e -> { }, new TypeCoercer());
    private final Queue<String> sent = new ArrayDeque<>();
    private final MarzProperties.Platform config = new MarzProperties.Platform();
    private final RegistrationHandler handler = new RegistrationHandler(registry, new PlatformAgent(config, List.of()) {
        @Override public boolean isConnected() { return true; }
        @Override public boolean send(String message) { return sent.add(message); }
    }, config, "app", "test");

    private void bind(Settings bean, String name, boolean sensitive) throws Exception {
        Field field = Settings.class.getDeclaredField(name);
        field.setAccessible(true);
        registry.register(name, new FieldBinding(bean, "Settings", name, field,
                new AtomicReference<>(field.get(bean)), field.getType(), name, SOURCE, sensitive));
    }

    /** Two beans that read the setting, and one that reads another. */
    private void bindShared(String name, boolean sensitive) throws Exception {
        bind(new Settings(), name, false);
        bind(new Settings(), name, sensitive);
        bind(new Settings(), "sibling", false);
    }

    /** The values and agreements that one message reports by key, and the unsupported keys. */
    private record Report(Map<String, JsonNode> values, Map<String, String> agreement, Set<String> unsupported) {}

    private Report register() throws Exception {
        handler.sendRegister();
        var report = new Report(new HashMap<>(), new HashMap<>(), new HashSet<>());
        JsonNode message = STRICT.readTree(sent.remove());
        assertThat(message.path("type").asText()).isEqualTo("REGISTER");
        assertThat(message.path("fieldCount").asInt()).isEqualTo(message.path("fields").size());
        for (JsonNode field : message.path("fields")) {
            String key = field.path("key").asText();
            if (field.has("currentValue")) report.values.put(key, field.get("currentValue"));
            if (field.has("agreement")) report.agreement.put(key, field.get("agreement").asText());
            if (field.path("unsupported").booleanValue()) report.unsupported.add(key);
        }
        return report;
    }

    private Report heartbeat() throws Exception {
        handler.sendHeartbeat();
        var report = new Report(new HashMap<>(), new HashMap<>(), new HashSet<>());
        JsonNode message = STRICT.readTree(sent.remove());
        assertThat(message.path("type").asText()).isEqualTo("HEARTBEAT");
        message.path("values").fields().forEachRemaining(e -> report.values.put(e.getKey(), e.getValue()));
        message.path("agreement").fields().forEachRemaining(e -> report.agreement.put(e.getKey(), e.getValue().asText()));
        message.path("unsupported").forEach(key -> report.unsupported.add(key.textValue()));
        return report;
    }

    private void assertReported(String key, String json) throws Exception {
        for (Report report : List.of(register(), heartbeat())) {
            assertThat(report.values).containsOnly(
                    Map.entry(key, STRICT.readTree(json)), Map.entry("sibling", STRICT.readTree("5")));
            assertThat(report.agreement).isEmpty();
            assertThat(report.unsupported).isEmpty();
        }
    }

    private static Stream<Arguments> values() {
        return Stream.of(
                Arguments.of("rate", "NaN", "\"NaN\""),
                Arguments.of("rate", "Infinity", "\"Infinity\""),
                Arguments.of("rate", "-Infinity", "\"-Infinity\""),
                Arguments.of("ratio", "\"NaN\"", "\"NaN\""),
                Arguments.of("ratio", "\"-Infinity\"", "\"-Infinity\""),
                Arguments.of("rate", "-0.0", "-0.0"),
                Arguments.of("rate", "1e300", "1.0E300"),
                Arguments.of("rate", "1e-7", "1.0E-7"),
                Arguments.of("ports", "[1, 2]", "[1,2]"),
                Arguments.of("ports", "[]", "[]"),
                Arguments.of("weights", "[0.5, \"NaN\", \"-Infinity\"]", "[0.5,\"NaN\",\"-Infinity\"]"),
                Arguments.of("names", "[\"a\\\"b\\\\c\", null, \"\\u0001\"]", "[\"a\\\"b\\\\c\",null,\"\\u0001\"]"),
                Arguments.of("matrix", "[[1, 2], [], null]", "[[1,2],[],null]"),
                Arguments.of("rates", "[{\"10\": 1.5, \"-2\": \"NaN\"}, {}]", "[{\"10\":1.5,\"-2\":\"NaN\"},{}]"),
                Arguments.of("symbols", "\"a\uD83D\uDE80\"", "\"a\uD83D\uDE80\""),
                Arguments.of("symbols", "\"\"", "\"\""),
                Arguments.of("text", "\b\f\u0000\u001f\t\r\n\"\\/\u00e9", "\"\\b\\f\\u0000\\u001f\\t\\r\\n\\\"\\\\/\u00e9\""));
    }

    @ParameterizedTest(name = "{0}: {2}")
    @MethodSource("values")
    @DisplayName("a value that the fields share is valid JSON in both messages, and so is the rest")
    void sharedValue(String key, String raw, String json) throws Exception {
        bindShared(key, false);
        registry.onSourceChange(SOURCE_ID, Map.of(key, raw));
        assertReported(key, json);
    }

    @ParameterizedTest
    @ValueSource(strings = {"NaN", "Infinity", "-Infinity"})
    @DisplayName("an ordinary number is reported as a number again after a non-finite one")
    void recovery(String raw) throws Exception {
        bindShared("rate", false);
        registry.onSourceChange(SOURCE_ID, Map.of("rate", raw));
        assertReported("rate", "\"" + raw + "\"");
        registry.onSourceChange(SOURCE_ID, Map.of("rate", "7.5"));
        assertReported("rate", "7.5");
    }

    @ParameterizedTest
    @MethodSource("values")
    @DisplayName("a sensitive value is masked, whatever its type")
    void sensitive(String key, String raw, String json) throws Exception {
        bindShared(key, true);
        registry.onSourceChange(SOURCE_ID, Map.of(key, raw));
        assertReported(key, "\"***\"");
    }

    private void hold(Object value, boolean sensitive) {
        registry.register("held", new FieldBinding(new Object(), "Bean", "field", null, new AtomicReference<>(value),
                value == null ? Object.class : value.getClass(), "held", SOURCE, sensitive));
    }

    private static Stream<Arguments> withoutCommonValue() {
        return Stream.of(
                Arguments.of("MIXED", Double.NaN, 3.0),
                Arguments.of("MIXED", Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY),
                Arguments.of("MIXED", new int[] {1, 2}, new int[] {2, 1}),
                Arguments.of("MIXED", null, new int[] {1}),
                Arguments.of("UNKNOWN", Double.NaN, "NaN"),
                Arguments.of("UNKNOWN", new int[] {1}, new long[] {1}));
    }

    @ParameterizedTest(name = "{0}: {1}, {2}")
    @MethodSource("withoutCommonValue")
    @DisplayName("fields without a common value report no value, and do not affect another setting")
    void withoutCommonValue(String agreement, Object first, Object second) throws Exception {
        hold(first, false);
        hold(second, false);
        bind(new Settings(), "sibling", false);
        for (Report report : List.of(register(), heartbeat())) {
            assertThat(report.values).containsOnly(Map.entry("sibling", STRICT.readTree("5")));
            assertThat(report.agreement).containsOnly(Map.entry("held", agreement));
        }

        hold(first, true);
        for (Report report : List.of(register(), heartbeat())) {
            assertThat(report.values).containsEntry("held", STRICT.readTree("\"***\"")).containsKey("sibling");
            assertThat(report.agreement).containsOnly(Map.entry("held", agreement));
        }
    }

    @Test
    @DisplayName("a common null is null, not text or a missing value")
    void commonNull() throws Exception {
        hold(null, false);
        hold(null, false);
        bind(new Settings(), "sibling", false);
        assertReported("held", "null");
    }

    /** A number of the application, whose text is not a JSON number. */
    static class Fraction extends Number {
        @Override public int intValue() { return 0; }
        @Override public long longValue() { return 0; }
        @Override public float floatValue() { return 0.5f; }
        @Override public double doubleValue() { return 0.5; }
        @Override public String toString() { return "1/2"; }
    }

    private static Stream<Arguments> otherNumbers() {
        return Stream.of(
                Arguments.of(new BigDecimal("1E+400"), "1E+400"),
                Arguments.of(Long.MIN_VALUE, "-9223372036854775808"),
                Arguments.of(new Fraction(), "\"1/2\""));
    }

    @ParameterizedTest(name = "{1}")
    @MethodSource("otherNumbers")
    @DisplayName("only text that is a JSON number is written without quotes")
    void otherNumbers(Object value, String json) throws Exception {
        hold(value, false);
        handler.sendHeartbeat();
        assertThat(sent.peek()).contains("\"values\":{\"held\":" + json + "}");
        assertThat(heartbeat()).isNotNull();
    }

    /** Each call returns the next text. */
    static class Changing extends Number {
        private final Queue<String> texts;
        Changing(String... texts) { this.texts = new ArrayDeque<>(List.of(texts)); }
        @Override public int intValue() { return 0; }
        @Override public long longValue() { return 0; }
        @Override public float floatValue() { return 0; }
        @Override public double doubleValue() { return 0; }
        @Override public String toString() { return texts.remove(); }
    }

    @Test
    @DisplayName("a number is read once for each message, so it cannot change between the check and the output")
    void changingNumber() throws Exception {
        hold(new Changing("7.5", "NaN"), false);
        assertThat(register().values).containsEntry("held", STRICT.readTree("7.5"));
        assertThat(heartbeat().values).containsEntry("held", STRICT.readTree("\"NaN\""));
    }

    enum Region { EU { @Override public String toString() { return "Europe"; } } }

    @Test
    @DisplayName("text, integer and enum keys of a map become names")
    void mapKeys() throws Exception {
        Map<Object, Object> map = new LinkedHashMap<>();
        map.put("a\"b", 1);
        map.put(-3L, List.of(true));
        map.put(Region.EU, null);
        hold(map, false);
        bind(new Settings(), "sibling", false);
        assertReported("held", "{\"a\\\"b\":1,\"-3\":[true],\"EU\":null}");
    }

    private interface Text { String get(); }

    private static Object withText(Text text) {
        return new Object() {
            @Override public String toString() { return text.get(); }
        };
    }

    private static List<Object> containsItself() {
        List<Object> list = new ArrayList<>();
        list.add(list);
        return list;
    }

    private static Map<Object, Object> nullKey() {
        Map<Object, Object> map = new HashMap<>();
        map.put(null, 1);
        return map;
    }

    private static Stream<Arguments> unsupportedValues() {
        return Stream.of(
                Arguments.of("half of a pair", "marker\uD83D"),
                Arguments.of("half of a pair in an array", new char[] {'\uDE80', 'a'}),
                Arguments.of("a pair in two elements", new Character[] {'\uD83D', '\uDE80'}),
                Arguments.of("half of a pair in a key", Map.of("marker\uD83D", 1)),
                Arguments.of("keys with the same text", Map.of(1, "marker", "1", "marker")),
                Arguments.of("key of another type", Map.of(1.5, "marker")),
                Arguments.of("null key", nullKey()),
                Arguments.of("nested without end", containsItself()),
                Arguments.of("no text", withText(() -> null)),
                Arguments.of("failing text", withText(() -> { throw new IllegalStateException("marker"); })),
                Arguments.of("failing assertion", withText(() -> { throw new AssertionError("marker"); })),
                Arguments.of("missing class", withText(() -> { throw new NoClassDefFoundError("marker"); })));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("unsupportedValues")
    @ExtendWith(OutputCaptureExtension.class)
    @DisplayName("a value without a representation is named and left out, and logged once without its content")
    void unsupported(String name, Object value, CapturedOutput output) throws Exception {
        hold(value, false);
        bind(new Settings(), "sibling", false);
        for (int i = 0; i < 2; i++) {
            for (Report report : List.of(register(), heartbeat())) {
                assertThat(report.values).containsOnly(Map.entry("sibling", STRICT.readTree("5")));
                assertThat(report.agreement).isEmpty();
                assertThat(report.unsupported).containsExactly("held");
            }
        }
        assertThat(output.getAll().split("'held' cannot be sent", -1)).hasSize(2);
        assertThat(output).doesNotContain("marker");

        registry.clear();
        hold(1, false);
        bind(new Settings(), "sibling", false);
        assertReported("held", "1");
        hold(value, false);
        assertThat(heartbeat().unsupported).as("fields that do not agree have no value to represent").isEmpty();
    }

    @Test
    @DisplayName("a sensitive value is masked without being looked at")
    void sensitiveIsNotRead() throws Exception {
        AtomicInteger reads = new AtomicInteger();
        hold(withText(() -> "marker" + reads.incrementAndGet()), true);
        bind(new Settings(), "sibling", false);
        assertReported("held", "\"***\"");
        assertThat(reads).hasValue(0);
    }

    private void bindNamed(String key, Object value, boolean sensitive) {
        registry.register(key, new FieldBinding(new Object(), "Bean", "field", null, new AtomicReference<>(value),
                value.getClass(), key, SOURCE, sensitive));
    }

    @ParameterizedTest(name = "broken name first: {0}")
    @ValueSource(booleans = {true, false})
    @ExtendWith(OutputCaptureExtension.class)
    @DisplayName("a name with half of a surrogate pair is not reported, and is not mistaken for another setting")
    void names(boolean brokenFirst, CapturedOutput output) throws Exception {
        if (!brokenFirst) bindNamed("key\uFFFD", 7, false);
        // One of each kind of entry: a value, a masked value, a disagreement, and a value that cannot be sent
        bindNamed("key\uD83D", 6, false);
        bindNamed("key\uDE80", "hidden", true);
        bindNamed("\uD83Dkey", 1, false);
        bindNamed("\uD83Dkey", 2, false);
        bindNamed("\uDE80key", "\uD83D", false);
        if (brokenFirst) bindNamed("key\uFFFD", 7, false);
        bindNamed("key\uD83D\uDE80", 8, false);
        bindNamed("secret", "hidden", true);

        for (int i = 0; i < 2; i++) {
            for (Report report : List.of(register(), heartbeat())) {
                assertThat(report.values).isEqualTo(Map.of("key\uFFFD", STRICT.readTree("7"),
                        "key\uD83D\uDE80", STRICT.readTree("8"), "secret", STRICT.readTree("\"***\"")));
                assertThat(report.agreement).isEmpty();
                assertThat(report.unsupported).isEmpty();
            }
        }
        assertThat(output.getAll().split("its key contains half", -1)).as("logged once for each name").hasSize(5);
        assertThat(output).doesNotContain("hidden");
    }

    @Test
    @DisplayName("heartbeats start although registering failed")
    void heartbeatWithoutRegistration() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        config.setHeartbeatIntervalMs(5000);
        var failing = new RegistrationHandler(registry, new PlatformAgent(config, List.of()) {
            @Override public boolean isConnected() { return true; }
            @Override public boolean send(String message) {
                if (attempts.incrementAndGet() == 1) throw new IllegalStateException();
                return sent.add(message);
            }
        }, config, "app", "test");
        assertThatThrownBy(failing::onConnect).isInstanceOf(IllegalStateException.class);
        try {
            Awaitility.await().atMost(20, TimeUnit.SECONDS).until(() -> attempts.get() > 1);
        } finally {
            failing.onDisconnect();
        }
        assertThat(heartbeat()).isNotNull();
    }
}
