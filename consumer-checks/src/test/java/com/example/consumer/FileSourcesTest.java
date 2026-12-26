package com.example.consumer;

import com.mymarz.annotation.Marz;
import com.mymarz.core.MarzEvent;
import com.mymarz.source.ConfigFormatParser;
import com.mymarz.type.MarzRangeException;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.context.event.EventListener;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Live file changes. The files are rewritten while the application runs. */
@ExtendWith(OutputCaptureExtension.class)
class FileSourcesTest {

    private static final Path A = Path.of("target/live/a.yml");
    private static final Path B = Path.of("target/live/b.yml");
    private static final Path JSON = Path.of("target/live/c.json");
    private static final String SECRET = "sk-placeholder-0000";

    static class Limits {
        @Marz(key = "limit", source = "file://target/live/a.yml", defaultValue = "2")
        volatile int fromA;
        @Marz(key = "limit", source = "file://target/live/b.yml", defaultValue = "2")
        volatile int fromB;
        @Marz(key = "marker", source = "file://target/live/a.yml")
        volatile int marker;
        @Marz(key = "absent.key", source = "file://target/live/a.yml", defaultValue = "7")
        volatile int absent;
        @Marz(key = "secret", source = "file://target/live/a.yml", sensitive = true)
        volatile int secret;
    }

    @EnableAutoConfiguration
    @Import(Limits.class)
    static class App {}

    @BeforeEach
    void files() throws IOException {
        Files.createDirectories(A.getParent());
        Files.writeString(A, "limit: 10\nmarker: 1\n");
        Files.writeString(B, "limit: 20\n");
    }

    private static void eventually(org.awaitility.core.ThrowingRunnable check) {
        Awaitility.await().atMost(Duration.ofSeconds(20)).untilAsserted(check);
    }

    @Test
    @DisplayName("two files with the same key stay independent")
    void independentFiles() throws IOException {
        try (var context = new SpringApplicationBuilder(App.class).run()) {
            Limits limits = context.getBean(Limits.class);
            assertThat(limits.fromA).isEqualTo(10);
            assertThat(limits.fromB).isEqualTo(20);

            Files.writeString(A, "limit: 11\nmarker: 2\n");
            eventually(() -> assertThat(limits.marker).isEqualTo(2));

            assertThat(limits.fromA).isEqualTo(11);
            assertThat(limits.fromB).isEqualTo(20);
        }
    }

    @Test
    @DisplayName("a broken document keeps the value, and the next valid one applies")
    void brokenDocument() throws Exception {
        try (var context = new SpringApplicationBuilder(App.class).run()) {
            Limits limits = context.getBean(Limits.class);

            Files.writeString(A, "limit: [oops\n");
            Thread.sleep(1500); // well past the 50 ms debounce: there is no change to wait for
            assertThat(limits.fromA).isEqualTo(10);

            Files.writeString(A, "limit: 12\nmarker: 2\n");
            eventually(() -> assertThat(limits.fromA).isEqualTo(12));
        }
    }

    static class JsonLimits {
        @Marz(key = "limit", source = "file://target/live/c.json", defaultValue = "2")
        volatile int limit;
    }

    @EnableAutoConfiguration
    @Import({Limits.class, JsonLimits.class})
    static class JsonApp {}

    @Test
    @DisplayName("an explicit null and content after a JSON document are rejected without a restart")
    void invalidRoot(CapturedOutput output) throws IOException {
        Files.writeString(JSON, "{\"limit\": 4}");
        try (var context = new SpringApplicationBuilder(JsonApp.class).run()) {
            Limits yaml = context.getBean(Limits.class);
            JsonLimits json = context.getBean(JsonLimits.class);

            Files.writeString(A, "null\n");
            Files.writeString(JSON, "{\"limit\": 9} trailing text");
            eventually(() -> assertThat(output.getAll())
                    .contains("a.yml was not accepted: invalid yaml", "c.json was not accepted: invalid json"));
            assertThat(yaml.fromA).isEqualTo(10);
            assertThat(json.limit).isEqualTo(4);

            Files.writeString(A, "limit: 12\n");
            Files.writeString(JSON, "{\"limit\": 7}\n");
            eventually(() -> assertThat(yaml.fromA).isEqualTo(12));
            eventually(() -> assertThat(json.limit).isEqualTo(7));
        }
    }

