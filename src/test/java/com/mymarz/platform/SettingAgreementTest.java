package com.mymarz.platform;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mymarz.autoconfigure.MarzProperties;
import com.mymarz.core.FieldBinding;
import com.mymarz.core.MarzEvent;
import com.mymarz.core.MarzRegistry;
import com.mymarz.core.MarzRegistry.SettingId;
import com.mymarz.core.SettingState;
import com.mymarz.core.SettingState.Agreement;
import com.mymarz.type.NumericRange;
import com.mymarz.type.TypeCoercer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** What the registry and the platform messages say about a setting whose fields do or do not agree. */
@Timeout(30)
class SettingAgreementTest {

    private static final String KEY = "limit";
    private static final String SOURCE = "file:///a.yml";
    private static final SettingId SETTING = new SettingId("file:/a.yml", KEY);
    private static final TypeCoercer COERCER = new TypeCoercer();

    static class Holder {
        volatile int limit = 3;
    }

    static class NoEquals {}

    record Pair(int left, String right) {}

    /** Not equal to anything, or fails when it is compared. */
    record Broken(boolean fails) {
        @Override
        public boolean equals(Object other) {
            if (fails) throw new IllegalStateException("synthetic");
            return other instanceof Broken broken && broken.fails;
        }

        @Override
        public int hashCode() { return 0; }
    }

    private final List<MarzEvent> events = new ArrayList<>();
    private final MarzRegistry registry = new MarzRegistry(e -> events.add((MarzEvent) e), COERCER);
    private final BlockingQueue<String> sent = new LinkedBlockingQueue<>();
    private final MarzProperties.Platform config = new MarzProperties.Platform() {
        @Override public long getHeartbeatIntervalMs() { return 10; } // less than an application can configure
    };
    private final RegistrationHandler handler = new RegistrationHandler(registry, new PlatformAgent(config, List.of()) {
        @Override public boolean isConnected() { return true; }
        @Override public boolean send(String message) { return sent.add(message); }
    }, config, "app", "test");


    private Holder bind(String max, String source, boolean sensitive) throws Exception {
        Holder holder = new Holder();
        Field field = Holder.class.getDeclaredField("limit");
        field.setAccessible(true);
        registry.register(KEY, new FieldBinding(holder, "Holder", KEY, field,
                new AtomicReference<>(holder.limit), int.class, KEY, source, sensitive, "", source,
                NumericRange.of("", max, int.class, COERCER)));
        return holder;
    }

    private static void hold(MarzRegistry registry, Class<?> type, Object value) {
        registry.register(KEY, new FieldBinding(new Object(), "Bean", "field", null,
                new AtomicReference<>(value), type, KEY, SOURCE, false));
    }

    private JsonNode send(String type) throws Exception {
        if (type.equals("REGISTER")) handler.sendRegister();
        else handler.sendHeartbeat();
        JsonNode message = new ObjectMapper().readTree(sent.remove());
        assertThat(message.path("type").asText()).isEqualTo(type);
        return message;
    }

    private JsonNode registered() throws Exception {
        JsonNode fields = send("REGISTER").path("fields");
        assertThat(fields).hasSize(1);
        return fields.get(0);
    }

    private void assertAgreed(int value, int bindings) throws Exception {
        assertThat(registry.getSettingStates())
                .containsOnly(Map.entry(SETTING, new SettingState(Agreement.AGREED, value, false, bindings, List.of("int"))));
        var legacy = new MarzRegistry.FieldStateSnapshot(value, false, bindings, "int");
        assertThat(registry.getSettingSnapshots()).containsOnly(Map.entry(SETTING, legacy));
        assertThat(registry.getStateSnapshot()).containsOnly(Map.entry(KEY, legacy));

        JsonNode field = registered();
        assertThat(field.path("currentValue").asInt()).isEqualTo(value);
        assertThat(field.path("bindingCount").asInt()).isEqualTo(bindings);
        assertThat(field.has("agreement")).isFalse();
        JsonNode heartbeat = send("HEARTBEAT");
        assertThat(heartbeat.path("values").path(KEY).asInt()).isEqualTo(value);
        assertThat(heartbeat.has("agreement")).isFalse();
    }

