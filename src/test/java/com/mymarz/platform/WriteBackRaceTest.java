package com.mymarz.platform;

import com.mymarz.annotation.Marz;
import com.mymarz.core.ConfigSourceResolver;
import com.mymarz.core.MarzBeanPostProcessor;
import com.mymarz.core.MarzRegistry;
import com.mymarz.core.SelfRegistrar;
import com.mymarz.core.SourceStrategyResolver;
import com.mymarz.core.WriteTargets;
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

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Beans that change on another thread after a value was chosen for saving, but before the file is replaced. */
@Timeout(30)
class WriteBackRaceTest {

    private static final String API_KEY = "test-secret-key";
    private static final String VALUE = "synthetic-pending";

    static class Token {
        @Marz(key = "token", defaultValue = VALUE) volatile String token;
    }

    static class SensitiveToken {
        @Marz(key = "token", sensitive = true) volatile String token = "initial";
    }

    static class Replacement {
        @Marz(key = "token") volatile String token = "initial";
    }

    static class Flag {
        @Marz(key = "flag", defaultValue = "true") volatile boolean flag;
    }

    enum Change {
        SENSITIVE_FIELD_JOINS(false), OWNER_REPLACED(false), ONE_OF_TWO_OWNERS_REMOVED(true), NONE(true);

        final boolean tokenSaved;

        Change(boolean tokenSaved) { this.tokenSaved = tokenSaved; }
    }

    @TempDir Path dir;
    private Path file;
    private ConfigSourceResolver resolver;
    private MarzBeanPostProcessor processor;
    private final SelfRegistrar registrar = new SelfRegistrar(true);
    private final Token owner = new Token();
    /** Run once, on another thread, when a writer looks at the flag. */
    private final AtomicReference<Runnable> whileChecking = new AtomicReference<>();

    private final MarzRegistry registry = new MarzRegistry(event -> {}, new TypeCoercer()) {
        @Override
        public Set<String> getSensitiveSources(String key) {
            Set<String> sources = super.getSensitiveSources(key);
            if (key.equals("flag") && !Thread.currentThread().getName().equals("message")) {
                Runnable change = whileChecking.getAndSet(null);
                if (change != null) elsewhere(change);
            }
            return sources;
        }
    };

    private static void elsewhere(Runnable change) {
        CompletableFuture.runAsync(change).orTimeout(10, TimeUnit.SECONDS).join();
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
        resolver.stopAll();
    }

    private void add(Object bean) {
        processor.postProcessAfterInitialization(bean, "bean");
    }

    private void addAll(boolean tokenFirst, Change change) {
        if (tokenFirst) add(owner);
        add(new Flag());
        if (!tokenFirst) add(owner);
        if (change == Change.ONE_OF_TWO_OWNERS_REMOVED) add(new Token());
    }

    private void perform(Change change) {
        switch (change) {
            case SENSITIVE_FIELD_JOINS -> add(new SensitiveToken());
            case OWNER_REPLACED -> {
                processor.postProcessBeforeDestruction(owner, "bean");
                assertThat(registry.getBindings("token")).isEmpty();
                add(new Replacement());
            }
            case ONE_OF_TWO_OWNERS_REMOVED -> processor.postProcessBeforeDestruction(owner, "bean");
            case NONE -> { }
        }
    }

    private void assertSaved(Change change) throws IOException {
        Map<String, String> expected = new LinkedHashMap<>(Map.of("keep", "1", "flag", "true"));
        if (change.tokenSaved) expected.put("token", VALUE);
        assertThat(new ConfigFormatParser().parseStrict(Files.readString(file), "config.yml")).isEqualTo(expected);
        await().untilAsserted(() -> assertThat(dir).isDirectoryNotContaining(path -> !path.equals(file)));
    }

