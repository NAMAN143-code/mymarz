package com.mymarz.core;

import com.mymarz.type.TypeCoercer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** Code of the application that fails while one field is updated does not affect the other fields and settings. */
@ExtendWith(OutputCaptureExtension.class)
class FailedComparisonTest {

    private static final String SOURCE = "file:///levels.yml";

    /** A value whose comparison can fail. */
    static class Level {
        public int value;
        private Runnable whenCompared = () -> { };

        public Level() {}

        Level(int value) { this.value = value; }

        @Override
        public boolean equals(Object other) {
            whenCompared.run();
            return other instanceof Level level && level.value == value;
        }

        @Override
        public int hashCode() { return value; }

        @Override
        public String toString() { return "content-" + value; }
    }

    static class Bean {
        volatile Level level = new Level(4);
        volatile int other = 4;
    }

    private final List<MarzEvent> events = new ArrayList<>();
    private Consumer<MarzEvent> listener = events::add;
    private final MarzRegistry registry = new MarzRegistry(e -> listener.accept((MarzEvent) e), new TypeCoercer());
    private final Bean failing = new Bean();
    private final Bean sibling = new Bean();

    private void bind(Bean bean, String field, boolean sensitive) throws Exception {
        var reflected = Bean.class.getDeclaredField(field);
        registry.register(field, new FieldBinding(bean, "Bean", field, reflected, new AtomicReference<>(reflected.get(bean)),
                reflected.getType(), field, SOURCE, sensitive));
    }

    private void failWith(Throwable failure) {
        failing.level.whenCompared = () -> FailedComparisonTest.<RuntimeException>raise(failure);
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> void raise(Throwable failure) throws T {
        throw (T) failure;
    }

    private static Map<String, String> level(int value) {
        Map<String, String> settings = new LinkedHashMap<>();
        settings.put("level", "{\"value\":" + value + "}");
        settings.put("other", Integer.toString(value));
        return settings;
    }

    private static Stream<Arguments> failures() {
        return Stream.of(new IllegalStateException("content"), new NoClassDefFoundError("content"),
                        new AssertionError("content"), new StackOverflowError())
                .flatMap(failure -> Stream.of(true, false).map(first -> Arguments.of(failure, first)));
    }

    @ParameterizedTest(name = "{0}, failing field first: {1}")
    @MethodSource("failures")
    @DisplayName("the field keeps its value and the setting fails; all others are updated, and the next change reaches it")
    void isolated(Throwable failure, boolean failingFirst) throws Exception {
        bind(failingFirst ? failing : sibling, "level", false);
        bind(failingFirst ? sibling : failing, "level", false);
        bind(sibling, "other", false);
        failWith(failure);

        Set<String> failed = registry.onSourceChange(SOURCE, level(5));

        assertThat(failed).containsExactly("level");
        assertThat(SourceUpdate.changedKeys(failed, Set.of())).containsExactlyInAnyOrder("level", "other");
        assertThat(List.of(failing.level.value, sibling.level.value, sibling.other)).containsExactly(4, 5, 5);
        assertThat(events).filteredOn(MarzEvent::isFailure).singleElement()
                .satisfies(e -> assertThat(e.getSource()).isSameAs(failing));
        assertThat(events).hasSize(3);

        failing.level.whenCompared = () -> { };
        assertThat(registry.onSourceChange(SOURCE, level(4))).isEmpty();
        assertThat(List.of(failing.level.value, sibling.level.value, sibling.other)).containsExactly(4, 4, 4);
        assertThat(events).hasSize(5);
    }

    @Test
    @DisplayName("the platform gets a reason, and the log does not contain a sensitive value")
    void platformAndMasking(CapturedOutput output) throws Exception {
        bind(failing, "level", true);
        bind(sibling, "level", false);
        failWith(new IllegalStateException("content"));

        assertThat(registry.onPlatformChange(Map.of("level", "{\"value\":5}"), true))
                .isEqualTo(Map.of("level", ApplyFailure.WRITE_FAILED));

        assertThat(sibling.level.value).isEqualTo(5);
        assertThat(events).hasSize(2).allSatisfy(e -> assertThat(e.toString()).doesNotContain("content", "value\":5"));
        assertThat(output).contains("could not apply key 'level'").doesNotContain("content");
    }

    @ParameterizedTest(name = "failing field first: {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("a bean that its comparison removes before it fails is skipped")
    void removedBeforeFailure(boolean failingFirst) throws Exception {
        bind(failingFirst ? failing : sibling, "level", false);
        bind(failingFirst ? sibling : failing, "level", false);
        failing.level.whenCompared = () -> {
            registry.unregister(failing);
            throw new IllegalStateException();
        };

        assertThat(registry.onSourceChange(SOURCE, Map.of("level", "{\"value\":5}"))).isEmpty();

        assertThat(List.of(failing.level.value, sibling.level.value)).containsExactly(4, 5);
        assertThat(events).singleElement().satisfies(e -> assertThat(e.getSource()).isSameAs(sibling));
    }

    @Test
    @DisplayName("an error in a listener does not hide the change, and does not stop the next setting")
    void failingListener() throws Exception {
        bind(sibling, "level", false);
        bind(sibling, "other", false);
        listener = e -> {
            events.add(e);
            throw new AssertionError();
        };

        Set<String> failed = registry.onSourceChange(SOURCE, level(5));

        assertThat(failed).isEmpty();
        assertThat(SourceUpdate.changedKeys(failed, Set.of())).containsExactlyInAnyOrder("level", "other");
        assertThat(sibling.other).isEqualTo(5);
        assertThat(events).hasSize(2);
    }
}
