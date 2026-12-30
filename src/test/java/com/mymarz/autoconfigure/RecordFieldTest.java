package com.mymarz.autoconfigure;

import com.mymarz.annotation.Marz;
import com.mymarz.annotation.MarzType;
import com.mymarz.core.ConfigSource;
import com.mymarz.core.ConfigSourceResolver;
import com.mymarz.core.MarzEvent;
import com.mymarz.core.MarzRegistry;
import com.mymarz.core.SourceStatus;
import com.mymarz.platform.PlatformAgent;
import com.mymarz.platform.RegistrationHandler;
import com.mymarz.source.FileConfigSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ApplicationContext;
import org.springframework.context.event.EventListener;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/** A field that takes a map of the document as one record. */
@ExtendWith(OutputCaptureExtension.class)
class RecordFieldTest {

    private static final String SECRET = "marker-4711";

    record Bounds(int min, int max) {
        Bounds {
            if (min > max) throw new IllegalArgumentException("min " + min + " is above " + max);
        }

        /** Equality is not needed to notice a change. */
        @Override public boolean equals(Object other) { throw new IllegalStateException("synthetic"); }
        @Override public int hashCode() { return 1; }
    }

    static class Settings {
        @Marz(key = "bounds", type = MarzType.RECORD)
        volatile Bounds bounds;
        @Marz(key = "flag", defaultValue = "0")
        volatile int flag;
        final List<MarzEvent> changes = new CopyOnWriteArrayList<>();
        final List<MarzEvent> failures = new CopyOnWriteArrayList<>();

        @EventListener
        void on(MarzEvent event) {
            if (event.getKey().equals("bounds")) (event.isFailure() ? failures : changes).add(event);
        }

        String limits() {
            Bounds current = bounds;
            return current == null ? "none" : current.min + "," + current.max;
        }
    }

    static class WithDefault {
        @Marz(key = "bounds", type = MarzType.RECORD, defaultValue = "{\"min\": 3, \"max\": 4}")
        volatile Bounds bounds;
    }

    @TempDir Path dir;
    private Path file;

    @BeforeEach
    void setUp() {
        file = dir.resolve("a.yml");
    }

