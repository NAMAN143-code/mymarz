package com.mymarz.core;

import com.mymarz.annotation.Marz;
import com.mymarz.autoconfigure.MarzAutoConfiguration;
import com.mymarz.source.ConfigFileWriter;
import com.mymarz.source.ConfigFormatParser;
import com.mymarz.type.TypeCoercer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** Startup write-back when the fields of a missing setting declare different defaults, and the start after it. */
@Timeout(60)
class ConflictingDefaultsTest {

    private static final Path LINK = Path.of("target/conflicting-defaults/link.yml");
    private static final Path OTHER_FILE = Path.of("target/conflicting-defaults/other.yml");

    interface Limit {
        int value();
    }

    static class Three implements Limit {
        @Marz(key = "limit", defaultValue = "3") volatile int limit;
        @Override public int value() { return limit; }
    }

    static class AnotherThree implements Limit {
        @Marz(key = "limit", defaultValue = "3") volatile int limit;
        @Override public int value() { return limit; }
    }

    static class Seven implements Limit {
        @Marz(key = "limit", defaultValue = "7") volatile int limit;
        @Override public int value() { return limit; }
    }

    static class SensitiveSeven implements Limit {
        @Marz(key = "limit", defaultValue = "7", sensitive = true) volatile int limit;
        @Override public int value() { return limit; }
    }

    /** Its default cannot be converted, so the field keeps the initializer. */
    static class Invalid implements Limit {
        @Marz(key = "limit", defaultValue = "many") volatile int limit = 5;
        @Override public int value() { return limit; }
    }

    static class InitializerOnly implements Limit {
        @Marz(key = "limit") volatile int limit = 5;
        @Override public int value() { return limit; }
    }

    static class SevenThroughLink implements Limit {
        @Marz(key = "limit", source = "file://target/conflicting-defaults/link.yml", defaultValue = "7")
        volatile int limit;
        @Override public int value() { return limit; }
    }

    static class SevenInOtherFile implements Limit {
        @Marz(key = "limit", source = "file://target/conflicting-defaults/other.yml", defaultValue = "7")
        volatile int limit;
        @Override public int value() { return limit; }
    }

    static class SevenInInvalidPath implements Limit {
        @Marz(key = "limit", source = "file:///invalid\0path.yml", defaultValue = "7") volatile int limit;
        @Override public int value() { return limit; }
    }

    static class Flag {
        @Marz(key = "enabled", defaultValue = "true") volatile boolean enabled;
    }

    /** What the writer is doing when the late bean is registered. */
    enum Moment { CHECKING_ANOTHER_KEY, ABOUT_TO_COMMIT }

    @TempDir Path dir;
    private Path file;
    private final ExecutorService otherThread = Executors.newSingleThreadExecutor(r -> new Thread(r, "late-bean"));
    private final CountDownLatch registered = new CountDownLatch(1);
    private final CountDownLatch recordDefault = new CountDownLatch(1);

    @BeforeEach
    void setUp() throws IOException {
        file = Files.writeString(dir.resolve("config.yml"), "keep: 1\n");
        Files.createDirectories(LINK.getParent());
        Files.deleteIfExists(LINK);
        Files.deleteIfExists(OTHER_FILE);
    }

    @AfterEach
    void tearDown() throws Exception {
        recordDefault.countDown();
        otherThread.shutdown();
        assertThat(otherThread.awaitTermination(20, TimeUnit.SECONDS)).isTrue();
        try (Stream<Path> files = Files.list(dir)) {
            assertThat(files).as("no temporary file is left").containsExactly(file);
        }
    }

