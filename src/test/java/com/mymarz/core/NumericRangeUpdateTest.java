package com.mymarz.core;

import com.mymarz.type.MarzRangeException;
import com.mymarz.type.MarzTypeException;
import com.mymarz.type.NumericRange;
import com.mymarz.type.TypeCoercer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.lang.reflect.Field;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** Runtime updates of fields that declare a permitted range. */
@ExtendWith(OutputCaptureExtension.class)
class NumericRangeUpdateTest {

    private static final String SOURCE = "file:///c.yml";

    static class Settings {
        volatile int limit = 50;
        volatile int wide = 50;
        volatile double ratio = 0.5;
        volatile Long boxed;
        volatile boolean flag;
    }

    private final TypeCoercer coercer = new TypeCoercer();
    private final List<MarzEvent> events = new CopyOnWriteArrayList<>();
    private final MarzRegistry registry = new MarzRegistry(e -> events.add((MarzEvent) e), coercer);
    private final Settings bean = new Settings();

    private void bind(String fieldName, String key, String min, String max, String defaultValue,
                      boolean sensitive) throws Exception {
        Field field = Settings.class.getDeclaredField(fieldName);
        registry.register(key, new FieldBinding(bean, "Settings", fieldName, field,
                new AtomicReference<>(field.get(bean)), field.getType(), key, SOURCE, sensitive, defaultValue,
                SOURCE, NumericRange.of(min, max, field.getType(), coercer)));
    }

