package com.mymarz.source;

import com.mymarz.core.FieldBinding;
import com.mymarz.core.MarzRegistry;
import com.mymarz.core.SourceStrategyResolver.Strategy;
import com.mymarz.type.TypeCoercer;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A document that cannot be read keeps the last accepted settings; only a valid one can remove them. */
@ExtendWith(OutputCaptureExtension.class)
class RejectedDocumentTest {

    static class Holder {
        volatile int size;
    }

    @TempDir Path dir;

    private final MarzRegistry registry = new MarzRegistry(e -> { }, new TypeCoercer());
    private final Holder holder = new Holder();

    private void bind(String uri, String initial) throws Exception {
        holder.size = Integer.parseInt(initial);
        Field field = Holder.class.getDeclaredField("size");
        field.setAccessible(true); // as the BeanPostProcessor does
        registry.register("size", new FieldBinding(holder, "Holder", "size", field,
                new AtomicReference<>(holder.size), int.class, "size", uri, false, "2"));
    }

    private FileConfigSource open(Path file) {
        return new FileConfigSource("file://" + file, new ConfigFormatParser(), registry, Strategy.DEGRADED_POLL);
    }

    /** Run the same check the scheduler runs, without waiting for its interval. */
    private static void poll(FileConfigSource source) throws Exception {
        Method poll = FileConfigSource.class.getDeclaredMethod("safetyNetPoll");
        poll.setAccessible(true);
        poll.invoke(source);
    }

    @ParameterizedTest
    @ValueSource(strings = {"size: [4\n", "- size\n", "just text", "", "  \n", "size: 1\n---\nsize: 2\n"})
    @DisplayName("a broken, non-map or blank document keeps the value, and the next valid one applies")
    void brokenYaml(String broken) throws Exception {
        Path file = Files.writeString(dir.resolve("a.yml"), "size: 4\n");
        bind("file://" + file, "4");
        FileConfigSource source = open(file);

        Files.writeString(file, broken);
        poll(source);
        assertThat(holder.size).isEqualTo(4);
        assertThat(source.resolve("size")).isEqualTo("4");

        Files.writeString(file, "size: 6\n");
        poll(source);
        assertThat(holder.size).isEqualTo(6);
    }

    @Test
    @DisplayName("a missing file keeps the value")
    void missingFile() throws Exception {
        Path file = Files.writeString(dir.resolve("a.yml"), "size: 4\n");
        bind("file://" + file, "4");
        FileConfigSource source = open(file);

        Files.delete(file);
        poll(source);

        assertThat(holder.size).isEqualTo(4);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "# nothing here\n", "other: 1\n"})
    @DisplayName("a valid document without the key removes the setting")
    void intentionalRemoval(String document) throws Exception {
        Path file = Files.writeString(dir.resolve("a.yml"), "size: 4\n");
        bind("file://" + file, "4");
        FileConfigSource source = open(file);

        Files.writeString(file, document);
        poll(source);

        assertThat(holder.size).isEqualTo(2);
    }

    @Test
    @DisplayName("a file that is broken at startup is retried and applies once it is fixed")
    void brokenAtStartup() throws Exception {
        Path file = Files.writeString(dir.resolve("a.yml"), "size: [4\n");
        bind("file://" + file, "2");
        FileConfigSource source = open(file);
        assertThat(source.resolve("size")).isNull();

        Files.writeString(file, "size: 6\n");
        poll(source);

        assertThat(holder.size).isEqualTo(6);
    }

    @Test
    @DisplayName("the failure is reported once, with a position and without the content")
    void failureIsRedacted(CapturedOutput output) throws Exception {
        Path file = Files.writeString(dir.resolve("a.yml"), "size: 4\n");
        FileConfigSource source = open(file);

        Files.writeString(file, "size: 4\npassword: \"s3cr3t-value\n");
        poll(source);
        poll(source);

        assertThat(output.getAll()).contains("invalid yaml at line").doesNotContain("s3cr3t-value");
        assertThat(output.getAll().split("was not accepted", -1)).hasSize(2);
    }

    @Test
    @DisplayName("strict parsing separates a broken document from an empty one")
    void strictParsing() {
        ConfigFormatParser parser = new ConfigFormatParser();
        assertThat(parser.parseStrict("{}", "a.json")).isEmpty();
        assertThatThrownBy(() -> parser.parseStrict("{\"token\": s3cr3t", "a.json"))
                .isInstanceOf(ConfigParseException.class).hasMessageContaining("invalid json at line 1")
                .hasMessageNotContaining("s3cr3t").hasNoCause();
        assertThatThrownBy(() -> parser.parseStrict("null", "a.json")).isInstanceOf(ConfigParseException.class);
        assertThatThrownBy(() -> parser.parseStrict("a: &x\n  b: *x\n", "a.yml")).isInstanceOf(ConfigParseException.class);
    }

    @Test
    @DisplayName("HTTP: a broken response keeps the settings and the ETag of the last accepted one")
    void httpKeepsEtag() throws Exception {
        AtomicReference<String> body = new AtomicReference<>("{\"size\": 4}");
        AtomicReference<String> etag = new AtomicReference<>("v1");
        AtomicReference<String> ifNoneMatch = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            ifNoneMatch.set(exchange.getRequestHeaders().getFirst("If-None-Match"));
            byte[] bytes = body.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("ETag", etag.get());
            exchange.sendResponseHeaders(200, bytes.length == 0 ? -1 : bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            String uri = "http://127.0.0.1:" + server.getAddress().getPort() + "/config.json";
            bind(uri, "4");
            HttpConfigSource source = new HttpConfigSource(uri, new ConfigFormatParser(), registry, 60);

            for (String broken : new String[] {"<html>oops</html>", "", "{\"size\": "}) {
                body.set(broken);
                etag.set("broken");
                source.poll();
                assertThat(holder.size).isEqualTo(4);
                assertThat(source.getLastEtag()).isEqualTo("v1");
            }
            assertThat(source.getConsecutiveFailures()).isEqualTo(3);

            body.set("{\"size\": 6}");
            etag.set("v2");
            source.poll();
            assertThat(ifNoneMatch.get()).isEqualTo("v1");
            assertThat(holder.size).isEqualTo(6);
            assertThat(source.getLastEtag()).isEqualTo("v2");
            assertThat(source.getConsecutiveFailures()).isZero();
        } finally {
            server.stop(0);
        }
    }
}
