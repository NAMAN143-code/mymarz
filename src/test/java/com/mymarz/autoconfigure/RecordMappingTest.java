package com.mymarz.autoconfigure;

import com.mymarz.annotation.Marz;
import com.mymarz.annotation.MarzType;
import com.mymarz.core.ConfigSourceResolver;
import com.mymarz.core.MarzEvent;
import com.mymarz.core.MarzRegistry;
import com.mymarz.core.SourceDocument;
import com.mymarz.type.MarzRangeException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ApplicationContext;
import org.springframework.context.event.EventListener;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.mymarz.autoconfigure.SourceChecks.check;
import static com.mymarz.autoconfigure.SourceChecks.status;
import static com.mymarz.autoconfigure.SourceChecks.stopWatching;
import static org.assertj.core.api.Assertions.assertThat;

/** A record whose components take settings that have no common parent. */
@ExtendWith(OutputCaptureExtension.class)
class RecordMappingTest {

    /** Runs in the constructor of the next records, which is application code during an update. */
    private static volatile Runnable whenCreated = () -> { };

    record Limits(@Marz(key = "quota.min", min = "0") int min, @Marz(key = "burst.max", max = "1000") int max) {
        Limits {
            whenCreated.run();
            if (min > max) throw new IllegalArgumentException("synthetic " + min);
        }
    }

    static class Settings {
        @Marz(key = "limits", type = MarzType.RECORD)
        volatile Limits limits;
        @Marz(key = "burst.max", defaultValue = "7")
        volatile int single;
        @Marz(key = "flag", defaultValue = "0")
        volatile int flag;
        final List<MarzEvent> changes = new CopyOnWriteArrayList<>();
        final List<MarzEvent> failures = new CopyOnWriteArrayList<>();
        /** What the field held when each change was announced. */
        final List<String> announced = new CopyOnWriteArrayList<>();
        volatile boolean failingListener;

        @EventListener
        void on(MarzEvent event) {
            if (!event.getKey().equals("limits")) return;
            (event.isFailure() ? failures : changes).add(event);
            if (!event.isFailure()) announced.add(text(limits));
            if (failingListener) throw new IllegalStateException("synthetic");
        }
    }

    @TempDir Path dir;
    private Path file;

    @BeforeEach
    void setUp() throws Exception {
        file = Files.writeString(dir.resolve("a.yml"), document(1, 10, 0));
    }

    @AfterEach
    void tearDown() {
        whenCreated = () -> { };
    }

    private static String text(Limits limits) {
        return limits == null ? "none" : limits.min + "," + limits.max;
    }

    private static String document(int min, int max, int flag) {
        return "quota: {min: " + min + "}\nburst: {max: " + max + "}\nflag: " + flag + "\n";
    }

