package com.mymarz.platform;

import com.mymarz.annotation.Marz;
import com.mymarz.autoconfigure.MarzAutoConfiguration;
import com.mymarz.core.MarzEvent;
import com.mymarz.core.MarzRegistry;
import com.mymarz.type.TypeCoercer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Spring beans that are replaced while a batch from the platform is being processed. */
@ExtendWith(OutputCaptureExtension.class)
class ReplacementDuringBatchTest {

    private static final String API_KEY = "test-secret-key";
    private static final String VALUE = "synthetic-batch";
    private static final String NEXT = "synthetic-next";

    static class Flag {
        @Marz(key = "flag") volatile boolean flag;
    }

    static class Token {
        @Marz(key = "token") volatile String token = "initial";
    }

    static class SensitiveToken {
        @Marz(key = "token", sensitive = true) volatile String token = "initial";
    }

    private final List<MarzEvent> tokenEvents = new CopyOnWriteArrayList<>();

    enum Moment {
        /** Another thread, before any change is applied. */
        AFTER_ACCEPTANCE,
        /** The listener of the flag, in the middle of the batch. */
        IN_LISTENER
    }

    @ParameterizedTest(name = "{0}, token first: {1}, write-back: {2}, one original bean stays: {3}")
    @CsvSource({
            "IN_LISTENER,false,false,false", "IN_LISTENER,false,true,false",
            "IN_LISTENER,true,false,false", "IN_LISTENER,true,true,false",
            "IN_LISTENER,false,false,true", "IN_LISTENER,false,true,true",
            "IN_LISTENER,true,false,true", "IN_LISTENER,true,true,true",
            "AFTER_ACCEPTANCE,false,false,false", "AFTER_ACCEPTANCE,false,true,false",
            "AFTER_ACCEPTANCE,true,false,false", "AFTER_ACCEPTANCE,true,true,false",
            "AFTER_ACCEPTANCE,false,false,true", "AFTER_ACCEPTANCE,false,true,true",
            "AFTER_ACCEPTANCE,true,false,true", "AFTER_ACCEPTANCE,true,true,true"})
    @DisplayName("a batch reaches only the beans that existed when it arrived; the next change reaches the new one")
    void replaced(Moment moment, boolean tokenFirst, boolean writeBack, boolean keepOne, @TempDir Path dir,
                  CapturedOutput output) throws Exception {
        Path file = Files.writeString(dir.resolve("config.yml"), "keep: 1\n");
        try (var context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", Map.of(
                    "marz.default-source", "file://" + file, "marz.write-back-enabled", String.valueOf(writeBack))));
            Runnable replace = () -> {
                context.getDefaultListableBeanFactory().destroySingleton("sensitive");
                if (!keepOne) {
                    context.getDefaultListableBeanFactory().destroySingleton("ordinary");
                    assertThat(context.getBean(MarzRegistry.class).getBindings("token")).isEmpty();
                }
                context.getBean("replacement");
            };
            if (moment == Moment.AFTER_ACCEPTANCE) {
                context.registerBean(MarzRegistry.class, () -> new MarzRegistry(context, new TypeCoercer()) {
                    @Override
                    public List<PlatformChange> acceptPlatformChanges(Map<String, String> changes, boolean override) {
                        List<PlatformChange> accepted = super.acceptPlatformChanges(changes, override);
                        if (changes.containsKey("flag")) {
                            CompletableFuture.runAsync(replace).orTimeout(10, TimeUnit.SECONDS).join();
                        }
                        return accepted;
                    }
                });
            }
            context.register(MarzAutoConfiguration.class);
            context.registerBean("flag", Flag.class);
            context.registerBean("sensitive", SensitiveToken.class);
            context.registerBean("ordinary", Token.class);
            context.registerBean("replacement", Token.class, definition -> definition.setLazyInit(true));
            context.refresh();
            MarzRegistry registry = context.getBean(MarzRegistry.class);
            assertThat(registry.getStateSnapshot().get("token").sensitive()).isTrue();
            Token ordinary = context.getBean("ordinary", Token.class);
            context.addApplicationListener(event -> {
                if (!(event instanceof MarzEvent change)) return;
                if (change.getKey().equals("token")) tokenEvents.add(change);
                if (change.getKey().equals("flag") && moment == Moment.IN_LISTENER) replace.run();
            });
            var handler = new ConfigUpdateHandler(registry, null, API_KEY, "local", false, writeBack);

            String changes = tokenFirst
                    ? "{\"token\":\"" + VALUE + "\",\"flag\":\"true\"}" : "{\"flag\":\"true\",\"token\":\"" + VALUE + "\"}";
            String response = handler.onMessage("{\"type\":\"CONFIG_SYNC\",\"changes\":" + changes
                    + ",\"hmac\":\"" + hmac(changes) + "\"}");

            Token replacement = context.getBean("replacement", Token.class);
            assertThat(context.getBean(Flag.class).flag).isTrue();
            assertThat(replacement.token).isEqualTo("initial");
            boolean beforeReplacement = tokenFirst && moment == Moment.IN_LISTENER;
            assertThat(ordinary.token).isEqualTo(beforeReplacement || keepOne ? VALUE : "initial");
            // Nothing holds the value when all beans were gone before its turn, so it is not acknowledged.
            if (beforeReplacement || keepOne) assertThat(response).doesNotContain("NACK");
            else assertThat(response).contains("CONFIG_ACK", "\"reason\":\"KEY_NOT_FOUND\"");
            assertThat(tokenEvents).hasSize(beforeReplacement ? 2 : keepOne ? 1 : 0).allSatisfy(event -> {
                assertThat(event.getSource()).isNotSameAs(replacement);
                assertThat(event.getNewValue()).isEqualTo("***");
                assertThat(event.toString()).doesNotContain(VALUE);
            });
            if (writeBack) await().untilAsserted(() -> assertThat(Files.readString(file)).contains("flag: true"));
            assertThat(file).hasContent(writeBack ? "keep: 1\nflag: true" : "keep: 1");

            tokenEvents.clear();
            assertThat(handler.onMessage("{\"type\":\"CONFIG_UPDATE\",\"changeId\":\"c\",\"key\":\"token\",\"value\":\""
                    + NEXT + "\",\"hmac\":\"" + hmac("token:" + NEXT) + "\"}")).contains("CONFIG_ACK");

            assertThat(replacement.token).isEqualTo(NEXT);
            assertThat(tokenEvents).hasSize(keepOne ? 2 : 1)
                    .allSatisfy(event -> assertThat(event.getNewValue()).isEqualTo(keepOne ? "***" : NEXT));
            if (writeBack && !keepOne) {
                await().untilAsserted(() -> assertThat(Files.readString(file)).contains("token: " + NEXT));
            }
        }
        assertThat(Files.readString(file)).doesNotContain(VALUE);
        assertThat(output).doesNotContain(VALUE);
    }

    private static String hmac(String payload) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(API_KEY.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
    }
}
