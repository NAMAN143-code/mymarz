package com.mymarz.core;

import com.mymarz.annotation.Marz;
import com.mymarz.platform.ConfigUpdateHandler;
import com.mymarz.source.ConfigFileWriter;
import com.mymarz.source.ConfigFormatParser;
import com.mymarz.type.TypeCoercer;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import org.awaitility.Awaitility;

/** What reaches the disk, in any file, when a setting becomes sensitive while it is about to be saved. */
@Timeout(30)
class StagedContentTest {

    private static final String API_KEY = "test-secret-key";
    private static final String VALUE = "synthetic-pending";

    static class Token {
        @Marz(key = "token", defaultValue = VALUE) volatile String token;
    }

    static class SensitiveToken {
        @Marz(key = "token", sensitive = true) volatile String token = "initial";
    }

    static class Flag {
        @Marz(key = "flag", defaultValue = "true") volatile boolean flag;
    }

    enum Writer { PLATFORM_VALUES, STARTUP_DEFAULTS }

    /** When the sensitive field is registered. */
    enum Moment { WHILE_CHECKING, BEFORE_COMMIT, NEVER }

    @TempDir Path dir;
    @TempDir Path recordings;
    private Path file;
    private ConfigSourceResolver resolver;
    private MarzBeanPostProcessor processor;
    private final SelfRegistrar registrar = new SelfRegistrar(true);

    private volatile Moment pauseAt = Moment.NEVER;
    private final CountDownLatch paused = new CountDownLatch(1);
    private final CountDownLatch resume = new CountDownLatch(1);
    /** The content of all other files next to the config file, each time an update was about to be committed. */
    private final Queue<String> stagedBeforeCommit = new ConcurrentLinkedQueue<>();

    private final MarzRegistry registry = new MarzRegistry(event -> {}, new TypeCoercer()) {
        @Override
        public Set<String> getSensitiveSources(String key) {
            Set<String> sources = super.getSensitiveSources(key);
            if (key.equals("flag")) pause(Moment.WHILE_CHECKING);
            return sources;
        }

        @Override
        Set<String> commitIfUnchanged(Map<String, Object> versions, ConfigFileWriter.Update update) throws IOException {
            pause(Moment.BEFORE_COMMIT);
            for (Path other : otherFiles()) stagedBeforeCommit.add(Files.readString(other));
            return super.commitIfUnchanged(versions, update);
        }
    };

