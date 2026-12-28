package com.mymarz.core;

import com.mymarz.type.TypeCoercer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** Registrations that change on one thread while another one uses them. */
@Timeout(30)
class RegistrationLockTest {

    private static FieldBinding binding(Object bean, String key, Object initial) {
        return new FieldBinding(bean, "Bean", key, null, new AtomicReference<>(initial), String.class,
                key, "platform://marz", false);
    }

    @RepeatedTest(5)
    @DisplayName("the fields for all keys of a platform message are taken at the same moment")
    void oneCutoffForAllKeys() throws Exception {
        var registry = new MarzRegistry(event -> {}, new TypeCoercer());
        // Many keys in between, so that a lookup key by key takes long enough to be overtaken
        Map<String, String> message = new LinkedHashMap<>();
        message.put("first", "new");
        for (int i = 0; i < 20_000; i++) message.put("unused." + i, "new");
        message.put("last", "new");

        // Every bean registers "first" before "last". So a message that reaches its "last" was accepted
        // after both were registered, and has to reach its "first" as well.
        List<FieldBinding[]> beans = new ArrayList<>();
        for (int i = 0; i < 1_000; i++) {
            Object bean = new Object();
            beans.add(new FieldBinding[] {binding(bean, "first", "old"), binding(bean, "last", "old")});
        }
        var started = new CountDownLatch(1);
        var registering = CompletableFuture.runAsync(() -> {
            for (FieldBinding[] fields : beans) {
                registry.register("first", fields[0]);
                registry.register("last", fields[1]);
                started.countDown();
            }
        });
        started.await();
        registry.onPlatformChange(message, false);
        registering.get(20, TimeUnit.SECONDS);

        assertThat(beans).allSatisfy(fields -> {
            if (fields[1].ref().get().equals("new")) assertThat(fields[0].ref().get()).isEqualTo("new");
        });
        assertThat(beans.get(0)[1].ref().get()).isEqualTo("new");
    }

    /** Stops in {@code equals}, which is called while the field is locked for a write. */
    static class Slow {
        final CountDownLatch comparing = new CountDownLatch(1);
        final CountDownLatch resume = new CountDownLatch(1);

        @Override
        public boolean equals(Object other) {
            comparing.countDown();
            try {
                return !resume.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public int hashCode() {
            return 1;
        }
    }

    @Test
    @DisplayName("a removal that waits for a write does not hold up other beans")
    void waitingRemovalBlocksNobody() throws Exception {
        var registry = new MarzRegistry(event -> {}, new TypeCoercer());
        Object bean = new Object();
        Slow slow = new Slow();
        registry.register("slow", binding(bean, "slow", slow));
        var writing = CompletableFuture.runAsync(() -> registry.onPlatformChange(Map.of("slow", "x"), false));
        slow.comparing.await();
        var thread = new AtomicReference<Thread>();
        var removing = CompletableFuture.supplyAsync(() -> {
            thread.set(Thread.currentThread());
            return registry.unregister(bean);
        });
        while (thread.get() == null || thread.get().getState() != Thread.State.BLOCKED) Thread.sleep(5);

        FieldBinding other = binding(new Object(), "other", "old");
        CompletableFuture.runAsync(() -> {
            registry.register("other", other);
            registry.onPlatformChange(Map.of("other", "new"), false);
        }).get(5, TimeUnit.SECONDS);

        assertThat(other.ref().get()).isEqualTo("new");
        assertThat(removing).isNotDone();
        slow.resume.countDown();
        writing.get(5, TimeUnit.SECONDS);
        assertThat(removing.get(5, TimeUnit.SECONDS)).isEqualTo(1);
        assertThat(registry.getBindings("slow")).isEmpty();
    }
}