    private AnnotationConfigApplicationContext context(boolean writeBack, List<Class<?>> beans) {
        var context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", Map.of(
                "marz.default-source", "file://" + file, "marz.write-back-enabled", String.valueOf(writeBack))));
        context.register(MarzAutoConfiguration.class);
        beans.forEach(bean -> register(context, bean, false));
        return context;
    }

    private static void register(AnnotationConfigApplicationContext context, Class<?> bean, boolean lazy) {
        context.registerBean(bean.getSimpleName(), bean, definition -> definition.setLazyInit(lazy));
    }

    private static int valueOf(AnnotationConfigApplicationContext context, Class<?> bean) {
        return context.getBean(bean.getSimpleName(), Limit.class).value();
    }

    private static Map<String, String> read(Path file) throws IOException {
        return new ConfigFormatParser().parseStrict(Files.readString(file), file.toString());
    }

    /** Start one application and return the values that the fields of the given beans have. */
    private Map<Class<?>, Integer> start(boolean writeBack, Class<?>... beans) {
        try (var context = context(writeBack, List.of(beans))) {
            context.refresh();
            Map<Class<?>, Integer> values = new LinkedHashMap<>();
            for (Class<?> bean : beans) {
                if (Limit.class.isAssignableFrom(bean)) values.put(bean, valueOf(context, bean));
            }
            return values;
        }
    }

    /** Runs an action on another thread, once, while the starting thread waits at the given moment. */
    private final class PausingRegistry extends MarzRegistry {
        private final Thread writer = Thread.currentThread();
        private final Moment moment;
        private final boolean pauseBeforeRecording;
        private Runnable action;

        PausingRegistry(AnnotationConfigApplicationContext context, Moment moment, boolean pauseBeforeRecording,
                        Runnable action) {
            super(context, new TypeCoercer());
            this.moment = moment;
            this.pauseBeforeRecording = pauseBeforeRecording;
            this.action = action;
        }

        private void at(Moment reached) {
            if (reached != moment || Thread.currentThread() != writer || action == null) return;
            Future<?> done = otherThread.submit(action);
            action = null;
            try {
                if (pauseBeforeRecording) assertThat(registered.await(20, TimeUnit.SECONDS)).isTrue();
                else done.get(20, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }

        @Override
        public Set<String> getSensitiveSources(String key) {
            Set<String> sources = super.getSensitiveSources(key);
            if (key.equals("enabled")) at(Moment.CHECKING_ANOTHER_KEY);
            return sources;
        }

        @Override
        Set<String> commitIfUnchanged(Map<String, Object> versions, ConfigFileWriter.Update update) throws IOException {
            at(Moment.ABOUT_TO_COMMIT);
            return super.commitIfUnchanged(versions, update);
        }

        /** Called to record a missing default, after the field has been registered. */
        @Override
        RegistrationState stateOf(FieldBinding binding) {
            if (pauseBeforeRecording && Thread.currentThread() != writer) {
                registered.countDown();
                try {
                    assertThat(recordDefault.await(20, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
            }
            return super.stateOf(binding);
        }
    }

    @ParameterizedTest(name = "{0}, late default already recorded: {1}, 3 first: {2}")
    @CsvSource({
            "CHECKING_ANOTHER_KEY,true,true", "CHECKING_ANOTHER_KEY,true,false",
            "CHECKING_ANOTHER_KEY,false,true", "CHECKING_ANOTHER_KEY,false,false",
            "ABOUT_TO_COMMIT,true,true", "ABOUT_TO_COMMIT,true,false",
            "ABOUT_TO_COMMIT,false,true", "ABOUT_TO_COMMIT,false,false"})
    @DisplayName("a default is not saved when a bean with another default joins during write-back")
    void lateConflict(Moment moment, boolean recorded, boolean threeFirst) throws Exception {
        Class<?> early = threeFirst ? Three.class : Seven.class;
        Class<?> late = threeFirst ? Seven.class : Three.class;
        int earlyDefault = threeFirst ? 3 : 7;
        int lateDefault = threeFirst ? 7 : 3;

        try (var context = context(true, List.of(early, Flag.class))) {
            register(context, late, true);
            context.registerBean("registry", MarzRegistry.class, () ->
                    new PausingRegistry(context, moment, !recorded, () -> context.getBean(late.getSimpleName())));
            context.refresh();
            recordDefault.countDown();

            assertThat(valueOf(context, early)).isEqualTo(earlyDefault);
            assertThat(valueOf(context, late)).isEqualTo(lateDefault);
            assertThat(read(file)).containsOnly(Map.entry("keep", "1"), Map.entry("enabled", "true"));
        }

        assertThat(start(true, early, Flag.class, late))
                .containsOnly(Map.entry(early, earlyDefault), Map.entry(late, lateDefault));
        assertThat(read(file)).containsOnly(Map.entry("keep", "1"), Map.entry("enabled", "true"));
    }

    @ParameterizedTest
    @EnumSource(Moment.class)
    @DisplayName("the default of a bean that is replaced during write-back is not saved for the new bean")
    void replacedOwner(Moment moment) throws Exception {
        try (var context = context(true, List.of(Three.class, Flag.class))) {
            register(context, Seven.class, true);
            context.registerBean("registry", MarzRegistry.class, () -> new PausingRegistry(context, moment, false, () -> {
                context.getDefaultListableBeanFactory().destroySingleton("Three");
                context.getBean("Seven");
            }));
            context.refresh();
            assertThat(valueOf(context, Seven.class)).isEqualTo(7);
        }
        assertThat(read(file)).containsOnly(Map.entry("keep", "1"), Map.entry("enabled", "true"));
        assertThat(start(true, Seven.class)).containsValue(7);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("different defaults that are there from the start are not saved, and survive a restart")
    void conflictFromTheStart(boolean threeFirst) throws IOException {
        Class<?>[] beans = threeFirst
                ? new Class<?>[] {Three.class, Seven.class, Flag.class}
                : new Class<?>[] {Seven.class, Flag.class, Three.class};
        for (int start = 1; start <= 2; start++) {
            assertThat(start(true, beans)).containsOnly(Map.entry(Three.class, 3), Map.entry(Seven.class, 7));
            assertThat(read(file)).containsOnly(Map.entry("keep", "1"), Map.entry("enabled", "true"));
        }
    }

    @Test
    @DisplayName("equal defaults are saved once, and the next start changes nothing")
    void equalDefaults() throws IOException {
        for (int start = 1; start <= 2; start++) {
            assertThat(start(true, Three.class, AnotherThree.class, Flag.class)).containsValues(3, 3);
            assertThat(read(file)).containsOnly(
                    Map.entry("keep", "1"), Map.entry("enabled", "true"), Map.entry("limit", "3"));
        }
    }

    @Test
    @DisplayName("a value in the file is used by all fields and is not replaced")
    void explicitValue() throws IOException {
        Files.writeString(file, "keep: 1\nlimit: 9\n");
        assertThat(start(true, Three.class, Seven.class, Flag.class)).containsValues(9, 9);
        assertThat(read(file)).containsOnly(
                Map.entry("keep", "1"), Map.entry("enabled", "true"), Map.entry("limit", "9"));
    }

    @Test
    @DisplayName("nothing is saved without write-back")
    void writeBackDisabled() {
        start(false, Three.class, AnotherThree.class, Flag.class);
        assertThat(file).hasContent("keep: 1\n");
    }

    @ParameterizedTest
    @ValueSource(classes = {SensitiveSeven.class, Invalid.class})
    @DisplayName("a default is not saved next to a sensitive field or one that declares an unusable default")
    void siblingPreventsSaving(Class<?> sibling) throws IOException {
        int expected = sibling == Invalid.class ? 5 : 7;
        for (int start = 1; start <= 2; start++) {
            assertThat(start(true, Three.class, sibling, Flag.class))
                    .containsOnly(Map.entry(Three.class, 3), Map.entry(sibling, expected));
            assertThat(read(file)).containsOnly(Map.entry("keep", "1"), Map.entry("enabled", "true"));
        }
    }

    @ParameterizedTest
    @ValueSource(classes = {Invalid.class, InitializerOnly.class})
    @DisplayName("an unusable default and a field initializer are never saved")
    void nothingToSave(Class<?> bean) throws IOException {
        start(true, bean, Flag.class);
        assertThat(read(file)).containsOnly(Map.entry("keep", "1"), Map.entry("enabled", "true"));
    }

    @Test
    @DisplayName("a conflict is found when one field reaches the file through a link")
    void link() throws IOException {
        Files.createSymbolicLink(LINK, file);
        for (int start = 1; start <= 2; start++) {
            assertThat(start(true, Three.class, SevenThroughLink.class, Flag.class)).containsValues(3, 7);
            assertThat(read(file)).containsOnly(Map.entry("keep", "1"), Map.entry("enabled", "true"));
        }
    }

    @Test
    @DisplayName("independent files each get their own default")
    void independentFiles() throws IOException {
        for (int start = 1; start <= 2; start++) {
            assertThat(start(true, Three.class, SevenInOtherFile.class, SevenInInvalidPath.class)).containsValues(3, 7, 7);
            assertThat(read(file)).containsOnly(Map.entry("keep", "1"), Map.entry("limit", "3"));
            assertThat(read(OTHER_FILE)).containsOnly(Map.entry("limit", "7"));
        }
    }

    @Test
    @DisplayName("a setting whose beans keep changing is left out, and the others are saved")
    void constantChanges() throws IOException {
        try (var context = context(true, List.of(Three.class, Flag.class))) {
            context.registerBean("registry", MarzRegistry.class, () -> new MarzRegistry(context, new TypeCoercer()) {
                @Override
                Set<String> commitIfUnchanged(Map<String, Object> versions, ConfigFileWriter.Update update)
                        throws IOException {
                    if (versions.containsKey("limit")) {
                        Object bean = new Object();
                        FieldBinding three = getBindings("limit").get(0);
                        register("limit", new FieldBinding(bean, "Late", "limit", null, three.ref(), int.class,
                                "limit", three.sourceUri(), false, "3", three.sourceId()));
                    }
                    return super.commitIfUnchanged(versions, update);
                }
            });
            context.refresh();
        }
        assertThat(read(file)).containsOnly(Map.entry("keep", "1"), Map.entry("enabled", "true"));
    }
}
