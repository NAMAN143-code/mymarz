package com.mymarz.processor;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.Processor;
import javax.annotation.processing.RoundEnvironment;
import javax.annotation.processing.SupportedAnnotationTypes;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.TypeElement;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** Compiles small sources with the compiler of the running JDK. */
class MarzFieldProcessorTest {

    private static final String VOLATILE = """
            @Marz field Settings.field must be volatile.
            Add 'volatile' before the field type.""";
    private static final String STATIC = """
            @Marz field Settings.field must not be static.
            Remove 'static': MARZ updates the fields of bean instances.""";
    private static final String FINAL = """
            @Marz field Settings.field must not be final.
            Remove 'final': MARZ changes the value while the application runs.""";
    private static final String OWNER = """
            @Marz field Settings.field must be declared in a class.
            Fields of interfaces are always final.""";

    @TempDir
    Path output;

    // ── Valid declarations ──

    @ParameterizedTest
    @ValueSource(strings = {"private volatile", "volatile", "protected volatile", "public volatile",
            "volatile private", "private transient volatile"})
    @DisplayName("a volatile instance field compiles with any access modifier")
    void valid(String modifiers) {
        assertThat(compile(settings(modifiers), new MarzFieldProcessor())).isEmpty();
        assertThat(output.resolve("Settings.class")).exists();
    }

    @Test
    @DisplayName("fields without @Marz are not checked")
    void otherFields() {
        assertThat(compile("""
                class Settings {
                    static final int LIMIT = 1;
                    @Deprecated private boolean old;
                    @com.mymarz.annotation.Marz(key = "k") private volatile boolean field;
                }""", new MarzFieldProcessor())).isEmpty();
    }

    // ── Invalid declarations ──

    @ParameterizedTest
    @ValueSource(strings = {"private", "", "protected", "public"})
    @DisplayName("a field that is not volatile is rejected with any access modifier")
    void notVolatile(String modifiers) {
        assertThat(errors(settings(modifiers))).containsExactly(VOLATILE);
    }

    @Test
    @DisplayName("a static field is rejected")
    void staticField() {
        assertThat(errors(settings("private static volatile"))).containsExactly(STATIC);
    }

    @Test
    @DisplayName("every problem of a field is reported")
    void severalProblems() {
        assertThat(errors(settings("private final"))).containsExactly(VOLATILE, FINAL);
        assertThat(errors(settings("private static"))).containsExactly(VOLATILE, STATIC);
        assertThat(errors(settings("private static final"))).containsExactly(VOLATILE, STATIC, FINAL);
    }

    @Test
    @DisplayName("an interface cannot hold a @Marz field, but the component of a record can name its setting")
    void owners() {
        assertThat(compile("record Settings(@com.mymarz.annotation.Marz(key = \"k\") boolean field) {}")).isEmpty();
        assertThat(errors("record Settings() { @com.mymarz.annotation.Marz(key = \"k\") static boolean field = true; }")).containsExactly(VOLATILE, STATIC);
        assertThat(errors("interface Settings { @com.mymarz.annotation.Marz(key = \"k\") boolean field = true; }")).containsExactly(OWNER);
    }

    @Test
    @DisplayName("each invalid field is reported at its own line, also in nested classes")
    void positions() {
        List<Diagnostic<? extends JavaFileObject>> diagnostics = compile("""
                import com.mymarz.annotation.Marz;
                class Settings {
                    @Marz(key = "a")
                    private boolean first;
                    static class Nested {
                        @Marz(key = "b")
                        private volatile int valid;
                        @Marz(key = "c")
                        int second;
                    }
                }""", new MarzFieldProcessor());

        assertThat(diagnostics).extracting(Diagnostic::getKind).containsOnly(Diagnostic.Kind.ERROR);
        assertThat(diagnostics)
                .extracting(d -> d.getLineNumber() + ": " + d.getMessage(Locale.ROOT).lines().findFirst().orElseThrow())
                .containsExactlyInAnyOrder("4: @Marz field Settings.first must be volatile.",
                        "9: @Marz field Nested.second must be volatile.");
    }