    @ParameterizedTest(name = "{0}, token first: {1}")
    @CsvSource({"SENSITIVE_FIELD_JOINS,true", "OWNER_REPLACED,true", "ONE_OF_TWO_OWNERS_REMOVED,true", "NONE,true",
            "SENSITIVE_FIELD_JOINS,false", "OWNER_REPLACED,false", "ONE_OF_TWO_OWNERS_REMOVED,false", "NONE,false"})
    @DisplayName("a missing default is saved only if its field still allows it when the file is replaced")
    void startupDefaults(Change change, boolean tokenFirst) throws Exception {
        addAll(tokenFirst, change);
        whileChecking.set(() -> perform(change));

        registrar.writeAll();

        assertThat(whileChecking).hasNullValue();
        assertSaved(change);
    }

    @ParameterizedTest(name = "{0}, token first: {1}")
    @CsvSource({"SENSITIVE_FIELD_JOINS,true", "OWNER_REPLACED,true", "ONE_OF_TWO_OWNERS_REMOVED,true", "NONE,true",
            "SENSITIVE_FIELD_JOINS,false", "OWNER_REPLACED,false", "ONE_OF_TWO_OWNERS_REMOVED,false", "NONE,false"})
    @DisplayName("a platform value is saved only if its fields still allow it when the file is replaced")
    void platformValues(Change change, boolean tokenFirst) throws Exception {
        addAll(tokenFirst, change);
        whileChecking.set(() -> perform(change));
        var handler = new ConfigUpdateHandler(registry, null, API_KEY, "local", true, true);
        String changes = tokenFirst
                ? "{\"token\":\"" + VALUE + "\",\"flag\":\"true\"}" : "{\"flag\":\"true\",\"token\":\"" + VALUE + "\"}";
        String message = "{\"type\":\"CONFIG_SYNC\",\"changes\":" + changes + ",\"hmac\":\"" + hmac(changes) + "\"}";

        // On a thread of its own, because only the check on the writer thread is to be interrupted
        var response = new AtomicReference<String>();
        Thread sender = new Thread(() -> response.set(handler.onMessage(message)), "message");
        sender.start();
        sender.join(10_000);

        assertThat(response.get()).contains("CONFIG_ACK").doesNotContain("NACK");
        await().untilAsserted(() -> assertThat(Files.readString(file)).contains("flag: true"));
        assertThat(whileChecking).hasNullValue();
        assertSaved(change);
    }

    /** Save both settings, and run the action after the new content was prepared from them. */
    private int save(Runnable afterPreparation) throws IOException {
        return WriteTargets.save(registry, Set.of("token", "flag"), () -> {
            Map<String, String> values = new LinkedHashMap<>(Map.of("flag", "true"));
            boolean owned = registry.getBindings("token").stream().anyMatch(b -> b.bean() instanceof Token);
            if (owned && !WriteTargets.isSensitive(registry, "token", file)) values.put("token", VALUE);
            return values;
        }, values -> {
            var update = new ConfigFileWriter().prepare(file, values);
            elsewhere(afterPreparation);
            return update;
        });
    }

    @ParameterizedTest
    @EnumSource(Change.class)
    @DisplayName("prepared content is discarded if a field changes before the file is replaced")
    void afterPreparation(Change change) throws IOException {
        addAll(true, change);
        var once = new AtomicReference<Runnable>(() -> perform(change));

        int saved = save(() -> {
            Runnable action = once.getAndSet(null);
            if (action != null) action.run();
        });

        assertThat(saved).isEqualTo(change.tokenSaved ? 2 : 1);
        assertSaved(change);
    }

    @Test
    @DisplayName("a setting whose fields keep changing is left out, and does not hold up the others")
    void restlessSetting() throws IOException {
        addAll(true, Change.NONE);
        var attempts = new AtomicInteger();

        int saved = save(() -> {
            attempts.incrementAndGet();
            add(new Replacement());
        });

        assertThat(saved).isEqualTo(1);
        assertThat(attempts).hasValueLessThan(10);
        assertSaved(Change.SENSITIVE_FIELD_JOINS);
    }

    private static String hmac(String payload) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(API_KEY.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
    }
}
