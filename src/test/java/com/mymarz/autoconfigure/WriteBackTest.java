package com.mymarz.autoconfigure;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import com.mymarz.annotation.Marz;
import com.mymarz.core.MarzRegistry;
import com.mymarz.source.ConfigFormatParser;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/** Startup write-back through the auto-configuration: which defaults reach which file. */
@ExtendWith(OutputCaptureExtension.class)
class WriteBackTest {

    /** Annotations need constant sources, so the directly bound files have a fixed place. */
    private static final Path DIRECT = Path.of("target/write-back");
    private static final String MARKER = "default-marker";

    @TempDir Path dir;

    private final Logger logger = (Logger) LoggerFactory.getLogger("com.mymarz");
    private Level previousLevel;

    @BeforeEach
    void setUp() throws IOException {
        previousLevel = logger.getLevel();
        logger.setLevel(Level.DEBUG);
        Files.createDirectories(DIRECT);
        try (var files = Files.list(DIRECT)) {
            for (Path file : files.toList()) Files.delete(file);
        }
    }

    @AfterEach
    void tearDown() {
        logger.setLevel(previousLevel);
    }

    private static ApplicationContextRunner app(String defaultSource, Class<?>... beans) {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(MarzAutoConfiguration.class))
                .withPropertyValues("marz.write-back-enabled=true", "marz.default-source=" + defaultSource);
        for (Class<?> bean : beans) runner = withBean(runner, bean);
        return runner;
    }

    private static <T> ApplicationContextRunner withBean(ApplicationContextRunner runner, Class<T> type) {
        return runner.withBean(type);
    }

    private static String uri(Path file) {
        return "file://" + file.toAbsolutePath();
    }

    private static Map<String, String> read(Path file) throws IOException {
        return new ConfigFormatParser().parseStrict(Files.readString(file), file.toString());
    }

    /** A write replaces the file, so an unchanged file key means that there was none. */
    private static Object identity(Path file) throws IOException {
        return Files.readAttributes(file, BasicFileAttributes.class).fileKey();
    }

    // ── Applied defaults ────────────────────────────────────────────

    static class Inherited {
        @Marz(key = "limit", defaultValue = "5")
        volatile int limit = 1;
        @Marz(key = "inherited.only", defaultValue = "5")
        volatile int only = 1;
    }

    interface Direct {
        int valid();
        int invalid();
    }

    static class DirectYaml implements Direct {
        @Marz(key = "limit", source = "file://target/write-back/direct.yml", defaultValue = "7")
        volatile int valid = 1;
        @Marz(key = "broken.limit", source = "file://target/write-back/direct.yml", defaultValue = MARKER)
        volatile int invalid = 3;
        @Override public int valid() { return valid; }
        @Override public int invalid() { return invalid; }
    }

    static class DirectJson implements Direct {
        @Marz(key = "limit", source = "file://target/write-back/direct.json", defaultValue = "7")
        volatile int valid = 1;
        @Marz(key = "broken.limit", source = "file://target/write-back/direct.json", defaultValue = MARKER)
        volatile int invalid = 3;
        @Override public int valid() { return valid; }
        @Override public int invalid() { return invalid; }
    }

    static class DirectProperties implements Direct {
        @Marz(key = "limit", source = "file://target/write-back/direct.properties", defaultValue = "7")
        volatile int valid = 1;
        @Marz(key = "broken.limit", source = "file://target/write-back/direct.properties", defaultValue = MARKER)
        volatile int invalid = 3;
        @Override public int valid() { return valid; }
        @Override public int invalid() { return invalid; }
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(quoteCharacter = '`', value = {
            "yml,`keep:\n  text: \"007\"\n`",
            "json,`{\"keep\": {\"text\": \"007\"}}`",
            "properties,`keep.text=007\n`"})
    @DisplayName("each file gains the defaults that were applied from it, once")
    void appliedDefaults(String extension, String content, CapturedOutput output) throws IOException {
        Path inherited = Files.writeString(dir.resolve("inherited." + extension), content);
        Path direct = Files.writeString(DIRECT.resolve("direct." + extension), content);
        Class<? extends Direct> type = switch (extension) {
            case "yml" -> DirectYaml.class;
            case "json" -> DirectJson.class;
            default -> DirectProperties.class;
        };
        ApplicationContextRunner app = app(uri(inherited), Inherited.class, type);

        Object[] written = new Object[2];
        for (int start = 1; start <= 2; start++) {
            app.run(context -> {
                assertThat(context.getBean(Inherited.class).limit).isEqualTo(5);
                assertThat(context.getBean(Inherited.class).only).isEqualTo(5);
                assertThat(context.getBean(type).valid()).isEqualTo(7);
                assertThat(context.getBean(type).invalid()).isEqualTo(3);
            });
            assertThat(read(inherited)).containsOnly(Map.entry("keep.text", "007"),
                    Map.entry("limit", "5"), Map.entry("inherited.only", "5"));
            assertThat(read(direct)).containsOnly(Map.entry("keep.text", "007"), Map.entry("limit", "7"));
            if (start == 1) {
                written[0] = identity(inherited);
                written[1] = identity(direct);
            }
        }
        assertThat(identity(inherited)).as("no write on restart").isEqualTo(written[0]);
        assertThat(identity(direct)).as("no write on restart").isEqualTo(written[1]);
        assertThat(output.getAll()).doesNotContain(MARKER);
    }

    // ── Sensitive settings ──────────────────────────────────────────

    static class Ordinary {
        @Marz(key = "token", defaultValue = MARKER)
        volatile String value;
    }

    static class OrdinaryDirect {
        @Marz(key = "token", source = "file://target/write-back/direct.yml", defaultValue = MARKER)
        volatile String value;
    }

    static class Careful {
        @Marz(key = "token", source = "file://target/write-back/../write-back/direct.yml",
                defaultValue = MARKER, sensitive = true)
        volatile String value;
    }

    static class OtherFile {
        @Marz(key = "token", source = "file://target/write-back/other.yml", defaultValue = MARKER)
        volatile String value;
    }

    @ParameterizedTest(name = "sensitive field first: {0}, through a link: {1}")
    @CsvSource({"true,false", "false,false", "true,true", "false,true"})
    @DisplayName("one sensitive field keeps the setting out of its file, but not out of another file")
    void mixedSensitivity(boolean sensitiveFirst, boolean link, CapturedOutput output) throws IOException {
        String before = "keep: 1   # comment\n";
        Path direct = Files.writeString(DIRECT.resolve("direct.yml"), before);
        Path other = Files.writeString(DIRECT.resolve("other.yml"), before);
        Path inherited = link
                ? Files.createSymbolicLink(dir.resolve("link.yml"), direct.toAbsolutePath()) : direct;
        Class<?>[] beans = sensitiveFirst
                ? new Class<?>[] {Careful.class, Ordinary.class, OrdinaryDirect.class, OtherFile.class}
                : new Class<?>[] {OtherFile.class, OrdinaryDirect.class, Ordinary.class, Careful.class};

        app(uri(inherited), beans).run(context -> {
            assertThat(context.getBean(Ordinary.class).value).isEqualTo(MARKER);
            assertThat(context.getBean(OrdinaryDirect.class).value).isEqualTo(MARKER);
            assertThat(context.getBean(Careful.class).value).isEqualTo(MARKER);
            assertThat(context.getBean(OtherFile.class).value).isEqualTo(MARKER);
            assertThat(context.getBean(MarzRegistry.class).getBindings("token").get(0).sensitive())
                    .isEqualTo(sensitiveFirst);
        });

        assertThat(Files.readString(direct)).isEqualTo(before);
        assertThat(read(other)).containsOnly(Map.entry("keep", "1"), Map.entry("token", MARKER));
        assertThat(output.getAll()).doesNotContain(MARKER);
    }

    static class CarefulThroughLink {
        @Marz(key = "token", source = "file://target/write-back/linked/new/config.yml",
                defaultValue = MARKER, sensitive = true)
        volatile String value;
    }

    @ParameterizedTest(name = "sensitive field first: {0}, other path: {1}")
    @CsvSource({"true,alias/new/config.yml", "false,alias/new/config.yml",
            "true,dangling.yml", "false,dangling.yml"})
    @DisplayName("a sensitive setting is recognised through links to a file that does not exist yet")
    void mixedSensitivityInMissingFile(boolean sensitiveFirst, String path, CapturedOutput output) throws IOException {
        Path real = Files.createDirectory(dir.resolve("real"));
        Files.createSymbolicLink(DIRECT.resolve("linked"), real);
        Files.createSymbolicLink(dir.resolve("alias"), real);
        Files.createSymbolicLink(dir.resolve("dangling.yml"), Path.of("real/new/config.yml"));
        Path inherited = dir.resolve(path);
        Class<?>[] beans = sensitiveFirst
                ? new Class<?>[] {CarefulThroughLink.class, Ordinary.class, OtherFile.class, Limit.class}
                : new Class<?>[] {Limit.class, OtherFile.class, Ordinary.class, CarefulThroughLink.class};

        for (int start = 1; start <= 2; start++) {
            app(uri(inherited), beans).run(context -> {
                assertThat(context.getBean(Ordinary.class).value).isEqualTo(MARKER);
                assertThat(context.getBean(CarefulThroughLink.class).value).isEqualTo(MARKER);
            });
            assertThat(read(inherited)).containsOnly(Map.entry("limit", "5"));
            assertThat(read(DIRECT.resolve("other.yml"))).containsOnly(Map.entry("token", MARKER));
        }
        assertThat(output.getAll()).doesNotContain(MARKER);
    }

    // ── Conflicting defaults ────────────────────────────────────────

    static class Five {
        @Marz(key = "limit", defaultValue = "5")
        volatile int limit;
        @Marz(key = "name", defaultValue = "first-marker")
        volatile String name;
        @Marz(key = "same", defaultValue = "1")
        volatile int same;
    }

    static class Seven {
        @Marz(key = "limit", source = "file://target/write-back/linked/config.yml", defaultValue = "7")
        volatile int limit;
        @Marz(key = "name", source = "file://target/write-back/linked/config.yml", defaultValue = "second-marker")
        volatile String name;
        @Marz(key = "same", source = "file://target/write-back/linked/config.yml", defaultValue = "1")
        volatile int same;
    }

    static class Independent {
        @Marz(key = "limit", source = "file://target/write-back/other.yml", defaultValue = "9")
        volatile int limit;
    }

    @ParameterizedTest(name = "5 before 7: {0}, linked: {1}, file exists: {2}")
    @CsvSource({"true,false,true", "false,false,true", "true,true,true", "false,true,true",
            "true,false,false", "false,false,false", "true,true,false", "false,true,false"})
    @DisplayName("a setting with different defaults is skipped with one warning, in either order")
    void conflictingDefaults(boolean fiveFirst, boolean linked, boolean exists, CapturedOutput output)
            throws IOException {
        Path real = Files.createDirectory(dir.resolve("real"));
        Files.createSymbolicLink(DIRECT.resolve("linked"), real);
        Path file = real.resolve("config.yml");
        if (exists) Files.writeString(file, "keep: 1\n");
        Path inherited = linked ? file : DIRECT.resolve("linked/config.yml");
        Class<?>[] beans = fiveFirst
                ? new Class<?>[] {Five.class, Seven.class, Independent.class}
                : new Class<?>[] {Independent.class, Seven.class, Five.class};

        Object written = null;
        for (int start = 1; start <= 2; start++) {
            app(uri(inherited), beans).run(context -> {
                assertThat(context.getBean(Five.class).limit).isEqualTo(5);
                assertThat(context.getBean(Seven.class).limit).isEqualTo(7);
                assertThat(context.getBean(Independent.class).limit).isEqualTo(9);
            });
            assertThat(read(file)).isEqualTo(exists ? Map.of("keep", "1", "same", "1") : Map.of("same", "1"));
            assertThat(read(DIRECT.resolve("other.yml"))).containsOnly(Map.entry("limit", "9"));
            assertThat(output.getAll().split("have different defaults", -1)).as("one warning per start")
                    .hasSize(start + 1);
            if (start == 1) written = identity(file);
        }
        assertThat(identity(file)).as("no write on restart").isEqualTo(written);
        assertThat(output.getAll()).contains("[limit, name]").doesNotContain("first-marker", "second-marker");
    }

    // ── Paths that differ only in case ──────────────────────────────

    /** What the file system under test does; the expectations below differ accordingly. */
    private boolean ignoresCase() throws IOException {
        Path lower = Files.createFile(dir.resolve("case-check"));
        boolean ignoresCase = Files.exists(dir.resolve("CASE-CHECK"));
        Files.delete(lower);
        return ignoresCase;
    }

    @ParameterizedTest(name = "sensitive field first: {0}, other path: {1}")
    @CsvSource({"true,alias/new/CONFIG.yml", "false,alias/new/CONFIG.yml",
            "true,alias/NEW/config.yml", "false,alias/NEW/config.yml"})
    @DisplayName("a missing file is one file in any capitalization only where the file system ignores case")
    void mixedSensitivityInAnotherCase(boolean sensitiveFirst, String path, CapturedOutput output) throws IOException {
        boolean sameFile = ignoresCase();
        Path real = Files.createDirectory(dir.resolve("real"));
        Files.createSymbolicLink(DIRECT.resolve("linked"), real);
        Files.createSymbolicLink(dir.resolve("alias"), real);
        Path inherited = dir.resolve(path);
        Class<?>[] beans = sensitiveFirst
                ? new Class<?>[] {CarefulThroughLink.class, Ordinary.class, Limit.class}
                : new Class<?>[] {Limit.class, Ordinary.class, CarefulThroughLink.class};

        for (int start = 1; start <= 2; start++) {
            app(uri(inherited), beans).run(context ->
                    assertThat(context.getBean(CarefulThroughLink.class).value).isEqualTo(MARKER));
            assertThat(read(inherited)).isEqualTo(sameFile
                    ? Map.of("limit", "5") : Map.of("limit", "5", "token", MARKER));
        }
        assertThat(Files.exists(real.resolve("new/config.yml"))).isEqualTo(sameFile);
        try (var entries = Files.list(real)) {
            assertThat(entries).as("nothing else is left behind").hasSize(1);
        }
        assertThat(output.getAll()).doesNotContain(MARKER);
    }

    @ParameterizedTest(name = "5 before 7: {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("different defaults conflict in any capitalization only where the file system ignores case")
    void conflictingDefaultsInAnotherCase(boolean fiveFirst) throws IOException {
        boolean sameFile = ignoresCase();
        Path real = Files.createDirectory(dir.resolve("real"));
        Files.createSymbolicLink(DIRECT.resolve("linked"), real);
        Class<?>[] beans = fiveFirst
                ? new Class<?>[] {Five.class, Seven.class} : new Class<?>[] {Seven.class, Five.class};

        for (int start = 1; start <= 2; start++) {
            app(uri(real.resolve("CONFIG.yml")), beans).run(context -> {
                assertThat(context.getBean(Five.class).limit).isEqualTo(5);
                assertThat(context.getBean(Seven.class).limit).isEqualTo(7);
            });
            assertThat(read(real.resolve("CONFIG.yml"))).isEqualTo(sameFile ? Map.of("same", "1")
                    : Map.of("same", "1", "limit", "5", "name", "first-marker"));
            assertThat(read(real.resolve("config.yml"))).isEqualTo(sameFile ? Map.of("same", "1")
                    : Map.of("same", "1", "limit", "7", "name", "second-marker"));
        }
    }

    @Test
    @DisplayName("a source behind a link cycle is not written, and the application starts")
    void linkCycle(CapturedOutput output) throws IOException {
        Path a = Files.createSymbolicLink(dir.resolve("a.yml"), Path.of("b.yml"));
        Path b = Files.createSymbolicLink(dir.resolve("b.yml"), Path.of("a.yml"));
        app(uri(a), Limit.class).run(context ->
                assertThat(context.getBean(Limit.class).limit).isEqualTo(5));
        assertThat(Files.readSymbolicLink(a)).isEqualTo(Path.of("b.yml"));
        assertThat(Files.readSymbolicLink(b)).isEqualTo(Path.of("a.yml"));
        assertThat(output.getAll()).contains("failed to write 1 missing key(s)");
    }

    // ── Files that must not change ──────────────────────────────────

    static class Limit {
        @Marz(key = "limit", defaultValue = "5")
        volatile int limit = 3;
    }

    @ParameterizedTest(name = "{0}: {1}")
    @CsvSource(quoteCharacter = '`', value = {
            "a.yml,`limit: value-marker   # present, not a number\n`",
            "a.yml,`limit:   # present, without a value\n`",
            "a.yml,`limit: {}\n`",
            "a.yml,`limit: []\n`",
            "a.yml,`limit:\n  nested: 1\n`",
            "a.yml,`other: [value-marker\n`",
            "a.yml,`null\n`",
            "a.json,`{\"limit\":\"value-marker\"}`",
            "a.json,`{\"limit\":null}`",
            "a.json,`{\"limit\":{}}`",
            "a.json,`{\"other\":1} value-marker`",
            "a.properties,`limit=value-marker\n`",
            "a.properties,`limit=\n`"})
    @DisplayName("a present key or a rejected document leaves the file as it is")
    void untouched(String name, String before, CapturedOutput output) throws IOException {
        Path file = Files.writeString(dir.resolve(name), before);
        app(uri(file), Limit.class).run(context ->
                assertThat(context.getBean(Limit.class).limit).isEqualTo(5));
        assertThat(Files.readString(file)).isEqualTo(before);
        assertThat(output.getAll()).doesNotContain("value-marker");
    }

    @Test
    @DisplayName("a file is not changed or created unless write-back is enabled")
    void disabled() throws IOException {
        String before = "keep: 1   # comment\n";
        Path file = Files.writeString(dir.resolve("a.yml"), before);
        Path absent = dir.resolve("absent.yml");
        for (Path source : new Path[] {file, absent}) {
            new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(MarzAutoConfiguration.class))
                    .withPropertyValues("marz.default-source=" + uri(source))
                    .withBean(Limit.class)
                    .run(context -> assertThat(context.getBean(Limit.class).limit).isEqualTo(5));
        }
        assertThat(Files.readString(file)).isEqualTo(before);
        assertThat(absent).doesNotExist();
    }

    @Test
    @DisplayName("a read-only file is left alone")
    void readOnly(CapturedOutput output) throws IOException {
        String before = "keep: 1   # comment\n";
        Path file = Files.writeString(dir.resolve("a.yml"), before);
        assertThat(file.toFile().setWritable(false)).isTrue();
        // root may write to any file, and then there is no read-only file to test
        assumeFalse(Files.isWritable(file));
        app(uri(file), Limit.class).run(context ->
                assertThat(context.getBean(Limit.class).limit).isEqualTo(5));
        assertThat(Files.readString(file)).isEqualTo(before);
        assertThat(output.getAll()).contains("is read-only. Skipping 1 missing key(s)");
    }

    // ── Sources other than plain files ──────────────────────────────

    @Test
    @DisplayName("an HTTP source is skipped without logging its credentials")
    void http(CapturedOutput output) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/config.json", exchange -> {
            byte[] body = "{\"other\": 1}".getBytes();
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            app("http://user-marker:pass-marker@127.0.0.1:" + server.getAddress().getPort()
                    + "/config.json?token=query-marker", Limit.class).run(context ->
                    assertThat(context.getBean(Limit.class).limit).isEqualTo(5));
        } finally {
            server.stop(0);
        }
        assertThat(output.getAll()).contains("skipping HTTP source")
                .doesNotContain("user-marker", "pass-marker", "query-marker", "wrote");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "classpath:write-back-absent.yml"}) // empty: platform source only
    @DisplayName("a source that does not resolve is skipped")
    void unresolved(String defaultSource, CapturedOutput output) {
        app(defaultSource, Limit.class).run(context ->
                assertThat(context.getBean(Limit.class).limit).isEqualTo(5));
        assertThat(output.getAll()).contains("all @Marz keys present").doesNotContain("wrote");
        assertThat(Path.of("write-back-absent.yml")).doesNotExist();
    }

    @ParameterizedTest(name = "inside a JAR: {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("a classpath resource is updated only when it is a real file")
    void classpath(boolean inJar) throws IOException {
        String before = "keep: 1\n";
        Path file = Files.writeString(dir.resolve("write-back-resource.yml"), before);
        Path jar = dir.resolve("resources.jar");
        try (var out = new JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new JarEntry("write-back-resource.yml"));
            out.write(before.getBytes());
        }
        byte[] jarBefore = Files.readAllBytes(jar);
        URL location = (inJar ? jar : dir).toUri().toURL();
        try (var loader = new URLClassLoader(new URL[] {location}, getClass().getClassLoader())) {
            app("classpath:write-back-resource.yml", Limit.class).withClassLoader(loader).run(context ->
                    assertThat(context.getBean(Limit.class).limit).isEqualTo(5));
        }
        assertThat(read(file)).isEqualTo(inJar ? Map.of("keep", "1") : Map.of("keep", "1", "limit", "5"));
        assertThat(Files.readAllBytes(jar)).isEqualTo(jarBefore);
        assertThat(Path.of("write-back-resource.yml")).doesNotExist();
    }
}
