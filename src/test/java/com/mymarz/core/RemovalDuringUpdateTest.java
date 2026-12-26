package com.mymarz.core;

import com.mymarz.annotation.Marz;
import com.mymarz.autoconfigure.MarzAutoConfiguration;
import com.mymarz.type.TypeCoercer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A binding that is removed while an update is running is never written to afterwards. */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class RemovalDuringUpdateTest {

    private static final String KEY = "rate.limit";
    private static final String SOURCE = "file:///c.yml";

    static class Bean {
        volatile int limit = 3;
    }

    /** Stops the first thread that arrives until the test opens it. */
    static class Gate {
        private final AtomicBoolean used = new AtomicBoolean();
        private final CountDownLatch reached = new CountDownLatch(1);
        private final CountDownLatch open = new CountDownLatch(1);

        void pass() {
            if (!used.compareAndSet(false, true)) return;
            reached.countDown();
            await(open);
        }

        void awaitArrival() {
            await(reached);
        }

        void open() {
            open.countDown();
        }

        private static void await(CountDownLatch latch) {
            try {
                if (!latch.await(20, SECONDS)) throw new AssertionError("timed out");
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        }
    }

    enum Removal {
        UNREGISTER, CLEAR;

        void of(Bean bean, MarzRegistry registry) {
            if (this == UNREGISTER) assertThat(registry.unregister(bean)).isEqualTo(1);
            else registry.clear();
        }
    }

    private final ExecutorService workers = Executors.newCachedThreadPool();
    private final List<MarzEvent> events = new CopyOnWriteArrayList<>();
    private final Gate gate = new Gate();
    private final Bean a = new Bean();
    private final Bean b = new Bean();
    private final Bean c = new Bean();

    @AfterEach
    void noWorkerIsLeft() throws Exception {
        gate.open();
        workers.shutdown();
        assertThat(workers.awaitTermination(20, SECONDS)).isTrue();
    }

    private MarzRegistry registry(Consumer<MarzEvent> listener) {
        return new MarzRegistry(e -> {
            events.add((MarzEvent) e);
            listener.accept((MarzEvent) e);
        }, new TypeCoercer());
    }

    /** The conversion of the first value finishes only when the gate opens. */
    private MarzRegistry registryWithSlowConversion() {
        return new MarzRegistry(e -> events.add((MarzEvent) e), new TypeCoercer() {
            @Override
            public Object coerce(String rawValue, Class<?> targetType) {
                gate.pass();
                return super.coerce(rawValue, targetType);
            }
        });
    }

    private static FieldBinding binding(Bean bean, Object recorded) {
        try {
            Field field = Bean.class.getDeclaredField("limit");
            return new FieldBinding(bean, "Bean", "limit", field, new AtomicReference<>(recorded),
                    int.class, KEY, SOURCE, false);
        } catch (NoSuchFieldException e) {
            throw new AssertionError(e);
        }
    }

    private static FieldBinding bind(MarzRegistry registry, Bean bean) {
        FieldBinding binding = binding(bean, bean.limit);
        registry.register(KEY, binding);
        return binding;
    }

    private Future<Set<String>> update(MarzRegistry registry, String value) {
        return workers.submit(() -> registry.onSourceChange(SOURCE, Map.of(KEY, value)));
    }

    @Test
    @DisplayName("a bean unregistered while a listener runs keeps its value; its siblings are updated")
    void unregisterDuringListener() throws Exception {
        MarzRegistry registry = registry(e -> gate.pass());
        bind(registry, a);
        FieldBinding removed = bind(registry, b);
        bind(registry, c);

        Future<Set<String>> update = update(registry, "8");
        gate.awaitArrival();
        assertThat(registry.unregister(b)).isEqualTo(1); // returns although the listener is stopped
        gate.open();

        assertThat(update.get(20, SECONDS)).isEmpty();
        assertThat(List.of(a.limit, b.limit, c.limit)).containsExactly(8, 3, 8);
        assertThat(removed.ref().get()).isEqualTo(3);
        assertThat(events).extracting(MarzEvent::getSource).containsExactly(a, c);
        assertThat(registry.getBindings(KEY)).extracting(FieldBinding::bean).containsExactly(a, c);
    }

    @Test
    @DisplayName("clear() while a listener runs stops the rest of the update")
    void clearDuringListener() throws Exception {
        MarzRegistry registry = registry(e -> gate.pass());
        bind(registry, a);
        bind(registry, b);

        Future<Set<String>> update = update(registry, "8");
        gate.awaitArrival();
        registry.clear();
        gate.open();

        assertThat(update.get(20, SECONDS)).isEmpty();
        assertThat(List.of(a.limit, b.limit)).containsExactly(8, 3);
        assertThat(events).extracting(MarzEvent::getSource).containsExactly(a);
        assertThat(registry.getTotalBindingCount()).isZero();
    }

    @Test
    @DisplayName("a listener can unregister a bean itself")
    void unregisterInsideListener() {
        AtomicReference<MarzRegistry> self = new AtomicReference<>();
        MarzRegistry registry = registry(e -> self.get().unregister(b));
        self.set(registry);
        bind(registry, a);
        bind(registry, b);

        assertThat(registry.onSourceChange(SOURCE, Map.of(KEY, "8"))).isEmpty();

        assertThat(List.of(a.limit, b.limit)).containsExactly(8, 3);
        assertThat(events).hasSize(1);
    }

    @ParameterizedTest
    @EnumSource(Removal.class)
    @DisplayName("a conversion that completes after the removal writes nothing")
    void conversionCompletesAfterRemoval(Removal removal) throws Exception {
        MarzRegistry registry = registryWithSlowConversion();
        FieldBinding removed = bind(registry, b);

        Future<Set<String>> update = update(registry, "8");
        gate.awaitArrival();
        removal.of(b, registry);
        gate.open();

        assertThat(update.get(20, SECONDS)).isEmpty();
        assertThat(b.limit).isEqualTo(3);
        assertThat(removed.ref().get()).isEqualTo(3);
        assertThat(events).isEmpty();
        assertThat(registry.getRegisteredKeyCount()).isZero();
    }

    @ParameterizedTest
    @EnumSource(Removal.class)
    @DisplayName("a conversion that fails after the removal is neither reported nor retried")
    void conversionFailsAfterRemoval(Removal removal) throws Exception {
        MarzRegistry registry = registryWithSlowConversion();
        bind(registry, b);

        Future<Set<String>> update = update(registry, "bad");
        gate.awaitArrival();
        removal.of(b, registry);
        gate.open();

        assertThat(update.get(20, SECONDS)).isEmpty();
        assertThat(events).isEmpty();
    }

    @ParameterizedTest(name = "same binding object: {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("registering the bean again does not revive the update of the old registration")
    void replacement(boolean sameBinding) throws Exception {
        MarzRegistry registry = registryWithSlowConversion();
        FieldBinding old = bind(registry, b);

        Future<Set<String>> update = update(registry, "8");
        gate.awaitArrival();
        registry.unregister(b);
        FieldBinding current = sameBinding ? old : binding(b, 3);
        registry.register(KEY, current);
        gate.open();

        assertThat(update.get(20, SECONDS)).isEmpty();
        assertThat(b.limit).isEqualTo(3);
        assertThat(current.ref().get()).isEqualTo(3);
        assertThat(events).isEmpty();

        assertThat(registry.onSourceChange(SOURCE, Map.of(KEY, "9"))).isEmpty();
        assertThat(b.limit).isEqualTo(9);
        assertThat(current.ref().get()).isEqualTo(9);
        assertThat(events).singleElement().satisfies(e -> assertThat(e.getNewValue()).isEqualTo(9));
    }

    @Test
    @DisplayName("concurrent unregister() and clear() both wait for a write in progress")
    void removalWaitsForWrite() throws Exception {
        MarzRegistry registry = registry(e -> { });
        // The recorded value is compared under the lock, so this stops the update inside the write.
        FieldBinding binding = binding(b, new Object() {
            @Override
            public boolean equals(Object other) {
                gate.pass();
                return false;
            }

            @Override
            public int hashCode() {
                return 0;
            }
        });
        registry.register(KEY, binding);

        Future<Set<String>> update = update(registry, "8");
        gate.awaitArrival();
        List<Integer> seen = new CopyOnWriteArrayList<>();
        Thread clear = new Thread(() -> { registry.clear(); seen.add(b.limit); });
        Thread unregister = new Thread(() -> { registry.unregister(b); seen.add(b.limit); });
        for (Thread removal : List.of(clear, unregister)) {
            removal.start();
            awaitBlocked(removal);
        }
        assertThat(seen).isEmpty();
        gate.open();

        assertThat(update.get(20, SECONDS)).isEmpty();
        for (Thread removal : List.of(clear, unregister)) {
            removal.join(20_000);
            assertThat(removal.isAlive()).isFalse();
        }
        assertThat(seen).containsExactly(8, 8);
        assertThat(binding.ref().get()).isEqualTo(8);
        assertThat(events).hasSize(1);
        assertThat(registry.getTotalBindingCount()).isZero();
    }

    private static void awaitBlocked(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + SECONDS.toNanos(10);
        while (thread.getState() != Thread.State.BLOCKED) {
            assertThat(thread.isAlive()).as("the removal must wait for the write").isTrue();
            assertThat(System.nanoTime()).isLessThan(deadline);
            Thread.sleep(1);
        }
    }

    @Test
    @DisplayName("beans that come and go during constant updates keep the value they had when removed")
    void continuousUpdates() throws Exception {
        MarzRegistry registry = new MarzRegistry(e -> { }, new TypeCoercer());
        bind(registry, a);
        AtomicBoolean stop = new AtomicBoolean();
        CyclicBarrier start = new CyclicBarrier(3);
        List<Future<Integer>> updates = new ArrayList<>();
        for (int first : List.of(1_000, 1_000_000_000)) {
            updates.add(workers.submit(() -> {
                start.await(20, SECONDS);
                int value = first;
                while (!stop.get()) registry.onSourceChange(SOURCE, Map.of(KEY, String.valueOf(++value)));
                return value - first;
            }));
        }

        List<FieldBinding> removed = new ArrayList<>();
        List<Integer> valuesAtRemoval = new ArrayList<>();
        start.await(20, SECONDS);
        try {
            for (int i = 0; i < 3_000; i++) {
                Bean bean = new Bean();
                removed.add(bind(registry, bean));
                Thread.yield();
                registry.unregister(bean);
                valuesAtRemoval.add(bean.limit);
            }
        } finally {
            stop.set(true);
        }
        for (Future<Integer> update : updates) assertThat(update.get(20, SECONDS)).isPositive();

        assertThat(removed).extracting(r -> ((Bean) r.bean()).limit).isEqualTo(valuesAtRemoval);
        assertThat(removed).extracting(r -> r.ref().get()).isEqualTo(valuesAtRemoval);
        assertThat(registry.getBindings(KEY)).extracting(FieldBinding::bean).containsExactly(a);
        assertThat(registry.onSourceChange(SOURCE, Map.of(KEY, "8"))).isEmpty();
        assertThat(a.limit).isEqualTo(8);
    }

    @Test
    @DisplayName("getBindings() and getAllBindings() are live, read-only views")
    void liveViews() {
        MarzRegistry registry = registry(e -> { });
        FieldBinding first = bind(registry, a);
        List<FieldBinding> bindings = registry.getBindings(KEY);
        Map<String, List<FieldBinding>> all = registry.getAllBindings();

        FieldBinding second = bind(registry, b);

        assertThat(bindings).containsExactly(first, second);
        assertThat(bindings.stream().toList()).containsExactly(first, second);
        assertThat(all.get(KEY)).isEqualTo(List.of(first, second));
        for (FieldBinding binding : bindings) registry.unregister(binding.bean());
        assertThat(bindings).isEmpty();
        assertThat(all).isEmpty();
        assertThatThrownBy(() -> bindings.add(first)).isInstanceOf(UnsupportedOperationException.class);
    }

    // ── Spring ──────────────────────────────────────────────────────────

    static class SpringBean implements DisposableBean {
        @Marz(key = KEY, source = "file:///marz-removal-during-update/none.yml", defaultValue = "3")
        volatile int limit;
        Runnable onDestroy = () -> { };

        @Override
        public void destroy() {
            onDestroy.run();
        }
    }

    @ParameterizedTest(name = "whole context: {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("Spring: a bean is not changed from the moment its destroy method runs")
    void springDestruction(boolean wholeContext) throws Exception {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.register(MarzAutoConfiguration.class);
            context.registerBean("first", SpringBean.class);
            context.registerBean("second", SpringBean.class);
            context.addApplicationListener(event -> {
                if (event instanceof MarzEvent change) {
                    events.add(change);
                    gate.pass();
                }
            });
            context.refresh();
            SpringBean first = context.getBean("first", SpringBean.class);
            SpringBean second = context.getBean("second", SpringBean.class);
            MarzRegistry registry = context.getBean(MarzRegistry.class);
            String source = registry.getBindings(KEY).get(0).sourceId();

            Future<Set<String>> update = workers.submit(() -> registry.onSourceChange(source, Map.of(KEY, "8")));
            gate.awaitArrival();
            List<Object> seenInDestroy = new CopyOnWriteArrayList<>();
            second.onDestroy = () -> {
                seenInDestroy.add(second.limit);
                gate.open(); // let the update continue while the bean is being destroyed
                try {
                    seenInDestroy.add(update.get(20, SECONDS));
                } catch (Exception e) {
                    seenInDestroy.add(e);
                }
                seenInDestroy.add(second.limit);
            };
            if (wholeContext) context.close();
            else context.getDefaultListableBeanFactory().destroySingleton("second");

            assertThat(seenInDestroy).containsExactly(3, Set.of(), 3);
            assertThat(first.limit).isEqualTo(8);
            assertThat(events).extracting(MarzEvent::getSource).containsExactly(first);
            assertThat(registry.getTotalBindingCount()).isEqualTo(wholeContext ? 0 : 1);
        }
    }
}