    private void pause(Moment moment) {
        String thread = Thread.currentThread().getName();
        if (pauseAt != moment || !(thread.equals("marz-cold-path") || thread.equals("startup"))) return;
        pauseAt = Moment.NEVER;
        paused.countDown();
        await(resume);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    private List<Path> otherFiles() {
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(path -> !path.equals(file)).toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @BeforeEach
    void setUp() throws IOException {
        file = Files.writeString(dir.resolve("config.yml"), "keep: 1\n");
        resolver = new ConfigSourceResolver(new ConfigFormatParser(), registry, new SourceStrategyResolver(),
                "file://" + file, 60_000L);
        processor = new MarzBeanPostProcessor(registry, new TypeCoercer(), resolver, registrar);
    }

    @AfterEach
    void tearDown() {
        resume.countDown();
        resolver.stopAll();
    }

    private void add(Object bean) {
        processor.postProcessAfterInitialization(bean, "bean");
    }

    private void start(Writer writer, boolean writeBack, boolean tokenFirst) throws Exception {
        if (writer == Writer.STARTUP_DEFAULTS) {
            new Thread(registrar::writeAll, "startup").start();
            return;
        }
        var handler = new ConfigUpdateHandler(registry, null, API_KEY, "local", true, writeBack);
        String token = "\"token\":\"" + VALUE + "\"";
        String changes = tokenFirst ? "{" + token + ",\"flag\":\"true\"}" : "{\"flag\":\"true\"," + token + "}";
        assertThat(handler.onMessage(
                "{\"type\":\"CONFIG_SYNC\",\"changes\":" + changes + ",\"hmac\":\"" + hmac(changes) + "\"}"))
                .contains("CONFIG_ACK").doesNotContain("NACK");
    }

    @ParameterizedTest(name = "{0}, {1}, token first: {2}")
    @CsvSource({
            "PLATFORM_VALUES,WHILE_CHECKING,true", "PLATFORM_VALUES,WHILE_CHECKING,false",
            "PLATFORM_VALUES,BEFORE_COMMIT,true", "PLATFORM_VALUES,BEFORE_COMMIT,false",
            "PLATFORM_VALUES,NEVER,true", "PLATFORM_VALUES,NEVER,false",
            "STARTUP_DEFAULTS,WHILE_CHECKING,true", "STARTUP_DEFAULTS,WHILE_CHECKING,false",
            "STARTUP_DEFAULTS,BEFORE_COMMIT,true", "STARTUP_DEFAULTS,BEFORE_COMMIT,false",
            "STARTUP_DEFAULTS,NEVER,true", "STARTUP_DEFAULTS,NEVER,false"})
    @DisplayName("a value that has become sensitive is not written to any file, not even a temporary one")
    void onlyPublishedContentIsWritten(Writer writer, Moment moment, boolean tokenFirst) throws Exception {
        if (tokenFirst) add(new Token());
        add(new Flag());
        if (!tokenFirst) add(new Token());
        pauseAt = moment;

        Map<Path, Long> written;
        try (Recording recording = new Recording()) {
            recording.enable("jdk.FileWrite").withThreshold(Duration.ZERO);
            recording.start();
            start(writer, true, tokenFirst);
            if (moment != Moment.NEVER) {
                await(paused);
                CompletableFuture.runAsync(() -> add(new SensitiveToken())).get(10, TimeUnit.SECONDS);
                assertThat(registry.getSensitiveSources("token")).isNotEmpty();
                assertThat(otherFiles()).as("files before the writer continues").isEmpty();
                resume.countDown();
            }
            Awaitility.await().untilAsserted(() -> assertThat(Files.readString(file)).contains("flag: true"));
            Awaitility.await().untilAsserted(() -> assertThat(otherFiles()).isEmpty());
            recording.stop();
            written = bytesWritten(recording);
        }

        Map<String, String> expected = new LinkedHashMap<>(Map.of("keep", "1", "flag", "true"));
        if (moment == Moment.NEVER) expected.put("token", VALUE);
        assertThat(new ConfigFormatParser().parseStrict(Files.readString(file), "config.yml")).isEqualTo(expected);
        assertThat(stagedBeforeCommit).isEmpty();
        // Every byte that was written is now in the config file, so no other content was ever on disk.
        assertThat(written.values()).containsExactly(Files.size(file));
    }

    /** @return the number of bytes written to each file in the directory of the config file */
    private Map<Path, Long> bytesWritten(Recording recording) throws IOException {
        Path directory = dir.toRealPath(); // the writer follows links
        Path dump = recordings.resolve("writes.jfr");
        recording.dump(dump);
        return RecordingFile.readAllEvents(dump).stream()
                .filter(event -> event.getString("path") != null && path(event).startsWith(directory))
                .collect(Collectors.groupingBy(StagedContentTest::path,
                        Collectors.summingLong(event -> event.getLong("bytesWritten"))));
    }

    private static Path path(RecordedEvent event) {
        return Path.of(event.getString("path"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("without write-back, no file is created or changed")
    void writeBackDisabled(boolean tokenFirst) throws Exception {
        add(new Token());
        add(new Flag());

        new SelfRegistrar(false).writeAll();
        start(Writer.PLATFORM_VALUES, false, tokenFirst);

        assertThat(otherFiles()).isEmpty();
        assertThat(file).hasContent("keep: 1\n");
    }

    private static String hmac(String payload) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(API_KEY.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
    }
}