    private void assertMixed() throws Exception {
        assertThat(registry.getSettingStates())
                .containsOnly(Map.entry(SETTING, new SettingState(Agreement.MIXED, null, false, 2, List.of("int"))));
        assertThat(registry.getSettingSnapshots()).isEmpty();
        assertThat(registry.getStateSnapshot()).isEmpty();

        JsonNode field = registered();
        assertThat(field.has("currentValue")).isFalse();
        assertThat(field.path("agreement").asText()).isEqualTo("MIXED");
        assertThat(field.path("type").asText()).isEqualTo("int");
        assertThat(field.path("bindingCount").asInt()).isEqualTo(2);
        JsonNode heartbeat = send("HEARTBEAT");
        assertThat(heartbeat.path("values")).isEmpty();
        assertThat(heartbeat.path("agreement")).hasSize(1);
        assertThat(heartbeat.path("agreement").path(KEY).asText()).isEqualTo("MIXED");
    }

    @ParameterizedTest(name = "stricter field first: {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("a partly rejected value is reported as mixed until all fields agree again")
    void partialUpdate(boolean strictFirst) throws Exception {
        Holder first = bind(strictFirst ? "10" : "100", SOURCE, false);
        Holder second = bind(strictFirst ? "100" : "10", SOURCE, false);
        assertAgreed(3, 2);

        assertThat(registry.onSourceChange(SOURCE, Map.of(KEY, "50"))).containsExactly(KEY);
        assertThat(List.of(first.limit, second.limit)).containsExactlyInAnyOrder(3, 50);
        assertMixed();
        assertMixed(); // reporting changes nothing

        assertThat(registry.onSourceChange(SOURCE, Map.of(KEY, "many"))).containsExactly(KEY);
        assertMixed();
        assertThat(events).hasSize(4); // one change, three rejections

        assertThat(registry.onSourceChange(SOURCE, Map.of(KEY, "7"))).isEmpty();
        assertAgreed(7, 2);
        assertThat(events).hasSize(6);
    }

    @ParameterizedTest(name = "stricter field first: {0}, stricter field removed: {1}")
    @MethodSource("booleanPairs")
    @DisplayName("after one of two different fields is removed, the value of the other one is reported")
    void survivor(boolean strictFirst, boolean strictRemoved) throws Exception {
        Holder first = bind(strictFirst ? "10" : "100", SOURCE, false);
        Holder second = bind(strictFirst ? "100" : "10", SOURCE, false);
        registry.onSourceChange(SOURCE, Map.of(KEY, "50"));

        registry.unregister(strictFirst == strictRemoved ? first : second);

        assertAgreed(strictRemoved ? 50 : 3, 1);
    }

    private static Stream<Arguments> booleanPairs() {
        return Stream.of(true, false).flatMap(a -> Stream.of(true, false).map(b -> Arguments.of(a, b)));
    }

    @ParameterizedTest(name = "sensitive field first: {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("a sensitive setting stays masked, and only its agreement is reported")
    void sensitive(boolean sensitiveFirst) throws Exception {
        bind(sensitiveFirst ? "1000" : "99999", SOURCE, sensitiveFirst);
        Holder other = bind(sensitiveFirst ? "99999" : "1000", SOURCE, !sensitiveFirst);
        registry.onSourceChange(SOURCE, Map.of(KEY, "73519"));

        SettingState state = registry.getSettingStates().get(SETTING);
        assertThat(state.agreement()).isEqualTo(Agreement.MIXED);
        assertThat(state.sensitive()).isTrue();
        assertThat(registry.getSettingSnapshots()).isEmpty();
        JsonNode field = registered();
        assertThat(field.path("currentValue").asText()).isEqualTo("***");
        assertThat(field.path("agreement").asText()).isEqualTo("MIXED");
        JsonNode heartbeat = send("HEARTBEAT");
        assertThat(heartbeat.path("values").path(KEY).asText()).isEqualTo("***");
        assertThat(heartbeat.path("agreement").path(KEY).asText()).isEqualTo("MIXED");
        assertThat(field + " " + heartbeat).doesNotContain("73519");

        // Also after one field is gone, whichever it is
        registry.unregister(other);
        assertThat(registry.getSettingStates().get(SETTING).toString()).contains("***").doesNotContain("73519", "=3");
        assertThat(registered().path("currentValue").asText()).isEqualTo("***");
    }

    @ParameterizedTest(name = "mixed source first: {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("a key with two sources is reported for each source, and never by key")
    void twoSources(boolean mixedFirst) throws Exception {
        if (!mixedFirst) bind("100", "file:///b.yml", false);
        bind("10", SOURCE, false);
        bind("100", SOURCE, false);
        if (mixedFirst) bind("100", "file:///b.yml", false);
        registry.onSourceChange(SOURCE, Map.of(KEY, "50"));

        assertThat(registry.getSettingStates()).hasSize(2);
        assertThat(registry.getSettingSnapshots()).containsOnlyKeys(new SettingId("file:/b.yml", KEY));
        assertThat(registry.getStateSnapshot()).isEmpty();
        assertThat(registry.getSettingStatesByKey()).isEmpty();
        JsonNode heartbeat = send("HEARTBEAT");
        assertThat(heartbeat.path("values")).isEmpty();
        assertThat(heartbeat.has("agreement")).isFalse();
        for (JsonNode field : send("REGISTER").path("fields")) {
            boolean mixed = field.path("sourceUri").asText().endsWith("a.yml");
            assertThat(field.has("currentValue")).isEqualTo(!mixed);
            assertThat(field.has("agreement")).isEqualTo(mixed);
        }
    }

    @ParameterizedTest(name = "platform field first: {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("the reported source does not depend on the order of fields that declare it differently")
    void declaredSource(boolean platformFirst) throws Exception {
        for (String declared : platformFirst ? List.of("platform://marz", SOURCE) : List.of(SOURCE, "platform://marz")) {
            registry.register(KEY, new FieldBinding(new Object(), "Bean", "field", null,
                    new AtomicReference<>(3), int.class, KEY, declared, false, "", SOURCE));
        }
        assertThat(registered().path("sourceUri").asText()).isEqualTo("platform://marz");
    }

    // ── Comparison ──────────────────────────────────────────────────

    private static List<Object> values(Object... values) {
        return Arrays.asList(values);
    }

    private static Stream<Arguments> comparisons() {
        Object same = new NoEquals();
        return Stream.of(
                Arguments.of(Agreement.AGREED, values(3)),
                Arguments.of(Agreement.AGREED, values(null, null)),
                Arguments.of(Agreement.AGREED, values(3, 3L, 3.0, 3.0f, (short) 3, (byte) 3)),
                Arguments.of(Agreement.AGREED, values(100, new BigDecimal("1E+2"), new BigInteger("100"))),
                Arguments.of(Agreement.AGREED, values(Double.NaN, Double.NaN)),
                Arguments.of(Agreement.AGREED, values("a", new String("a"))),
                Arguments.of(Agreement.AGREED, values(new int[] {1, 2}, new int[] {1, 2})),
                Arguments.of(Agreement.AGREED, values(new String[] {"a"}, new String[] {"a"})),
                Arguments.of(Agreement.AGREED, values(new Pair(1, "a"), new Pair(1, "a"))),
                Arguments.of(Agreement.AGREED, values(new ArrayList<>(List.of(1)), new ArrayList<>(List.of(1)))),
                Arguments.of(Agreement.AGREED, values(same, same)),

                Arguments.of(Agreement.MIXED, values(3, 3, 50)),
                Arguments.of(Agreement.MIXED, values(null, 3)),
                Arguments.of(Agreement.MIXED, values(null, new NoEquals())),
                Arguments.of(Agreement.MIXED, values(3, 3.5)),
                Arguments.of(Agreement.MIXED, values(Double.NaN, 3)),
                Arguments.of(Agreement.MIXED, values(0.0, -0.0, 0)),
                // Not the same number, although both convert to the same double
                Arguments.of(Agreement.MIXED, values(9007199254740993L, 9007199254740992.0)),
                Arguments.of(Agreement.MIXED, values("a", "A")),
                Arguments.of(Agreement.MIXED, values(true, false)),
                Arguments.of(Agreement.MIXED, values(new int[] {1}, new int[] {2})),
                Arguments.of(Agreement.MIXED, values(new Pair(1, "a"), new Pair(1, "b"))),
                Arguments.of(Agreement.MIXED, values("3", 3, 50)),

                Arguments.of(Agreement.UNKNOWN, values("1", 1)),
                Arguments.of(Agreement.UNKNOWN, values("1", 1, true)),
                Arguments.of(Agreement.UNKNOWN, values(new NoEquals(), new NoEquals())),
                Arguments.of(Agreement.UNKNOWN, values(new NoEquals[] {new NoEquals()}, new NoEquals[] {new NoEquals()})),
                Arguments.of(Agreement.UNKNOWN, values(new Broken(true), new Broken(true))),
                Arguments.of(Agreement.UNKNOWN, values(new Broken(false), new Broken(true))),
                Arguments.of(Agreement.UNKNOWN, values(new int[] {1}, new long[] {1})));
    }

    @ParameterizedTest(name = "{0}: {1}")
    @MethodSource("comparisons")
    @DisplayName("values are compared the same way in any order")
    void comparison(Agreement expected, List<Object> values) throws Exception {
        List<Object> order = new ArrayList<>(values);
        for (int i = 0; i < 2 * values.size(); i++) {
            if (i == values.size()) Collections.reverse(order);
            Collections.rotate(order, 1);
            MarzRegistry registry = new MarzRegistry(e -> { }, COERCER);
            for (Object value : order) hold(registry, value == null ? Object.class : value.getClass(), value);

            SettingState state = registry.getSettingStates().get(SETTING);
            assertThat(state.agreement()).isEqualTo(expected);
            assertThat(state.isAgreed()).isEqualTo(registry.getStateSnapshot().containsKey(KEY));
            assertThat(state.types()).isSorted();
            if (expected != Agreement.AGREED) assertThat(state.value()).isNull();
        }
    }

    @Test
    @DisplayName("a common null is a value, unlike the missing value of fields that differ")
    void commonNull() throws Exception {
        hold(registry, String.class, null);
        hold(registry, String.class, null);
        assertThat(registry.getSettingStates().get(SETTING).isAgreed()).isTrue();
        assertThat(registry.getStateSnapshot()).containsKey(KEY);
        assertThat(registered().get("currentValue").isNull()).isTrue();
        assertThat(send("HEARTBEAT").path("values").get(KEY).isNull()).isTrue();
    }

    @ParameterizedTest(name = "long first: {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("equal numbers of different types are reported with the same type in any order")
    void typeOfCommonValue(boolean longFirst) {
        hold(registry, longFirst ? long.class : int.class, longFirst ? (Object) 3L : 3);
        hold(registry, longFirst ? int.class : long.class, longFirst ? (Object) 3 : 3L);
        assertThat(registry.getSettingStates().get(SETTING))
                .isEqualTo(new SettingState(Agreement.AGREED, 3, false, 2, List.of("int", "long")));
        assertThat(registry.getStateSnapshot().get(KEY).type()).isEqualTo("int");
    }

    @Test
    @DisplayName("the comparison can change registrations, because it runs without a lock")
    void comparisonCallsTheRegistry() throws Exception {
        class Reentrant {
            @Override
            public boolean equals(Object other) {
                Thread thread = new Thread(() -> hold(registry, String.class, "late"));
                thread.start();
                try {
                    thread.join(10_000);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                return !thread.isAlive();
            }

            @Override
            public int hashCode() { return 0; }
        }
        hold(registry, Reentrant.class, new Reentrant());
        hold(registry, Reentrant.class, new Reentrant());
        assertThat(registry.getSettingStates().get(SETTING).agreement()).isEqualTo(Agreement.AGREED);
    }

    @Test
    @DisplayName("the heartbeat goes on after a value that cannot be turned into text")
    void heartbeatSurvives() throws Exception {
        AtomicBoolean broken = new AtomicBoolean(true);
        hold(registry, Object.class, new Object() {
            @Override
            public String toString() {
                if (broken.getAndSet(false)) throw new IllegalStateException("synthetic");
                return "recovered";
            }
        });
        handler.startHeartbeat();
        try {
            assertThat(sent.poll(10, TimeUnit.SECONDS)).contains("\"unsupported\":[").doesNotContain("synthetic");
            assertThat(sent.poll(10, TimeUnit.SECONDS)).contains("recovered").doesNotContain("unsupported");
        } finally {
            handler.stopHeartbeat();
        }
    }
}