    @Test
    @DisplayName("a missing key does not change the file")
    void inputIsNotRewritten() throws IOException {
        String before = "limit: 10   # keep this comment\nmarker: 1\n";
        Files.writeString(A, before);
        try (var context = new SpringApplicationBuilder(App.class).run()) {
            assertThat(context.getBean(Limits.class).absent).isEqualTo(7);
        }
        assertThat(Files.readString(A)).isEqualTo(before);
    }

    @Test
    @DisplayName("a rejected sensitive value does not reach the log, at startup or later")
    void sensitiveValue(CapturedOutput output) throws IOException {
        Files.writeString(A, "marker: 1\nsecret: " + SECRET + "\n");
        try (var context = new SpringApplicationBuilder(App.class).run()) {
            Limits limits = context.getBean(Limits.class);
            Files.writeString(A, "marker: 2\nsecret: " + SECRET + "-again\n");
            eventually(() -> assertThat(limits.marker).isEqualTo(2));
        }
        assertThat(output.getAll()).contains("secret").doesNotContain(SECRET);
    }

    static class Ranges {
        @Marz(key = "limit", source = "file://target/live/a.yml", defaultValue = "2", min = "1", max = "10")
        volatile int limit;
        @Marz(key = "marker", source = "file://target/live/a.yml")
        volatile int marker;
        volatile int rejected;

        @EventListener
        void onChange(MarzEvent event) {
            if (event.isFailure() && event.getFailure() instanceof MarzRangeException) rejected++;
        }
    }

    @EnableAutoConfiguration
    @Import(Ranges.class)
    static class RangesApp {}

    @Test
    @DisplayName("a value outside the permitted range is rejected at startup and later, and the next valid one applies")
    void permittedRange() throws IOException {
        Files.writeString(A, "limit: 11\nmarker: 1\n");
        try (var context = new SpringApplicationBuilder(RangesApp.class).run()) {
            Ranges ranges = context.getBean(Ranges.class);
            assertThat(ranges.limit).isEqualTo(2);

            Files.writeString(A, "limit: 10\nmarker: 2\n");
            eventually(() -> assertThat(ranges.limit).isEqualTo(10));

            Files.writeString(A, "limit: 0\nmarker: 3\n");
            eventually(() -> assertThat(ranges.marker).isEqualTo(3));
            eventually(() -> assertThat(ranges.rejected).isPositive());
            assertThat(ranges.limit).isEqualTo(10);

            Files.writeString(A, "limit: 1\nmarker: 3\n");
            eventually(() -> assertThat(ranges.limit).isEqualTo(1));
        }
    }

    static class SharedKey {
        @Marz(key = "limit", source = "file://target/live/a.yml", defaultValue = "3", max = "10")
        volatile int narrow;
        @Marz(key = "limit", source = "file://target/live/a.yml", defaultValue = "3", max = "100")
        volatile int wide;
    }

    @EnableAutoConfiguration
    @Import(SharedKey.class)
    static class SharedKeyApp {}

    @Test
    @DisplayName("a file that becomes blank keeps a value that only some fields accepted")
    void blankAfterPartlyAcceptedValue(CapturedOutput output) throws IOException {
        Files.writeString(A, "{}");
        try (var context = new SpringApplicationBuilder(SharedKeyApp.class).run()) {
            SharedKey limits = context.getBean(SharedKey.class);
            Files.writeString(A, "limit: 50\n");
            eventually(() -> assertThat(limits.wide).isEqualTo(50));

            Files.writeString(A, " \n");
            eventually(() -> assertThat(output.getAll()).contains("a.yml was not accepted: the document is blank"));
            assertThat(limits.narrow).isEqualTo(3);
            assertThat(limits.wide).isEqualTo(50);

            Files.writeString(A, "limit: 7\n");
            eventually(() -> assertThat(limits.narrow).isEqualTo(7));
            eventually(() -> assertThat(limits.wide).isEqualTo(7));
        }
    }

    // ── Write-back ──────────────────────────────────────────────────

    static class Defaults {
        @Marz(key = "explicit.limit", source = "file://target/live/a.yml", defaultValue = "7")
        volatile int explicit = 3;
        @Marz(key = "invalid.limit", source = "file://target/live/a.yml", defaultValue = "not-a-number")
        volatile int invalid = 3;
        @Marz(key = "limit", defaultValue = "5")
        volatile int inherited = 3;
        @Marz(key = "conflict", source = "file://target/live/a.yml", defaultValue = "5")
        volatile int five;
        @Marz(key = "conflict", source = "file://target/live/a.yml", defaultValue = "7")
        volatile int seven;
        @Marz(key = "shared", source = "file://target/live/a.yml", defaultValue = SECRET)
        volatile String ordinary;
        @Marz(key = "shared", source = "file://target/live/a.yml", defaultValue = SECRET, sensitive = true)
        volatile String careful;
    }

