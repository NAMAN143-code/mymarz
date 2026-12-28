package com.mymarz.core;

import com.mymarz.type.TypeCoercer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** A bean that the {@code equals} method of its own value removes is not updated any more. */
@Timeout(30)
class RemovalDuringComparisonTest {

    private static final String KEY = "limits";
    private static final String SOURCE = "file:///limits.yml";

    /** A value that runs an action, once, when it is compared. */
    static class Limits {
        public int count;
        private Runnable whenCompared;
        private Boolean equal;

        public Limits() {}

        Limits(int count) { this.count = count; }

        @Override
        public boolean equals(Object other) {
            Runnable action = whenCompared;
            whenCompared = null;
            if (action != null) action.run();
            return equal != null ? equal : other instanceof Limits limits && limits.count == count;
        }

        @Override
        public int hashCode() { return count; }
    }

    static class Bean {
        volatile Limits limits = new Limits(3);
    }

    enum Removal { UNREGISTER, CLEAR }

    enum Sender { SOURCE, PLATFORM }

    enum Next { SAME_BINDING, NEW_BINDING, NEW_BEAN }

    private final List<MarzEvent> events = new ArrayList<>();
    private MarzRegistry registry;
    private final Bean bean = new Bean();
    private final Bean sibling = new Bean();

    @BeforeEach
    void setUp() {
        registry = new MarzRegistry(e -> events.add((MarzEvent) e), new TypeCoercer());
    }

    private static FieldBinding binding(Bean bean) throws NoSuchFieldException {
        return new FieldBinding(bean, "Bean", "limits", Bean.class.getDeclaredField("limits"),
                new AtomicReference<>(bean.limits), Limits.class, KEY, SOURCE, false);
    }

    private FieldBinding bind(Bean bean) throws NoSuchFieldException {
        FieldBinding binding = binding(bean);
        registry.register(KEY, binding);
        return binding;
    }

    private void remove(Removal removal) {
        if (removal == Removal.CLEAR) registry.clear();
        else assertThat(registry.unregister(bean)).isEqualTo(1);
    }

    private static Stream<Arguments> removals() {
        return Stream.of(Removal.values()).flatMap(removal -> Stream.of(Sender.values()).flatMap(sender ->
                Stream.of(true, false).map(equal -> Arguments.of(removal, sender, equal))));
    }

    @ParameterizedTest(name = "{0}, {1}, values reported as equal: {2}")
    @MethodSource("removals")
    @DisplayName("the removed bean keeps its value, publishes no event and does not count as updated")
    void removedBeanIsSkipped(Removal removal, Sender sender, boolean equal) throws Exception {
        FieldBinding removed = bind(bean);
        Limits before = bean.limits;
        before.equal = equal;
        before.whenCompared = () -> remove(removal);

        if (sender == Sender.SOURCE) {
            assertThat(registry.onSourceChange(SOURCE, Map.of(KEY, "{\"count\":8}"))).isEmpty();
        } else {
            var change = registry.acceptPlatformChange(KEY, "{\"count\":8}", true);
            assertThat(change.apply()).isEmpty();
            assertThat(change.isApplied()).isFalse();
            assertThat(change.getSourcesToSave()).isEmpty();
        }

        assertThat(bean.limits).isSameAs(before);
        assertThat(removed.ref().get()).isSameAs(before);
        assertThat(events).isEmpty();
        assertThat(registry.getTotalBindingCount()).isZero();
    }

    @ParameterizedTest(name = "removed bean first: {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("a sibling that stays registered is updated once")
    void siblingIsUpdated(boolean removedFirst) throws Exception {
        bind(removedFirst ? bean : sibling);
        bind(removedFirst ? sibling : bean);
        bean.limits.whenCompared = () -> remove(Removal.UNREGISTER);

        assertThat(registry.onSourceChange(SOURCE, Map.of(KEY, "{\"count\":8}"))).isEmpty();

        assertThat(bean.limits.count).isEqualTo(3);
        assertThat(sibling.limits.count).isEqualTo(8);
        assertThat(events).singleElement().satisfies(e -> assertThat(e.getSource()).isSameAs(sibling));
    }

    private static Stream<Arguments> replacements() {
        return Stream.of(Removal.values()).flatMap(removal ->
                Stream.of(Next.values()).map(next -> Arguments.of(removal, next)));
    }

    @ParameterizedTest(name = "{0}, then {1}")
    @MethodSource("replacements")
    @DisplayName("a new registration does not take over the update, and gets the next one")
    void replacement(Removal removal, Next next) throws Exception {
        FieldBinding old = bind(bean);
        Bean current = next == Next.NEW_BEAN ? sibling : bean;
        FieldBinding replacement = next == Next.SAME_BINDING ? old : binding(current);
        bean.limits.whenCompared = () -> {
            remove(removal);
            registry.register(KEY, replacement);
        };

        assertThat(registry.onSourceChange(SOURCE, Map.of(KEY, "{\"count\":8}"))).isEmpty();
        assertThat(List.of(bean.limits.count, sibling.limits.count)).containsExactly(3, 3);
        assertThat(events).isEmpty();

        assertThat(registry.onSourceChange(SOURCE, Map.of(KEY, "{\"count\":9}"))).isEmpty();
        assertThat(current.limits.count).isEqualTo(9);
        assertThat(replacement.ref().get()).isSameAs(current.limits);
        if (next == Next.NEW_BEAN) assertThat(bean.limits.count).isEqualTo(3);
        assertThat(events).hasSize(1);
    }
}
