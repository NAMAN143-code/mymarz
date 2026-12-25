package com.mymarz.autoconfigure;

import com.mymarz.annotation.Marz;
import com.mymarz.core.MarzRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/** Startup of an application whose fields declare a permitted range. */
@ExtendWith(OutputCaptureExtension.class)
class NumericRangeStartupTest {

    @TempDir Path dir;
    private Path file;

    @BeforeEach
    void setUp() {
        file = dir.resolve("a.yml");
    }

    private <T> ApplicationContextRunner app(Class<T> bean, String content) throws IOException {
        Files.writeString(file, content);
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(MarzAutoConfiguration.class))
                .withPropertyValues("marz.default-source=file://" + file)
                .withBean(bean);
    }

    static class Valid {
        @Marz(key = "limit", defaultValue = "10", min = "1", max = "100") volatile int limit = 5;
        @Marz(key = "total", min = "1") volatile Long total;
        @Marz(key = "ratio", defaultValue = "1", max = "1") volatile double ratio;
        @Marz(key = "free") volatile double free;
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 100})
    void boundariesAreAccepted(int limit) throws IOException {
        app(Valid.class, "limit: " + limit + "\n").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(Valid.class).limit).isEqualTo(limit);
            assertThat(context.getBean(MarzRegistry.class).getStateSnapshot().get("limit").value()).isEqualTo(limit);
        });
    }

    @Test
    @DisplayName("a source value outside the range is replaced by the default, and its siblings apply")
    void sourceValueOutsideRange(CapturedOutput output) throws IOException {
        app(Valid.class, "limit: 4711\ntotal: 7\nratio: NaN\nfree: NaN\n").run(context -> {
            assertThat(context).hasNotFailed();
            Valid bean = context.getBean(Valid.class);
            assertThat(bean.limit).isEqualTo(10);
            assertThat(bean.total).isEqualTo(7L);
            assertThat(bean.ratio).isEqualTo(1.0);
            assertThat(bean.free).as("no range declared").isNaN();
            assertThat(context.getBean(MarzRegistry.class).getStateSnapshot().get("limit").value()).isEqualTo(10);
        });
        assertThat(output.getAll())
                .contains("The value of key 'limit'", "outside the permitted range (from 1 to 100)")
                .doesNotContain("4711");
    }

    @Test
    @DisplayName("write-back does not replace a value outside the range with the default")
    void writeBackKeepsTheFile() throws IOException {
        app(Valid.class, "limit: 4711\n").withPropertyValues("marz.write-back-enabled=true")
                .run(context -> assertThat(context).hasNotFailed());
        assertThat(Files.readString(file)).contains("limit: 4711");
    }

    static class NoDefault {
        @Marz(key = "limit", min = "1") volatile int limit;
        @Marz(key = "boxed", min = "1") volatile Integer boxed;
    }

    @Test
    @DisplayName("an initializer outside the range is kept with a warning; a null wrapper is not a value")
    void initializerOutsideRange(CapturedOutput output) throws IOException {
        app(NoDefault.class, "limit: -5\n").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(NoDefault.class).limit).isZero();
            assertThat(context.getBean(NoDefault.class).boxed).isNull();
        });
        assertThat(output.getAll())
                .contains("NoDefault.limit starts with its field initializer, which is outside the permitted range (at least 1)")
                .doesNotContain("NoDefault.boxed starts with");
    }

    static class Contradiction { @Marz(key = "k", min = "2", max = "1") volatile int value; }
    static class NotANumber { @Marz(key = "k", min = "abc") volatile int value; }
    static class Fraction { @Marz(key = "k", max = "1.5") volatile long value; }
    static class Text { @Marz(key = "k", max = "5") volatile String value; }
    static class DefaultTooSmall { @Marz(key = "k", defaultValue = "4711", min = "5000", sensitive = true) volatile int value; }
    static class DefaultTooLarge { @Marz(key = "k", defaultValue = "4711", max = "5") volatile int value; }
    static class DefaultNotANumber { @Marz(key = "k", defaultValue = "4711x", min = "5") volatile int value; }
    static class DefaultNaN { @Marz(key = "k", defaultValue = "NaN", min = "5") volatile double value; }

    static Stream<Arguments> mistakes() {
        return Stream.of(
                arguments(Contradiction.class, "min 2 is greater than max 1"),
                arguments(NotANumber.class, "min \"abc\" is not a finite int value"),
                arguments(Fraction.class, "max \"1.5\" is not a finite long value"),
                arguments(Text.class, "not on String"),
                arguments(DefaultTooSmall.class, "defaultValue that is not a permitted number. Permitted: at least 5000"),
                arguments(DefaultTooLarge.class, "Permitted: at most 5"),
                arguments(DefaultNotANumber.class, "Permitted: at least 5"),
                arguments(DefaultNaN.class, "Permitted: at least 5.0"));
    }

    @ParameterizedTest
    @MethodSource("mistakes")
    @DisplayName("a mistake in the annotation stops the startup, even when the source has a good value")
    void mistakeInAnnotation(Class<?> bean, String message) throws IOException {
        app(bean, "k: 5\n").run(context -> assertThat(context).getFailure()
                .hasStackTraceContaining("@Marz field " + bean.getSimpleName() + ".value")
                .hasStackTraceContaining(message)
                .satisfies(e -> assertThat(stackTraceOf(e)).doesNotContain("4711")));
    }

    private static String stackTraceOf(Throwable e) {
        StringWriter text = new StringWriter();
        e.printStackTrace(new PrintWriter(text));
        return text.toString();
    }

    static class UnusableDefault { @Marz(key = "k", defaultValue = "abc") volatile int value = 3; }

    @Test
    @DisplayName("without a range an unusable default is still only a warning")
    void unconstrainedDefault() throws IOException {
        app(UnusableDefault.class, "other: 1\n").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(UnusableDefault.class).value).isEqualTo(3);
        });
    }
}