    @EnableAutoConfiguration
    @Import(Defaults.class)
    static class DefaultsApp {}

    @Test
    @DisplayName("write-back saves the defaults that were applied, agree and are not sensitive, once")
    void writeBack(CapturedOutput output) throws IOException {
        Files.writeString(A, "marker: 1\n");
        Files.writeString(JSON, "{\"marker\": 1}");
        List<Object> written = new ArrayList<>();
        for (int start = 1; start <= 2; start++) {
            try (var context = new SpringApplicationBuilder(DefaultsApp.class).run(
                    "--marz.write-back-enabled=true", "--marz.default-source=file://target/live/c.json")) {
                Defaults bean = context.getBean(Defaults.class);
                assertThat(bean.explicit).isEqualTo(7);
                assertThat(bean.invalid).isEqualTo(3);
                assertThat(bean.inherited).isEqualTo(5);
                assertThat(bean.five).isEqualTo(5);
                assertThat(bean.seven).isEqualTo(7);
                assertThat(bean.ordinary).isEqualTo(SECRET);
                assertThat(bean.careful).isEqualTo(SECRET);
            }
            ConfigFormatParser parser = new ConfigFormatParser();
            assertThat(parser.parseStrict(Files.readString(A), "a.yml"))
                    .isEqualTo(Map.of("marker", "1", "explicit.limit", "7"));
            assertThat(parser.parseStrict(Files.readString(JSON), "c.json"))
                    .isEqualTo(Map.of("marker", "1", "limit", "5"));
            for (Path file : List.of(A, JSON)) { // a write replaces the file, which changes its identity
                written.add(Files.readAttributes(file, BasicFileAttributes.class).fileKey());
            }
        }
        assertThat(written.subList(2, 4)).as("no write on restart").isEqualTo(written.subList(0, 2));
        assertThat(output.getAll()).doesNotContain(SECRET, "not-a-number");
    }

    // ── ConfigMap on a read-only volume ─────────────────────────────

    static class Mounted {
        @Marz(key = "limit")
        volatile int limit;
    }

    @EnableAutoConfiguration
    @Import(Mounted.class)
    static class MountedApp {}

    @Test
    @EnabledIfSystemProperty(named = "readonly.mount", matches = "/.+")
    @DisplayName("a ConfigMap on a read-only volume is watched, not polled every 30 seconds")
    void readOnlyConfigMap(CapturedOutput output) throws IOException {
        Path source = Path.of(System.getProperty("readonly.source"));
        Path mount = Path.of(System.getProperty("readonly.mount"));
        version(source, "..v1", 1);
        Files.deleteIfExists(source.resolve("marz.yml"));
        Files.createSymbolicLink(source.resolve("marz.yml"), Path.of("..data", "marz.yml"));
        assertThat(Files.isWritable(mount)).as("mount is read-only").isFalse();

        try (var context = new SpringApplicationBuilder(MountedApp.class)
                .run("--marz.default-source=file://" + mount.resolve("marz.yml"))) {
            Mounted bean = context.getBean(Mounted.class);
            assertThat(bean.limit).isEqualTo(1);
            assertThat(output.getAll()).contains("strategy=WATCHSERVICE, mount=KUBERNETES_CONFIGMAP");

            version(source, "..v2", 2);
            eventually(() -> assertThat(bean.limit).isEqualTo(2)); // 20 s, below any backup poll
        }
    }

    /** Publish a ConfigMap version the way the kubelet does: swap the ..data link atomically. */
    private static void version(Path dir, String name, int limit) throws IOException {
        Files.createDirectories(dir.resolve(name));
        Files.writeString(dir.resolve(name).resolve("marz.yml"), "limit: " + limit + "\n");
        Files.deleteIfExists(dir.resolve("..data_tmp"));
        Files.createSymbolicLink(dir.resolve("..data_tmp"), Path.of(name));
        Files.move(dir.resolve("..data_tmp"), dir.resolve("..data"),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }
}