    @Test
    @DisplayName("messages do not contain configuration values")
    void noValues() {
        assertThat(errors("""
                class Settings {
                    @com.mymarz.annotation.Marz(key = "s3cr3t.key", source = "https://user:s3cr3t@host/",
                            defaultValue = "s3cr3t", description = "s3cr3t", sensitive = true)
                    private static final String field = "s3cr3t";
                }""")).containsExactly(VOLATILE, STATIC, FINAL);
    }

    // ── Effect on the build ──

    @Test
    @DisplayName("without the processor, an invalid field still compiles")
    void processorDisabled() {
        assertThat(compile(settings("private"))).isEmpty();
        assertThat(output.resolve("Settings.class")).exists();
    }

    @Test
    @DisplayName("the processor changes no class and generates no file")
    void noChanges() throws IOException {
        compile(settings("private volatile"));
        byte[] without = Files.readAllBytes(output.resolve("Settings.class"));

        assertThat(compile(settings("private volatile"), new MarzFieldProcessor())).isEmpty();

        assertThat(Files.readAllBytes(output.resolve("Settings.class"))).isEqualTo(without);
        try (Stream<Path> files = Files.list(output)) {
            assertThat(files).containsExactly(output.resolve("Settings.class"));
        }
    }

    @Test
    @DisplayName("processors that run later still receive @Marz")
    void otherProcessors() {
        RecordingProcessor other = new RecordingProcessor();
        assertThat(compile(settings("private volatile"), new MarzFieldProcessor(), other)).isEmpty();
        assertThat(other.called).isTrue();
    }

    @Test
    @DisplayName("compilers and Gradle can discover the processor")
    void discovery() throws IOException {
        assertThat(ServiceLoader.load(Processor.class).stream().map(ServiceLoader.Provider::type))
                .contains(MarzFieldProcessor.class);
        try (InputStream in = getClass().getResourceAsStream("/META-INF/gradle/incremental.annotation.processors")) {
            assertThat(new String(in.readAllBytes(), StandardCharsets.UTF_8).trim())
                    .isEqualTo(MarzFieldProcessor.class.getName() + ",isolating");
        }
    }

    @SupportedAnnotationTypes("com.mymarz.annotation.Marz")
    private static class RecordingProcessor extends AbstractProcessor {
        private boolean called;

        @Override
        public SourceVersion getSupportedSourceVersion() {
            return SourceVersion.latestSupported();
        }

        @Override
        public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment roundEnv) {
            called |= !annotations.isEmpty();
            return false;
        }
    }

    private static String settings(String modifiers) {
        return """
                class Settings {
                    @com.mymarz.annotation.Marz(key = "checkout.enabled")
                    %s boolean field = true;
                }""".formatted(modifiers);
    }

    private List<String> errors(String source) {
        List<Diagnostic<? extends JavaFileObject>> diagnostics = compile(source, new MarzFieldProcessor());
        assertThat(diagnostics).extracting(Diagnostic::getKind).containsOnly(Diagnostic.Kind.ERROR);
        // javac indents every line after the first
        return diagnostics.stream().map(d -> d.getMessage(Locale.ROOT).replaceAll("\\n +", "\n")).toList();
    }

    /** @return everything the compiler reported; the compilation has to fail exactly if there is an error */
    private List<Diagnostic<? extends JavaFileObject>> compile(String source, Processor... processors) {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        JavaFileObject file = new SimpleJavaFileObject(URI.create("string:///Settings.java"), JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return source;
            }
        };
        List<String> options = List.of("-d", output.toString(), "-classpath", System.getProperty("java.class.path"));
        JavaCompiler.CompilationTask task = compiler.getTask(null, null, diagnostics, options, null, List.of(file));
        task.setProcessors(List.of(processors)); // an empty list turns discovery off
        boolean success = task.call();
        assertThat(success).isEqualTo(diagnostics.getDiagnostics().stream()
                .noneMatch(d -> d.getKind() == Diagnostic.Kind.ERROR));
        return diagnostics.getDiagnostics();
    }
}