    private ApplicationContextRunner runner() {
        return new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(MarzAutoConfiguration.class))
                .withPropertyValues("marz.default-source=file://" + file);
    }

    private void update(ApplicationContext context, String document) throws Exception {
        Files.writeString(file, document);
        check(context);
    }

    @Test
    @DisplayName("every document gives one complete record or leaves the last one, and only changes are announced")
    void sequence(CapturedOutput output) throws Exception {
        runner().withBean(Settings.class).run(context -> {
            Settings settings = context.getBean(Settings.class);
            stopWatching(context);
            assertThat(text(settings.limits)).isEqualTo("1,10");
            Limits captured = settings.limits;

            update(context, document(1, 12, 0));
            assertThat(text(settings.limits)).as("one of the settings changed").isEqualTo("1,12");
            assertThat(text(captured)).as("read before the change").isEqualTo("1,10");
            Limits published = settings.limits;

            update(context, document(20, 12, 1));
            assertThat(settings.limits).as("the constructor rejects it").isSameAs(published);
            assertThat(settings.flag).isEqualTo(1);
            assertThat(status(context).pendingSettings()).isEqualTo(1);

            update(context, "quota: {min: 20}\nflag: 2\n");
            assertThat(settings.limits).as("a setting is missing").isSameAs(published);
            assertThat(settings.flag).isEqualTo(2);
            assertThat(settings.single).as("a field of its own").isEqualTo(7);
            assertThat(status(context).pendingSettings()).isEqualTo(1);

            update(context, " \n");
            assertThat(settings.limits).as("a blank document").isSameAs(published);

            update(context, document(1, 12, 2));
            assertThat(settings.limits).as("back to the last record").isSameAs(published);
            assertThat(status(context).pendingSettings()).isZero();
            check(context);

            update(context, document(20, 12, 2));
            update(context, document(20, 30, 2));
            assertThat(text(settings.limits)).as("a correction of the other setting").isEqualTo("20,30");
            assertThat(status(context).pendingSettings()).isZero();

            assertThat(settings.announced).containsExactly("1,12", "20,30");
            assertThat(settings.changes).allSatisfy(event -> {
                assertThat(event.getOldValue()).isNull();
                assertThat(event.getUnmaskedNewValue()).isNull();
                assertThat(event.toString()).isEqualTo("MarzEvent{key='limits', source='" + event.getConfigSource() + "'}");
            });
            assertThat(settings.failures).hasSize(3);
        });
        assertThat(output.getAll()).contains("the constructor of Limits failed").doesNotContain("synthetic 20");
    }

    @Test
    @DisplayName("values outside the range of a component, null and two entries for one setting are rejected")
    void rejected() throws Exception {
        runner().withBean(Settings.class).run(context -> {
            Settings settings = context.getBean(Settings.class);
            stopWatching(context);
            Limits before = settings.limits;
            for (String candidate : List.of(document(-1, 10, 0), document(1, 1001, 0))) {
                update(context, candidate);
                assertThat(settings.failures.get(settings.failures.size() - 1).getFailure()).isInstanceOf(MarzRangeException.class);
            }
            for (String candidate : List.of("quota: {min: 2}\nburst: {max: null}", "quota: {min: 2}\nburst: 5", "{}",
                    "quota: {min: 2}\nburst: {max: 9}\nburst.max: 8", "burst.max: 8\nquota: {min: 2}\nburst: {max: 9}",
                    "limits: '{\"min\": 2, \"max\": 9}'", "limits: {min: 2, max: 9}")) {
                int failures = settings.failures.size();
                update(context, candidate);
                assertThat(settings.limits).as(candidate).isSameAs(before);
                assertThat(settings.failures).as(candidate).hasSize(failures + 1);
                assertThat(status(context).pendingSettings()).as(candidate).isEqualTo(1);
            }
            assertThat(settings.changes).isEmpty();
            update(context, "quota.min: 2\nburst.max: 9\n");
            assertThat(text(settings.limits)).isEqualTo("2,9");
        });
    }

    static class WithDefault {
        @Marz(key = "limits", type = MarzType.RECORD, defaultValue = "{\"min\": 3, \"max\": 4}")
        volatile Limits limits;
    }

    @Test
    @DisplayName("an incomplete document at startup leaves the default or null, until a document has all settings")
    void startup() throws Exception {
        Files.writeString(file, "quota: {min: 2}\nflag: 0\n");
        runner().withBean(Settings.class).withBean(WithDefault.class).run(context -> {
            Settings settings = context.getBean(Settings.class);
            WithDefault withDefault = context.getBean(WithDefault.class);
            stopWatching(context);
            assertThat(settings.limits).isNull();
            assertThat(text(withDefault.limits)).isEqualTo("3,4");

            update(context, "quota: {min: 2}\nflag: 1\n");
            assertThat(settings.limits).isNull();
            assertThat(status(context).pendingSettings()).isEqualTo(1);

            update(context, document(2, 9, 1));
            assertThat(text(settings.limits)).isEqualTo("2,9");
            assertThat(text(withDefault.limits)).isEqualTo("2,9");

            update(context, "flag: 2\n");
            assertThat(text(withDefault.limits)).as("incomplete, so the default is not used").isEqualTo("2,9");
            assertThat(status(context).pendingSettings()).isEqualTo(1);
        });
    }

    static class Narrow {
        @Marz(key = "burst.max", max = "10")
        volatile int max;
    }

    @Test
    @DisplayName("a bean that is created later never combines settings of different documents")
    void lateBean() throws Exception {
        runner().withBean(Narrow.class).run(context -> {
            stopWatching(context);
            // The field that rejects the new value makes the source return the old one for it.
            update(context, document(5, 12, 0));
            assertThat(context.getBean(ConfigSourceResolver.class).getAllSources().iterator().next().resolve("burst.max")).isEqualTo("10");
            Settings late = new Settings();
            context.getAutowireCapableBeanFactory().initializeBean(late, "late");
            assertThat(text(late.limits)).isEqualTo("5,12");
        });
    }

    @Test
    @DisplayName("a document that arrives while a field is being registered is not lost")
    void updateDuringRegistration() throws Exception {
        runner().run(context -> {
            ConfigSourceResolver sources = context.getBean(ConfigSourceResolver.class);
            sources.resolve("file://" + file);
            stopWatching(context);
            whenCreated = () -> {
                whenCreated = () -> { };
                try {
                    update(context, document(20, 30, 0));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            };
            Settings late = new Settings();
            context.getAutowireCapableBeanFactory().initializeBean(late, "late");
            assertThat(text(late.limits)).isEqualTo("20,30");
        });
    }

    @Test
    @DisplayName("a listener that fails does not undo or repeat the change")
    void failingListener() throws Exception {
        runner().withBean(Settings.class).run(context -> {
            Settings settings = context.getBean(Settings.class);
            stopWatching(context);
            settings.failingListener = true;
            update(context, document(1, 12, 0));
            check(context);
            assertThat(settings.announced).containsExactly("1,12");
            assertThat(status(context).pendingSettings()).isZero();
        });
    }

    @Test
    @DisplayName("a field that is removed while its record is validated is not changed, announced or tried again")
    void removedDuringValidation() throws Exception {
        for (boolean valid : new boolean[] {true, false}) {
            Files.writeString(file, document(1, 10, 0));
            runner().withBean(Settings.class).run(context -> {
                Settings settings = context.getBean(Settings.class);
                stopWatching(context);
                Limits before = settings.limits;
                whenCreated = () -> context.getBean(MarzRegistry.class).unregister(settings);
                update(context, valid ? document(1, 12, 0) : document(20, 12, 0));
                whenCreated = () -> { };
                assertThat(settings.limits).isSameAs(before);
                assertThat(settings.changes).isEmpty();
                assertThat(settings.failures).isEmpty();
                assertThat(status(context).pendingSettings()).isZero();
            });
        }
    }

    @Test
    @Timeout(60)
    @DisplayName("while an update waits, readers get the last record, and then all of them the new one")
    void readersDuringUpdate() throws Exception {
        ExecutorService threads = Executors.newFixedThreadPool(5);
        try {
            runner().withBean(Settings.class).run(context -> {
                Settings settings = context.getBean(Settings.class);
                stopWatching(context);
                CountDownLatch validating = new CountDownLatch(1);
                CountDownLatch release = new CountDownLatch(1);
                whenCreated = () -> {
                    validating.countDown();
                    try {
                        assertThat(release.await(30, TimeUnit.SECONDS)).isTrue();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                };
                Future<?> update = threads.submit(() -> {
                    update(context, document(20, 30, 0));
                    return null;
                });
                assertThat(validating.await(30, TimeUnit.SECONDS)).isTrue();
                assertThat(settings.single).as("fields of their own are not delayed").isEqualTo(30);
                List<Future<Limits>> readers = new ArrayList<>();
                for (int i = 0; i < 4; i++) readers.add(threads.submit(() -> settings.limits));
                for (Future<Limits> reader : readers) assertThat(text(reader.get(30, TimeUnit.SECONDS))).isEqualTo("1,10");
                release.countDown();
                update.get(30, TimeUnit.SECONDS);
                for (int i = 0; i < 4; i++) assertThat(text(threads.submit(() -> settings.limits).get(30, TimeUnit.SECONDS))).isEqualTo("20,30");
                assertThat(readers).allSatisfy(reader -> assertThat(text(reader.get())).isEqualTo("1,10"));
            });
        } finally {
            threads.shutdownNow();
        }
    }

    @Test
    @Timeout(60)
    @DisplayName("readers never see settings of two documents, whichever setting comes first")
    void alternatingDocuments() throws Exception {
        ExecutorService threads = Executors.newFixedThreadPool(4);
        try {
            runner().withBean(Settings.class).run(context -> {
                Settings settings = context.getBean(Settings.class);
                stopWatching(context);
                MarzRegistry registry = context.getBean(MarzRegistry.class);
                CyclicBarrier start = new CyclicBarrier(5);
                CountDownLatch end = new CountDownLatch(1);
                List<Future<Set<String>>> readers = new ArrayList<>();
                for (int i = 0; i < 4; i++) {
                    readers.add(threads.submit(() -> {
                        Set<String> seen = new HashSet<>();
                        start.await(30, TimeUnit.SECONDS);
                        while (end.getCount() > 0) seen.add(text(settings.limits));
                        return seen;
                    }));
                }
                start.await(30, TimeUnit.SECONDS);
                for (int i = 1; i <= 20_000; i++) {
                    Map<String, String> document = new LinkedHashMap<>();
                    boolean high = i % 2 == 1;
                    if (i % 4 < 2) document.put("quota.min", high ? "20" : "1");
                    document.put("burst.max", high ? "30" : "10");
                    document.put("quota.min", high ? "20" : "1");
                    assertThat(registry.onSourceChange("file://" + file, document, new SourceDocument(document, Set.of(), Set.of()))).isEmpty();
                }
                end.countDown();
                for (Future<Set<String>> reader : readers) {
                    assertThat(reader.get(30, TimeUnit.SECONDS)).isNotEmpty().isSubsetOf("1,10", "20,30");
                }
                assertThat(settings.changes).hasSize(20_000);
            });
        } finally {
            threads.shutdownNow();
        }
    }

    record OtherSource(@Marz(key = "a") int a, @Marz(key = "b", source = "https://user:4711@localhost/b") int b) {}
    record OwnDefault(@Marz(key = "a", defaultValue = "4711") int a) {}
    record WrongRange(@Marz(key = "a", min = "2", max = "1") int a) {}
    record NoKey(@Marz(key = "") int a) {}
    record SameSource(@Marz(key = "quota.min", source = "file://target/same.yml") int a) {}

    static class WithOtherSource {
        @Marz(key = "r", type = MarzType.RECORD) volatile OtherSource value;
    }
    static class WithOwnDefault {
        @Marz(key = "r", type = MarzType.RECORD) volatile OwnDefault value;
    }
    static class WithWrongRange {
        @Marz(key = "r", type = MarzType.RECORD) volatile WrongRange value;
    }
    static class WithNoKey {
        @Marz(key = "r", type = MarzType.RECORD) volatile NoKey value;
    }
    static class DefaultOutOfRange {
        @Marz(key = "r", type = MarzType.RECORD, defaultValue = "{\"min\": -4711, \"max\": 1}") volatile Limits value;
    }
    static class InitializerOutOfRange {
        @Marz(key = "r", type = MarzType.RECORD) volatile Limits value = new Limits(-4711, 1);
    }
    static class WithSameSource {
        @Marz(key = "r", type = MarzType.RECORD, source = "file:target/./same.yml") volatile SameSource value;
    }

    private void assertRefused(Class<?> bean, String message) {
        runner().withUserConfiguration(bean).run(context -> {
            assertThat(context).hasFailed();
            StringBuilder messages = new StringBuilder();
            for (Throwable e = context.getStartupFailure(); e != null; e = e.getCause()) messages.append(e.getMessage()).append('\n');
            assertThat(messages).contains(message).doesNotContain("4711");
        });
    }

    @Test
    @DisplayName("a declaration that can never work stops the startup, without showing a source or a value")
    void declarations() {
        assertRefused(WithOtherSource.class, "component 'b' of OtherSource declares another source than the field");
        assertRefused(WithOwnDefault.class, "component 'a' of OwnDefault has a defaultValue");
        assertRefused(WithWrongRange.class, "component 'a' of WrongRange has an invalid range: min 2 is greater than max 1");
        assertRefused(WithNoKey.class, "component 'a' of NoKey has an empty key");
        assertRefused(DefaultOutOfRange.class, "has a defaultValue that is not a valid record: the value of 'quota.min' is outside");
        assertRefused(InitializerOutOfRange.class, "has an initializer that is not a valid record: the value of 'quota.min' is outside");
        runner().withUserConfiguration(WithSameSource.class).run(context -> assertThat(context).hasNotFailed());
    }

    record Login(@Marz(key = "user") String user, @Marz(key = "secret", sensitive = true) String password) {}

    static class SensitiveComponent {
        @Marz(key = "login", type = MarzType.RECORD) volatile Login login;
        @Marz(key = "user") volatile String user;
        @Marz(key = "secret") volatile String password;
    }

    @Test
    @DisplayName("a sensitive component masks the record and other fields with its setting, but not its other settings")
    void sensitiveComponent(CapturedOutput output) throws Exception {
        Files.writeString(file, "user: ann\nsecret: marker-1\n");
        runner().withBean(SensitiveComponent.class).run(context -> {
            stopWatching(context);
            update(context, "user: bob\nsecret: marker-2\n");
            assertThat(context.getBean(SensitiveComponent.class).login.password).isEqualTo("marker-2");
            var states = context.getBean(MarzRegistry.class).getSettingStatesByKey();
            assertThat(states.get("login").sensitive()).isTrue();
            assertThat(states.get("secret").sensitive()).isTrue();
            assertThat(states.get("user").sensitive()).isFalse();
            assertThat(states.toString()).doesNotContain("marker");
        });
        assertThat(output.getAll()).contains("ann -> bob").doesNotContain("marker");
    }
}
