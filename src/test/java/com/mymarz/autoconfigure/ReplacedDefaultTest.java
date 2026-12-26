package com.mymarz.autoconfigure;

import com.mymarz.annotation.Marz;
import com.mymarz.core.MarzRegistry;
import com.mymarz.source.ConfigFormatParser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Startup write-back when the beans that declared a missing default are replaced before it is saved. */
@ExtendWith(OutputCaptureExtension.class)
class ReplacedDefaultTest {

    private static final String PRIOR = "synthetic-prior-default";
    private static final Path OTHER = Path.of("target/replaced-default/other.yml");

    static class Ordinary {
        @Marz(key = "token", defaultValue = PRIOR) volatile String token;
    }

    static class Sensitive {
        @Marz(key = "token", defaultValue = PRIOR, sensitive = true) volatile String token;
    }

    static class NoDefault {
        @Marz(key = "token") volatile String token = "initializer";
        @Marz(key = "limit", defaultValue = "5") volatile int limit;
    }

    static class NewDefault {
        @Marz(key = "token", defaultValue = "new-default") volatile String token;
        @Marz(key = "limit", defaultValue = "5") volatile int limit;
    }

    /** The same key in another file, which no replacement concerns. */
    static class Elsewhere {
        @Marz(key = "token", source = "file://target/replaced-default/other.yml", defaultValue = "independent")
        volatile String token;
    }

    enum Moment { BEFORE_FIRST_START, BEFORE_RESTART }

    @TempDir Path dir;
    private Path file;

    @BeforeEach
    void setUp() throws IOException {
        file = Files.writeString(dir.resolve("config.yml"), "keep: 1\n");
        Files.createDirectories(OTHER.getParent());
        Files.deleteIfExists(OTHER);
    }

    private AnnotationConfigApplicationContext context(Class<?>... beans) {
        var context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", Map.of(
                "marz.default-source", "file://" + file, "marz.write-back-enabled", "true")));
        context.register(MarzAutoConfiguration.class);
        for (Class<?> bean : beans) context.registerBean(bean.getSimpleName(), bean);
        return context;
    }

    private static Map<String, String> read(Path file) throws IOException {
        return new ConfigFormatParser().parseStrict(Files.readString(file), file.toString());
    }

    private static void destroy(AnnotationConfigApplicationContext context, Class<?>... beans) {
        for (Class<?> bean : beans) context.getDefaultListableBeanFactory().destroySingleton(bean.getSimpleName());
    }

    /** Run the change either before anything is saved, or between two starts of one context. */
    private void run(AnnotationConfigApplicationContext context, Moment moment, Runnable change) throws IOException {
        if (moment == Moment.BEFORE_FIRST_START) {
            context.registerBean("change", SmartInitializingSingleton.class, () -> change::run);
            context.refresh();
        } else {
            context.refresh();
            assertThat(Files.readString(file)).doesNotContain(PRIOR);
            context.stop();
            change.run();
            context.start();
        }
    }

    private void replaceAll(Moment moment, Class<?> replacement) throws IOException {
        try (var context = context(Ordinary.class, Sensitive.class, Elsewhere.class)) {
            context.registerBean("replacement", replacement, definition -> definition.setLazyInit(true));
            run(context, moment, () -> {
                destroy(context, Ordinary.class, Sensitive.class);
                assertThat(context.getBean(MarzRegistry.class).getBindings("token")).hasSize(1);
                context.getBean("replacement");
            });
        }
    }

    @ParameterizedTest
    @EnumSource(Moment.class)
    @DisplayName("the default of removed beans is not saved for a bean that declares none")
    void withoutNewDefault(Moment moment, CapturedOutput output) throws IOException {
        replaceAll(moment, NoDefault.class);

        assertThat(read(file)).containsOnly(Map.entry("keep", "1"), Map.entry("limit", "5"));
        assertThat(read(OTHER)).containsOnly(Map.entry("token", "independent"));
        assertThat(output).doesNotContain(PRIOR);
    }

    @ParameterizedTest
    @EnumSource(Moment.class)
    @DisplayName("only the default of the new bean is saved, without a conflict")
    void withNewDefault(Moment moment, CapturedOutput output) throws IOException {
        replaceAll(moment, NewDefault.class);

        assertThat(read(file)).containsOnly(
                Map.entry("keep", "1"), Map.entry("limit", "5"), Map.entry("token", "new-default"));
        assertThat(read(OTHER)).containsOnly(Map.entry("token", "independent"));
        assertThat(output).doesNotContain(PRIOR).doesNotContain("have different defaults");
    }

    @ParameterizedTest
    @EnumSource(Moment.class)
    @DisplayName("nothing is saved for a setting whose last bean is gone")
    void withoutReplacement(Moment moment) throws IOException {
        try (var context = context(Ordinary.class, Sensitive.class)) {
            run(context, moment, () -> destroy(context, Ordinary.class, Sensitive.class));
        }
        assertThat(file).hasContent("keep: 1");
    }

    @Test
    @DisplayName("the default of a removed bean is not saved for a bean that was there all along")
    void siblingWithoutDefault() throws IOException {
        try (var context = context(Ordinary.class, NoDefault.class)) {
            run(context, Moment.BEFORE_FIRST_START, () -> destroy(context, Ordinary.class));
        }
        assertThat(read(file)).containsOnly(Map.entry("keep", "1"), Map.entry("limit", "5"));
    }

    @Test
    @DisplayName("a removed bean can be garbage collected although its default was recorded")
    void removedBeanIsNotRetained() throws Exception {
        try (var context = context(Ordinary.class, Sensitive.class)) {
            context.refresh();
            var removed = new WeakReference<>(context.getBean(Ordinary.class));
            destroy(context, Ordinary.class);

            for (int i = 0; i < 100 && removed.get() != null; i++) {
                System.gc();
                Thread.sleep(20);
            }
            assertThat(removed.get()).isNull();
        }
    }
}
