package com.mymarz.core;

import com.mymarz.source.ConfigFormatParser;
import com.mymarz.type.TypeCoercer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

/** How the sources of an application are named and listed. */
class SourceStatusesTest {

    @TempDir Path dir;

    private final MarzRegistry registry = new MarzRegistry(e -> { }, new TypeCoercer());

    private ConfigSourceResolver resolver(String defaultSource) {
        return new ConfigSourceResolver(new ConfigFormatParser(), registry, new SourceStrategyResolver(), defaultSource, 60_000);
    }

    @Test
    @DisplayName("a source is listed once, however it is written, under a name that does not tell its location")
    void names() throws Exception {
        Path secret = Files.createDirectory(dir.resolve("path-marker"));
        Path file = Files.writeString(secret.resolve("a.yml"), "key-marker: value-marker\n");
        ConfigSourceResolver resolver = resolver("file://" + file);
        assertThat(resolver.getSourceStatuses()).isEmpty();

        resolver.resolve("platform://marz");
        resolver.resolve("file:" + secret + "/./a.yml");
        resolver.resolve("http://user-marker:pass-marker@127.0.0.1:1/path-marker?token=query-marker");
        resolver.resolve("file://" + secret + "/missing.yml");
        resolver.resolve("unknown://marker");

        var statuses = resolver.getSourceStatuses();
        assertThat(statuses).containsOnlyKeys("file-1", "http-2", "file-3");
        assertThat(statuses.keySet()).containsExactly("file-1", "http-2", "file-3");
        assertThat(statuses.get("file-1").isFailing()).isFalse();
        assertThat(statuses.get("http-2").failure()).isEqualTo(SourceFailure.CONNECTION);
        assertThat(statuses.get("file-3").failure()).isEqualTo(SourceFailure.NOT_FOUND);
        assertThat(statuses.toString()).doesNotContain("marker", "127.0.0.1", "yml");
    }

    @Test
    @DisplayName("a classpath resource in a JAR is valid since it was read, and one in a directory is a file")
    void classpath() throws Exception {
        Path jar = dir.resolve("app.jar");
        try (var out = new JarOutputStream(Files.newOutputStream(jar))) {
            out.putNextEntry(new JarEntry("in-jar.yml"));
            out.write("limit: 4\n".getBytes());
        }
        Files.writeString(dir.resolve("in-dir.yml"), "limit: 4\n");
        ClassLoader original = Thread.currentThread().getContextClassLoader();
        try (var loader = new URLClassLoader(new URL[] {jar.toUri().toURL(), dir.toUri().toURL()}, original)) {
            Thread.currentThread().setContextClassLoader(loader);
            ConfigSourceResolver resolver = resolver(null);
            resolver.resolve("classpath:in-jar.yml");
            resolver.resolve("classpath:in-dir.yml");
            resolver.resolve("classpath:/in-dir.yml");
            var statuses = resolver.getSourceStatuses();
            assertThat(statuses).containsOnlyKeys("classpath-1", "file-2");
            SourceStatus status = statuses.get("classpath-1");
            assertThat(status.lastSuccess()).isNotNull().isEqualTo(status.lastCheck());
            assertThat(status.lastChange()).isNull();
            assertThat(status.totals().validChecks()).isEqualTo(1);
        } finally {
            Thread.currentThread().setContextClassLoader(original);
        }
    }

    @Test
    @DisplayName("the time since a success is not negative when the system clock is set back")
    void clockSetBack() {
        Instant now = Instant.now();
        SourceStatus status = SourceStatus.readOnce(SourceStatus.Transport.CLASSPATH, now, Duration.ZERO);
        assertThat(status.timeSinceSuccess(now.minusSeconds(5))).contains(Duration.ZERO);
    }
}