    private ApplicationContextRunner runner() {
        return new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(MarzAutoConfiguration.class))
                .withPropertyValues("marz.default-source=file://" + file);
    }

    /** Write a document and check the file once, on this thread. */
    private void update(ApplicationContext context, String document) throws Exception {
        Files.writeString(file, document);
        check(context);
    }

    private static void check(ApplicationContext context) throws Exception {
        Method poll = FileConfigSource.class.getDeclaredMethod("safetyNetPoll");
        poll.setAccessible(true);
        for (ConfigSource source : context.getBean(ConfigSourceResolver.class).getAllSources()) poll.invoke(source);
    }

    /** From now on, the files are only checked by the test. */
    private static void stopWatching(ApplicationContext context) throws Exception {
        for (ConfigSource source : context.getBean(ConfigSourceResolver.class).getAllSources()) source.stop();
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (thread.getName().startsWith("marz-watcher-")) thread.join(10_000);
        }
    }

    private static SourceStatus status(ApplicationContext context) {
        return context.getBean(ConfigSourceResolver.class).getSourceStatuses().get("file-1");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "a.yml        | bounds: {min: MIN, max: MAX}",
            "a.yml        | {bounds.min: MIN, bounds.max: MAX}",
            "a.yml        | {bounds: {min: MIN}, bounds.max: MAX}",
            "a.yml        | bounds: '{\"min\": MIN, \"max\": MAX}'",
            "a.yml        | bounds: {max: MAX, other: 1, min: 'MIN'}",
            "a.json       | {\"bounds\": {\"min\": MIN, \"max\": MAX}}",
            "a.json       | {\"bounds\": \"{\\\"min\\\": MIN, \\\"max\\\": MAX}\"}",
            "a.properties | bounds={\"min\": MIN, \"max\": MAX}",
            "a.properties | bounds.min=MIN\\nbounds.max=MAX"})
    @DisplayName("a map, dotted keys or JSON text become a record, at startup and in one step later")
    void formats(String name, String document) throws Exception {
        file = dir.resolve(name);
        String template = document.replace("\\n", "\n");
        Files.writeString(file, template.replace("MIN", "1").replace("MAX", "5"));
        runner().withBean(Settings.class).run(context -> {
            Settings settings = context.getBean(Settings.class);
            assertThat(settings.limits()).isEqualTo("1,5");
            stopWatching(context);
            Bounds before = settings.bounds;

            update(context, template.replace("MIN", "2").replace("MAX", "9"));

            assertThat(settings.limits()).isEqualTo("2,9");
            assertThat(before.max).as("a record that was read before").isEqualTo(5);
            assertThat(settings.changes).hasSize(1);
            assertThat(settings.failures).isEmpty();
        });
    }

    @Test
    @DisplayName("values that the constructor rejects leave the last record, and the same document twice changes nothing")
    void rejectedByConstructor(CapturedOutput output) throws Exception {
        Files.writeString(file, "bounds: {min: 1, max: 5}\n");
        runner().withBean(Settings.class).run(context -> {
            Settings settings = context.getBean(Settings.class);
            stopWatching(context);

            update(context, "bounds: {min: 8, max: 5}\nflag: 1\n");
            assertThat(settings.limits()).isEqualTo("1,5");
            assertThat(settings.flag).as("a setting next to it").isEqualTo(1);
            assertThat(status(context).pendingSettings()).isEqualTo(1);
            assertThat(settings.failures).singleElement().satisfies(event -> {
                assertThat(event.getNewValue()).isNull();
                assertThat(event.getFailure()).hasMessage("the constructor of Bounds failed (IllegalArgumentException)").hasNoCause();
            });

            update(context, "bounds: {min: 2, max: 9}\nflag: 1\n");
            assertThat(settings.limits()).isEqualTo("2,9");
            assertThat(status(context).pendingSettings()).isZero();
            Bounds published = settings.bounds;

            update(context, "flag: 1\nbounds: {max: 9, min: 2}\n");
            assertThat(settings.bounds).isSameAs(published);
            assertThat(settings.changes).singleElement().satisfies(event -> {
                assertThat(event.getOldValue()).isNull();
                assertThat(event.getNewValue()).isNull();
                assertThat(event.toString()).startsWith("MarzEvent{key='bounds', source='file:");
            });
        });
        assertThat(output.getAll()).contains("could not apply record 'bounds'").doesNotContain("is above");
    }

    private static final List<String> REJECTED = List.of(
            "bounds: {min: 2}", "bounds: {min: 2, max: null}", "bounds: {min: 2, max: ''}", "bounds: {min: 2, max: nine}",
            "bounds: {min: 2, max: 9.5}", "bounds: {min: 2, max: 99999999999}", "bounds: {min: 2, max: {value: 9}}",
            "bounds: {min: 2, max: [9]}", "bounds: {min: 2, max: {}}", "bounds: {min: 2, max: []}",
            "bounds: {}", "bounds: []", "bounds: null", "bounds: ''", "bounds: 7", "bounds: [2, 9]",
            "bounds: '{\"min\": 2'", "bounds: '{\"min\": 2}'", "bounds: '{\"min\": 2, \"max\": null}'", "bounds: '{\"min\": 2, \"max\": [9]}'",
            "bounds: 'null'", "bounds: '[2, 9]'", "bounds: '{\"min\": 2, \"max\": 9} 1'", "bounds: '{\"min\": 2, \"max\": 9, \"max\": 8}'",
            // Without a rule for the order, these could be read in more than one way.
            "bounds: {min: 2, max: 9}\nbounds.max: 8", "bounds.max: 8\nbounds: {min: 2, max: 9}",
            "bounds: {min: 2, max: 9}\nbounds.max: 9", "bounds: {min: 2, max: 9}\nbounds.max.value: 9",
            "bounds: '{\"min\": 2, \"max\": 9}'\nbounds.max: 9", "bounds.max: 9\nbounds: '{\"min\": 2, \"max\": 9}'",
            "bounds: null\nbounds.min: 2\nbounds.max: 9", "bounds: {min: 2, max: 9}\nbounds.max: null",
            "bounds: {min: 2, max: 9, max: 8}", "bounds: {min: 2, max: 9}\nbounds: {min: 3, max: 8}",
            "bounds: {min: 3, max: 8}\nbounds: {min: 2, max: 9}");

    @Test
    @DisplayName("an incomplete, invalid or ambiguous record leaves the last one, other settings apply, and a correction is enough")
    void rejected() throws Exception {
        String valid = "bounds: {min: 1, max: 5}\nflag: 0\n";
        Files.writeString(file, valid);
        runner().withBean(Settings.class).run(context -> {
            Settings settings = context.getBean(Settings.class);
            stopWatching(context);
            for (String candidate : REJECTED) {
                Bounds before = settings.bounds;
                update(context, candidate + "\nflag: 1\n");
                assertThat(settings.bounds).as(candidate).isSameAs(before);
                assertThat(settings.flag).as(candidate).isEqualTo(1);
                assertThat(settings.failures).as(candidate).hasSize(1);
                assertThat(status(context).pendingSettings()).as(candidate).isEqualTo(1);
                assertThat(status(context).isFailing()).as("the document is valid").isFalse();

                check(context);
                assertThat(settings.failures).as("tried again").hasSize(2);
                assertThat(settings.changes).as(candidate).isEmpty();

                update(context, "bounds: {min: 2, max: 9}\nflag: 1\n");
                assertThat(settings.limits()).as(candidate).isEqualTo("2,9");
                assertThat(settings.changes).as(candidate).hasSize(1);
                assertThat(status(context).pendingSettings()).isZero();
                update(context, valid);
                settings.changes.clear();
                settings.failures.clear();
            }
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"bounds\": {\"min\": 2, \"max\": 9}, \"bounds.max\": 8}", "{\"bounds.max\": 8, \"bounds\": {\"min\": 2, \"max\": 9}}",
            "{\"bounds\": {\"min\": 2, \"max\": 8, \"max\": 9}}", "{\"list\": [{\"a\": 1, \"a\": 2}], \"bounds\": {\"min\": 2, \"max\": 9}, \"bounds\": {}}"})
    @DisplayName("two entries for one component are rejected in JSON too, in any order")
    void ambiguousJson(String candidate) throws Exception {
        file = dir.resolve("a.json");
        Files.writeString(file, candidate);
        runner().withBean(Settings.class).withBean(WithDefault.class).run(context -> {
            assertThat(context.getBean(Settings.class).bounds).isNull();
            assertThat(context.getBean(WithDefault.class).bounds.max).isEqualTo(4);
        });
    }

    @Test
    @DisplayName("a broken or blank document changes nothing, and a removed record goes back to its default if it has one")
    void removal() throws Exception {
        Files.writeString(file, "bounds: {min: 1, max: 5}\nflag: 1\n");
        runner().withBean(Settings.class).withBean(WithDefault.class).run(context -> {
            Settings settings = context.getBean(Settings.class);
            WithDefault withDefault = context.getBean(WithDefault.class);
            stopWatching(context);

            for (String document : List.of("bounds: {min: 2, max: 9", " \n", "[]")) {
                update(context, document);
                assertThat(settings.limits()).isEqualTo("1,5");
                assertThat(withDefault.bounds.max).isEqualTo(5);
                assertThat(settings.flag).isEqualTo(1);
            }
            assertThat(settings.changes).isEmpty();

            update(context, "flag: 2\n");
            assertThat(settings.flag).isEqualTo(2);
            assertThat(settings.limits()).as("without a default").isEqualTo("1,5");
            assertThat(withDefault.bounds.max).as("with a default").isEqualTo(4);
            assertThat(status(context).pendingSettings()).isZero();

            update(context, "bounds: {}\nflag: 2\n");
            assertThat(status(context).pendingSettings()).as("an empty map is not a removal").isEqualTo(1);
            update(context, "flag: 2\n");
            assertThat(status(context).pendingSettings()).isZero();

            update(context, "bounds: {min: 1, max: 5}\nflag: 2\n");
            assertThat(withDefault.bounds.max).isEqualTo(5);
        });
    }

    static class WithInitializer {
        @Marz(key = "bounds", type = MarzType.RECORD)
        volatile Bounds bounds = new Bounds(1, 5);
    }

    @Test
    @DisplayName("without a valid record at startup, the field has its default, its initializer or null, and takes the first valid one")
    void startup(CapturedOutput output) throws Exception {
        for (String document : new String[] {"bounds: {min: 8, max: 5}\n", "flag: 1\n", null}) {
            if (document != null) Files.writeString(file, document);
            else Files.delete(file);
            runner().withBean(Settings.class).withBean(WithDefault.class).withBean(WithInitializer.class).run(context -> {
                Settings settings = context.getBean(Settings.class);
                assertThat(settings.bounds).isNull();
                assertThat(context.getBean(WithDefault.class).bounds.max).isEqualTo(4);
                assertThat(context.getBean(WithInitializer.class).bounds.max).isEqualTo(5);
                stopWatching(context);
                Bounds initial = context.getBean(WithInitializer.class).bounds;

                update(context, "bounds: {min: 1, max: 5}\n");
                assertThat(settings.limits()).isEqualTo("1,5");
                assertThat(context.getBean(WithDefault.class).bounds.max).isEqualTo(5);
                assertThat(context.getBean(WithInitializer.class).bounds).as("the same values").isSameAs(initial);
            });
        }
        assertThat(output.getAll()).contains("The record 'bounds'", "cannot be used: the constructor of Bounds failed").doesNotContain("is above");
    }

    @Test
    @DisplayName("a bean that is created later gets the record of the last valid document, and is updated until it is removed")
    void lateBean() throws Exception {
        Files.writeString(file, "bounds: {min: 1, max: 5}\n");
        runner().withBean(Settings.class).run(context -> {
            stopWatching(context);
            update(context, "bounds: {min: 2, max: 9}\n");
            var factory = context.getAutowireCapableBeanFactory();
            WithDefault late = new WithDefault();
            factory.initializeBean(late, "late");
            assertThat(late.bounds.max).isEqualTo(9);
            update(context, "bounds: {min: 2, max: 10}\n");
            assertThat(late.bounds.max).isEqualTo(10);

            factory.destroyBean(late);
            update(context, "bounds: {min: 2, max: 11}\n");
            assertThat(late.bounds.max).isEqualTo(10);
            assertThat(context.getBean(Settings.class).limits()).isEqualTo("2,11");
        });
    }

    record Plain(int min, int max) {}

    static class NotDeclared {
        @Marz(key = "bounds", defaultValue = "{\"min\": 3, \"max\": 4}")
        volatile Plain bounds;
        @Marz(key = "bounds.max")
        volatile int max;
        @Marz(key = "ports.0")
        volatile int port;
    }

    @Test
    @DisplayName("fields of other types behave as before, also next to a record")
    void otherFields() throws Exception {
        Files.writeString(file, "bounds: {min: 1, max: 5}\nports: [80]\n");
        runner().withBean(NotDeclared.class).withBean(Settings.class).run(context -> {
            NotDeclared others = context.getBean(NotDeclared.class);
            assertThat(others.bounds.max).isEqualTo(4);
            assertThat(others.max).isEqualTo(5);
            assertThat(others.port).isEqualTo(80);
            stopWatching(context);

            update(context, "bounds: {min: 8, max: 7}\nports: [81]\n");
            assertThat(others.max).as("on its own").isEqualTo(7);
            assertThat(others.port).isEqualTo(81);
            assertThat(context.getBean(Settings.class).limits()).isEqualTo("1,5");

            update(context, "bounds: '{\"min\": 1, \"max\": 6}'\n");
            assertThat(others.bounds.max).isEqualTo(6);
            assertThat(others.max).as("without a default").isEqualTo(7);
            assertThat(context.getBean(Settings.class).limits()).isEqualTo("1,6");
        });
    }

    record Empty() {}
    record Nested(Bounds bounds) {}

    static class NoRecord {
        @Marz(key = "bounds", type = MarzType.RECORD) volatile String bounds;
    }
    static class NoComponents {
        @Marz(key = "bounds", type = MarzType.RECORD) volatile Empty bounds;
    }
    static class UnsupportedComponent {
        @Marz(key = "bounds", type = MarzType.RECORD) volatile Nested bounds;
    }
    static class IncompleteDefault {
        @Marz(key = "bounds", type = MarzType.RECORD, defaultValue = "{\"min\": 4711}") volatile Bounds bounds;
    }
    static class RejectedDefault {
        @Marz(key = "bounds", type = MarzType.RECORD, defaultValue = "{\"min\": 4711, \"max\": 1}") volatile Bounds bounds;
    }
    static class WithRange {
        @Marz(key = "bounds", type = MarzType.RECORD, max = "4711") volatile Bounds bounds;
    }

    private void assertRefused(Class<?> bean, String message) {
        runner().withUserConfiguration(bean).run(context -> assertThat(context).getFailure().rootCause()
                .satisfies(e -> assertThat(e.getMessage()).contains(message)));
        runner().withUserConfiguration(bean).run(context -> {
            for (Throwable e = context.getStartupFailure(); e != null; e = e.getCause()) assertThat(e.getMessage()).doesNotContain("4711");
        });
    }

    @Test
    @DisplayName("a declaration that can never work stops the startup, without quoting a default")
    void declarations() {
        assertRefused(NoRecord.class, "String is not a record");
        assertRefused(NoComponents.class, "Empty has no components");
        assertRefused(UnsupportedComponent.class, "component 'bounds' of Nested has the type Bounds");
        assertRefused(IncompleteDefault.class, "'max' in 'bounds' is missing or null");
        assertRefused(RejectedDefault.class, "the constructor of Bounds failed");
        assertRefused(WithRange.class, "not on Bounds");
    }

    record Login(String user, String password) {}

    static class Whole {
        @Marz(key = "login", type = MarzType.RECORD, defaultValue = "{\"user\": \"none\", \"password\": \"default-" + SECRET + "\"}")
        volatile Login login;
    }
    static class WholeSensitive {
        @Marz(key = "login", type = MarzType.RECORD, sensitive = true)
        volatile Login login;
    }
    static class Password {
        @Marz(key = "login.password", sensitive = true)
        volatile String password;
    }
    static class PasswordNotDeclared {
        @Marz(key = "login.password", defaultValue = "none")
        volatile String password;
    }
    static class User {
        @Marz(key = "login.user", defaultValue = "nobody")
        volatile String user;
    }

    static class Events {
        final List<MarzEvent> all = new CopyOnWriteArrayList<>();
        @EventListener void on(MarzEvent event) { all.add(event); }
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    @DisplayName("a sensitive component masks the record, and a sensitive record its components, whichever field comes first")
    void sensitive(boolean component, boolean first, CapturedOutput output) throws Exception {
        List<Class<?>> beans = new ArrayList<>(component
                ? List.of(Password.class, Whole.class, User.class) : List.of(WholeSensitive.class, PasswordNotDeclared.class, User.class));
        if (!first) Collections.reverse(beans);
        Files.writeString(file, "login: {user: ann, password: " + SECRET + "}\n");
        List<String> frames = new CopyOnWriteArrayList<>();
        ApplicationContextRunner runner = runner().withBean(Events.class).withBean(SimpleMeterRegistry.class)
                .withPropertyValues("marz.health.enabled=true", "marz.write-back-enabled=true", "logging.level.com.mymarz=trace");
        for (Class<?> bean : beans) runner = runner.withUserConfiguration(bean);
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            stopWatching(context);
            update(context, "login: {user: bob, password: " + SECRET + "-2}\n");
            update(context, "login: {user: bob, password: [" + SECRET + "-3]}\n");
            update(context, "login: {user: eve, password: " + SECRET + "-4}\n");

            MarzRegistry registry = context.getBean(MarzRegistry.class);
            MarzProperties.Platform config = new MarzProperties.Platform();
            RegistrationHandler handler = new RegistrationHandler(registry, new PlatformAgent(config, List.of()) {
                @Override public boolean isConnected() { return true; }
                @Override public boolean send(String message) { return frames.add(message); }
            }, config, "app", "test");
            handler.onConnect();
            handler.onDisconnect();
            assertThat(frames).isNotEmpty().allSatisfy(frame -> assertThat(frame).contains("\"login\"", "***").doesNotContain(SECRET));

            List<MarzEvent> events = context.getBean(Events.class).all;
            assertThat(events).extracting(MarzEvent::getKey).contains("login", "login.password", "login.user");
            assertThat(events).allSatisfy(event -> assertThat(event + "|" + event.getOldValue() + "|" + event.getNewValue() + "|" + event.getFailure())
                    .doesNotContain(SECRET));
            assertThat(registry.getSettingStates().values().toString()).doesNotContain(SECRET);
            context.getBean(SimpleMeterRegistry.class).getMeters().forEach(m -> assertThat(m.getId().toString()).doesNotContain(SECRET, "login"));

            // The other component is masked only if the whole record is sensitive.
            assertThat(registry.getSettingStatesByKey().get("login.user").sensitive()).isEqualTo(!component);
            assertThat(registry.getSensitiveSources("login")).hasSize(1);
        });
        assertThat(output.getAll()).contains("'login'").doesNotContain(SECRET);
        assertThat(Files.readString(file)).isEqualTo("login: {user: eve, password: " + SECRET + "-4}\n");
    }

    @Test
    @DisplayName("write-back adds no default of a record, and leaves the map of a record alone")
    void writeBack() throws Exception {
        Files.writeString(file, "flag: 1\n");
        ApplicationContextRunner runner = runner().withPropertyValues("marz.write-back-enabled=true").withBean(Whole.class).withBean(Password.class);
        runner.run(context -> assertThat(context.getBean(Whole.class).login.user).isEqualTo("none"));
        assertThat(Files.readString(file)).isEqualTo("flag: 1\n");

        // The field that is not declared as a record has a default for the whole map.
        String nested = "bounds: {min: 1}\n";
        Files.writeString(file, nested);
        runner().withPropertyValues("marz.write-back-enabled=true").withBean(NotDeclared.class).withBean(WithDefault.class)
                .run(context -> assertThat(context.getBean(WithDefault.class).bounds.max).isEqualTo(4));
        assertThat(Files.readString(file)).isEqualTo(nested);
        try (var files = Files.list(dir)) {
            assertThat(files).as("no temporary files").containsExactly(file);
        }
    }

    @Test
    @DisplayName("the platform cannot change a record, not even with an authorized override")
    void platform() throws Exception {
        Files.writeString(file, "bounds: {min: 1, max: 5}\n");
        runner().withBean(Settings.class).run(context -> {
            MarzRegistry registry = context.getBean(MarzRegistry.class);
            var change = registry.acceptPlatformChange("bounds", "{\"min\": 2, \"max\": 9}", true);
            assertThat(change.isBound()).isTrue();
            assertThat(change.hasTargets()).isFalse();
            assertThat(registry.getPlatformTargets("bounds", true)).isEmpty();
            assertThat(change.apply()).isEmpty();
            assertThat(context.getBean(Settings.class).limits()).isEqualTo("1,5");
        });
    }
}
