package com.mymarz.core;

import com.mymarz.type.TypeCoercer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.lang.ref.WeakReference;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

/** A setting that a sensitive field has shared stays masked for the fields that remain. */
@ExtendWith(OutputCaptureExtension.class)
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class SharedSensitivityTest {

    private static final String KEY = "database.password";
    private static final String SOURCE = "file:///shared.yml";
    private static final String OTHER_SOURCE = "file:///other.yml";
    private static final String OLD = "synthetic-old";
    private static final String NEW = "synthetic-new";

    static class Bean {
        volatile String text = OLD;
        volatile int number = 3;
    }

    private final List<MarzEvent> events = new CopyOnWriteArrayList<>();
    /** Runs once, on the updating thread, at the point the test chooses. */
    private final AtomicReference<Runnable> duringConversion = new AtomicReference<>();
    private final AtomicReference<Runnable> duringEvent = new AtomicReference<>();
    private final Bean sensitive = new Bean();
    private final Bean ordinary = new Bean();
    private final MarzRegistry registry = new MarzRegistry(e -> {
        events.add((MarzEvent) e);
        runOnce(duringEvent);
    }, new TypeCoercer() {
        @Override
        public Object coerce(String rawValue, Class<?> targetType) {
            runOnce(duringConversion);
            return super.coerce(rawValue, targetType);
        }
    });

    private static void runOnce(AtomicReference<Runnable> step) {
        Runnable action = step.getAndSet(null);
        if (action != null) action.run();
    }

    private void bind(Bean bean, String fieldName, String source, boolean isSensitive) {
        try {
            var field = Bean.class.getDeclaredField(fieldName);
            registry.register(KEY, new FieldBinding(bean, "Bean", fieldName, field,
                    new AtomicReference<>(field.get(bean)), field.getType(), KEY, source, isSensitive));
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private void bindBoth(boolean sensitiveFirst, String ordinaryField) {
        if (sensitiveFirst) bind(sensitive, "text", SOURCE, true);
        bind(ordinary, ordinaryField, SOURCE, false);
        if (!sensitiveFirst) bind(sensitive, "text", SOURCE, true);
    }

    private MarzRegistry.FieldStateSnapshot state(String source) {
        return registry.getSettingSnapshots().get(new MarzRegistry.SettingId(SourceIds.canonical(source), KEY));
    }

    private void assertNothingLeaked(CapturedOutput output) {
        assertThat(events).isNotEmpty().allSatisfy(e -> {
            assertThat(e.isSensitive()).isTrue();
            assertThat(e.toString()).doesNotContain(OLD, NEW);
            assertThat(e.getOldValue()).isEqualTo("***");
            assertThat(e.getNewValue()).isEqualTo("***");
        });
        assertThat(output).doesNotContain(OLD).doesNotContain(NEW);
    }

    @ParameterizedTest(name = "sensitive field first: {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("removal between updates: the remaining field is updated and stays masked")
    void removedBetweenUpdates(boolean sensitiveFirst, CapturedOutput output) {
        bindBoth(sensitiveFirst, "text");
        registry.unregister(sensitive);

        assertThat(state(SOURCE).sensitive()).isTrue();
        assertThat(registry.getStateSnapshot().get(KEY).sensitive()).isTrue();
        assertThat(registry.onSourceChange(SOURCE, Map.of(KEY, NEW))).isEmpty();

        assertThat(ordinary.text).isEqualTo(NEW);
        assertThat(sensitive.text).isEqualTo(OLD);
        assertNothingLeaked(output);
        assertThat(events).singleElement().satisfies(e -> {
            assertThat(e.getUnmaskedOldValue()).isEqualTo(OLD);
            assertThat(e.getUnmaskedNewValue()).isEqualTo(NEW);
        });
        assertThat(state(SOURCE).sensitive()).isTrue();
    }

    @ParameterizedTest(name = "sensitive field first: {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("removal during a conversion: the rest of the update stays masked")
    void removedDuringConversion(boolean sensitiveFirst, CapturedOutput output) {
        bindBoth(sensitiveFirst, "text");
        duringConversion.set(() -> registry.unregister(sensitive));

        registry.onSourceChange(SOURCE, Map.of(KEY, NEW));

        assertThat(ordinary.text).isEqualTo(NEW);
        assertThat(events).extracting(MarzEvent::getSource).containsExactly(ordinary);
        assertNothingLeaked(output);
    }

    @Test
    @DisplayName("removal by a listener: the rest of the update stays masked")
    void removedDuringEvent(CapturedOutput output) {
        bindBoth(true, "text");
        duringEvent.set(() -> registry.unregister(sensitive));

        registry.onSourceChange(SOURCE, Map.of(KEY, NEW));

        assertThat(ordinary.text).isEqualTo(NEW);
        assertThat(events).extracting(MarzEvent::getSource).containsExactly(sensitive, ordinary);
        assertNothingLeaked(output);
    }

    @ParameterizedTest(name = "removed again: {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("a sensitive field that is registered while an update runs masks that update")
    void registeredDuringConversion(boolean removedAgain, CapturedOutput output) {
        bind(ordinary, "text", SOURCE, false);
        duringConversion.set(() -> {
            bind(sensitive, "text", SOURCE, true);
            if (removedAgain) registry.unregister(sensitive);
        });

        registry.onSourceChange(SOURCE, Map.of(KEY, NEW));

        assertThat(ordinary.text).isEqualTo(NEW);
        assertNothingLeaked(output);
    }

    @ParameterizedTest(name = "removed during the update: {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("a rejected value is not exposed by the failure event, its cause or the log")
    void rejectedValue(boolean duringUpdate, CapturedOutput output) {
        bindBoth(true, "number");
        if (duringUpdate) duringConversion.set(() -> registry.unregister(sensitive));
        else registry.unregister(sensitive);

        assertThat(registry.onSourceChange(SOURCE, Map.of(KEY, NEW))).containsExactly(KEY);

        assertThat(ordinary.number).isEqualTo(3);
        assertThat(events).singleElement().satisfies(e -> {
            assertThat(e.isFailure()).isTrue();
            assertThat(e.isSensitive()).isTrue();
            assertThat(e.getNewValue()).isEqualTo("***");
            assertThat(e.getUnmaskedNewValue()).isEqualTo(NEW);
            assertThat(e.toString()).doesNotContain(NEW);
            assertThat(e.getFailure()).hasNoCause();
            assertThat(e.getFailure().getMessage()).doesNotContain(NEW);
        });
        assertThat(output).doesNotContain(NEW);
    }

    @Test
    @DisplayName("fields that join later are masked too, also after all earlier ones are gone")
    void replacement(CapturedOutput output) {
        bindBoth(true, "text");
        Bean replacement = new Bean();
        registry.unregister(sensitive);
        bind(replacement, "text", SOURCE, false);
        registry.unregister(ordinary);

        registry.onSourceChange(SOURCE, Map.of(KEY, NEW));

        assertThat(replacement.text).isEqualTo(NEW);
        assertNothingLeaked(output);
    }

    @ParameterizedTest(name = "clear(): {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("once the last field is gone, the setting starts afresh, also if another source keeps the key")
    void releasedWithLastField(boolean clear) {
        Bean elsewhere = new Bean();
        bindBoth(true, "text");
        bind(elsewhere, "text", OTHER_SOURCE, false);
        if (clear) {
            registry.clear();
        } else {
            registry.unregister(sensitive);
            registry.unregister(ordinary);
        }

        bind(ordinary, "text", SOURCE, false);

        assertThat(state(SOURCE).sensitive()).isFalse();
        registry.onSourceChange(SOURCE, Map.of(KEY, NEW));
        assertThat(events).singleElement().satisfies(e -> assertThat(e.getNewValue()).isEqualTo(NEW));
    }

    @Test
    @DisplayName("the same key in another source is not masked, before or after the removal")
    void independentSource() {
        Bean elsewhere = new Bean();
        bindBoth(true, "text");
        bind(elsewhere, "text", OTHER_SOURCE, false);
        assertThat(state(OTHER_SOURCE).sensitive()).isFalse();

        registry.unregister(sensitive);
        registry.onSourceChange(OTHER_SOURCE, Map.of(KEY, NEW));

        assertThat(state(OTHER_SOURCE).sensitive()).isFalse();
        assertThat(state(SOURCE).sensitive()).isTrue();
        assertThat(events).singleElement().satisfies(e -> {
            assertThat(e.getSource()).isSameAs(elsewhere);
            assertThat(e.getOldValue()).isEqualTo(OLD);
            assertThat(e.getNewValue()).isEqualTo(NEW);
        });
    }

    @Test
    @DisplayName("a removed sensitive bean can be garbage collected while its sibling stays masked")
    void removedBeanIsNotRetained() throws Exception {
        bind(ordinary, "text", SOURCE, false);
        WeakReference<Bean> removed = bindAndRemoveSensitive();

        for (int i = 0; i < 100 && removed.get() != null; i++) {
            System.gc();
            Thread.sleep(20);
        }

        assertThat(removed.get()).isNull();
        assertThat(state(SOURCE).sensitive()).isTrue();
    }

    private WeakReference<Bean> bindAndRemoveSensitive() {
        Bean bean = new Bean();
        bind(bean, "text", SOURCE, true);
        registry.unregister(bean);
        return new WeakReference<>(bean);
    }

    @Test
    @DisplayName("a snapshot taken while the fields come and go never shows the setting unmasked")
    void snapshotsDuringRemoval() throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        AtomicBoolean stop = new AtomicBoolean();
        AtomicBoolean seen = new AtomicBoolean();
        try {
            Future<Integer> exposed = worker.submit(() -> {
                int count = 0;
                while (!stop.get()) {
                    var state = state(SOURCE);
                    if (state == null) continue;
                    seen.set(true);
                    if (!state.sensitive()) count++;
                }
                return count;
            });
            for (int i = 0; i < 20_000 || !seen.get(); i++) {
                bindBoth(true, "text");
                registry.unregister(sensitive);
                registry.unregister(ordinary);
            }
            stop.set(true);
            assertThat(exposed.get(20, SECONDS)).isZero();
        } finally {
            stop.set(true);
            worker.shutdown();
            assertThat(worker.awaitTermination(20, SECONDS)).isTrue();
        }
    }
}