    private Object state(String key) {
        return registry.getStateSnapshot().get(key).value();
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "101", "-2147483648", "2147483647"})
    @DisplayName("a rejected value changes neither the field nor the state and publishes one failure event")
    void rejected(String raw) throws Exception {
        bind("limit", "limit", "1", "100", "", false);

        assertThat(registry.onSourceChange(SOURCE, Map.of("limit", raw))).containsExactly("limit");

        assertThat(bean.limit).isEqualTo(50);
        assertThat(state("limit")).isEqualTo(50);
        assertThat(events).singleElement().satisfies(e -> {
            assertThat(e.isFailure()).isTrue();
            assertThat(e.getFailure()).isInstanceOf(MarzRangeException.class);
            assertThat(e.getOldValue()).isNull();
            assertThat(e.getNewValue()).isEqualTo(raw);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"1", "100"})
    void boundariesAreAccepted(String raw) throws Exception {
        bind("limit", "limit", "1", "100", "", false);

        assertThat(registry.onSourceChange(SOURCE, Map.of("limit", raw))).isEmpty();

        assertThat(bean.limit).isEqualTo(Integer.parseInt(raw));
        assertThat(events).singleElement().matches(e -> !e.isFailure());
    }

    @ParameterizedTest
    @ValueSource(strings = {"NaN", "Infinity", "-Infinity", "1e999", "1.0000000000000002"})
    void unusableDoubles(String raw) throws Exception {
        bind("ratio", "ratio", "0", "1", "", false);

        assertThat(registry.onPlatformChange(Map.of("ratio", raw), true))
                .containsExactly(Map.entry("ratio", ApplyFailure.OUT_OF_RANGE));
        assertThat(bean.ratio).isEqualTo(0.5);
    }

    @Test
    @DisplayName("a value of the wrong type is still reported as a type mismatch")
    void typeMismatch() throws Exception {
        bind("limit", "limit", "1", "100", "", false);

        for (String raw : List.of("abc", "", "2147483648", "1.5")) {
            assertThat(registry.onPlatformChange(Map.of("limit", raw), true))
                    .containsEntry("limit", ApplyFailure.TYPE_MISMATCH);
        }
        assertThat(events).allSatisfy(e -> assertThat(e.getFailure()).isInstanceOf(MarzTypeException.class));
    }

    @Test
    @DisplayName("the other settings of the update still apply")
    void siblings() throws Exception {
        bind("limit", "limit", "1", "100", "", false);
        bind("ratio", "ratio", "0", "1", "", false);
        bind("flag", "flag", "", "", "", false);
        Map<String, String> update = new LinkedHashMap<>();
        update.put("limit", "101");
        update.put("ratio", "0.75");
        update.put("flag", "true");

        assertThat(registry.onSourceChange(SOURCE, update)).containsExactly("limit");

        assertThat(bean.limit).isEqualTo(50);
        assertThat(bean.ratio).isEqualTo(0.75);
        assertThat(bean.flag).isTrue();
    }

    @Test
    @DisplayName("each field of a shared key applies its own range")
    void sharedKey() throws Exception {
        bind("limit", "limit", "1", "100", "", false);
        bind("wide", "limit", "", "", "", false);

        assertThat(registry.onSourceChange(SOURCE, Map.of("limit", "500"))).containsExactly("limit");

        assertThat(bean.limit).isEqualTo(50);
        assertThat(bean.wide).isEqualTo(500);
    }

    @Test
    @DisplayName("a repeated rejection is one error, and is logged again after a recovery")
    void recovery(CapturedOutput output) throws Exception {
        bind("limit", "limit", "1", "100", "", false);

        registry.onSourceChange(SOURCE, Map.of("limit", "4711"));
        registry.onSourceChange(SOURCE, Map.of("limit", "4711"));
        assertThat(output.getAll()).containsOnlyOnce("ERROR").doesNotContain("4711")
                .contains("OUT_OF_RANGE (MarzRangeException)");

        assertThat(registry.onSourceChange(SOURCE, Map.of("limit", "60"))).isEmpty();
        assertThat(bean.limit).isEqualTo(60);
        assertThat(state("limit")).isEqualTo(60);

        registry.onSourceChange(SOURCE, Map.of("limit", "4711"));
        assertThat(bean.limit).isEqualTo(60);
        assertThat(output.getAll().split("ERROR", -1)).hasSize(3);
    }

    @Test
    void removedKeyRevertsToTheDefault() throws Exception {
        bind("limit", "limit", "1", "100", "10", false);

        assertThat(registry.onSourceChange(SOURCE, Collections.singletonMap("limit", null))).isEmpty();
        assertThat(bean.limit).isEqualTo(10);
    }

    @Test
    void removedKeyWithoutDefaultKeepsTheValue() throws Exception {
        bind("limit", "limit", "1", "100", "", false);

        assertThat(registry.onSourceChange(SOURCE, Collections.singletonMap("limit", null))).isEmpty();
        assertThat(bean.limit).isEqualTo(50);
        assertThat(events).isEmpty();
    }

    @Test
    void wrapperFieldThatIsStillNull() throws Exception {
        bind("boxed", "boxed", "0", "", "", false);

        assertThat(registry.onSourceChange(SOURCE, Map.of("boxed", "-1"))).containsExactly("boxed");
        assertThat(bean.boxed).isNull();
        assertThat(registry.onSourceChange(SOURCE, Map.of("boxed", "0"))).isEmpty();
        assertThat(bean.boxed).isZero();
    }

    @Test
    @DisplayName("a rejected sensitive value is masked in the event and absent from the log")
    void sensitive(CapturedOutput output) throws Exception {
        bind("limit", "limit", "1", "100", "", true);

        registry.onSourceChange(SOURCE, Map.of("limit", "4711"));

        assertThat(events).singleElement().satisfies(e -> {
            assertThat(e.getNewValue()).isEqualTo("***");
            assertThat(e.toString() + e.getFailure()).doesNotContain("4711");
        });
        assertThat(output.getAll()).contains("OUT_OF_RANGE").doesNotContain("4711");
    }

    @Test
    @DisplayName("bindings created without a range accept every value")
    void unconstrainedBinding() throws Exception {
        Field field = Settings.class.getDeclaredField("ratio");
        FieldBinding binding = new FieldBinding(bean, "Settings", "ratio", field, new AtomicReference<>(0.5),
                double.class, "ratio", SOURCE, false, "", SOURCE);
        assertThat(binding.range()).isSameAs(NumericRange.NONE);
        assertThat(new FieldBinding(bean, "Settings", "ratio", field, new AtomicReference<>(0.5),
                double.class, "ratio", SOURCE, false, "", SOURCE, null)).extracting(FieldBinding::range)
                .isSameAs(NumericRange.NONE);
        registry.register("ratio", binding);

        assertThat(registry.onSourceChange(SOURCE, Map.of("ratio", "NaN"))).isEmpty();
        assertThat(bean.ratio).isNaN();
    }
}
