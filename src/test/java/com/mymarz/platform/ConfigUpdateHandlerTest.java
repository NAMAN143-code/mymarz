package com.mymarz.platform;

import com.mymarz.core.FieldBinding;
import com.mymarz.core.MarzRegistry;
import com.mymarz.type.NumericRange;
import com.mymarz.type.TypeCoercer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.ApplicationEventPublisher;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.*;

class ConfigUpdateHandlerTest {

    private static final String API_KEY = "test-secret-key";

    private MarzRegistry registry;
    private PlatformAgent agent;
    private ConfigUpdateHandler handler;
    private List<String> sentMessages;

    @BeforeEach
    void setUp() {
        registry = new MarzRegistry(mock(ApplicationEventPublisher.class), new TypeCoercer());

        var config = new com.mymarz.autoconfigure.MarzProperties.Platform();
        config.setApiKey(API_KEY);
        config.setEndpoint("wss://localhost:19999/agent");

        agent = spy(new PlatformAgent(config, List.of()));
        doReturn(true).when(agent).isConnected();
        doReturn(true).when(agent).send(anyString());

        handler = new ConfigUpdateHandler(registry, agent, API_KEY, "test-instance-001");
    }

    // ═══════════════════════════════════════════════════════════════════
    // HMAC VALIDATION
    // ═══════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("validateHmac: valid HMAC passes")
    void validHmac() {
        String payload = "feature.enabled:true";
        String hmac = computeHmac(payload, API_KEY);
        assertThat(handler.validateHmac(payload, hmac)).isTrue();
    }

    @Test
    @DisplayName("validateHmac: wrong HMAC rejected")
    void invalidHmac() {
        assertThat(handler.validateHmac("payload", "badhmac123")).isFalse();
    }

    @Test
    @DisplayName("validateHmac: null HMAC rejected")
    void nullHmac() {
        assertThat(handler.validateHmac("payload", null)).isFalse();
    }

    @Test
    @DisplayName("validateHmac: empty HMAC rejected")
    void emptyHmac() {
        assertThat(handler.validateHmac("payload", "")).isFalse();
    }

    // ═══════════════════════════════════════════════════════════════════
    // CONFIG_UPDATE
    // ═══════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("CONFIG_UPDATE: valid HMAC + known key → ACK")
    void configUpdateSuccess() throws Exception {
        TestFields bean = registerBinding("feature.enabled", false, boolean.class);
        String hmac = computeHmac("feature.enabled:true", API_KEY);

        String msg = "{\"type\":\"CONFIG_UPDATE\",\"changeId\":\"chg-001\",\"key\":\"feature.enabled\",\"value\":\"true\",\"hmac\":\"" + hmac + "\"}";
        String response = handler.onMessage(msg);

        assertThat(response).contains("CONFIG_ACK");
        assertThat(response).contains("chg-001");
        assertThat(response).contains("\"applied\":true");
        assertThat(bean.testField).isEqualTo(true);
    }

    @Test
    @DisplayName("CONFIG_UPDATE: invalid HMAC → NACK(HMAC_INVALID)")
    void configUpdateInvalidHmac() throws Exception {
        registerBinding("feature.enabled", false, boolean.class);

        String msg = "{\"type\":\"CONFIG_UPDATE\",\"changeId\":\"chg-002\",\"key\":\"feature.enabled\",\"value\":\"true\",\"hmac\":\"badhmac\"}";
        String response = handler.onMessage(msg);

        assertThat(response).contains("CONFIG_NACK");
        assertThat(response).contains("HMAC_INVALID");
    }

    @Test
    @DisplayName("CONFIG_UPDATE: unknown key → NACK(KEY_NOT_FOUND)")
    void configUpdateKeyNotFound() {
        String hmac = computeHmac("nonexistent.key:value", API_KEY);

        String msg = "{\"type\":\"CONFIG_UPDATE\",\"changeId\":\"chg-003\",\"key\":\"nonexistent.key\",\"value\":\"value\",\"hmac\":\"" + hmac + "\"}";
        String response = handler.onMessage(msg);

        assertThat(response).contains("CONFIG_NACK");
        assertThat(response).contains("KEY_NOT_FOUND");
    }

    @Test
    @DisplayName("CONFIG_UPDATE: unrelated message type → null")
    void unrelatedMessageIgnored() {
        String response = handler.onMessage("{\"type\":\"HEARTBEAT\"}");
        assertThat(response).isNull();
    }

    // ═══════════════════════════════════════════════════════════════════
    // CONFIG_SYNC
    // ═══════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("CONFIG_SYNC: empty changes → in sync")
    void configSyncEmpty() {
        String hmac = computeHmac("{}", API_KEY);
        String msg = "{\"type\":\"CONFIG_SYNC\",\"changes\":{},\"hmac\":\"" + hmac + "\"}";
        String response = handler.onMessage(msg);
        assertThat(response).isNull();
    }

    @Test
    @DisplayName("CONFIG_SYNC: applies batch changes")
    void configSyncBatch() throws Exception {
        TestFields flag = registerBinding("feature.a", false, boolean.class);
        TestFields limit = registerBinding("rate.limit", 100, int.class);

        String changesBlock = "{\"feature.a\":\"true\",\"rate.limit\":\"500\"}";
        String hmac = computeHmac(changesBlock, API_KEY);

        String msg = "{\"type\":\"CONFIG_SYNC\",\"changes\":" + changesBlock + ",\"hmac\":\"" + hmac + "\"}";
        String response = handler.onMessage(msg);

        assertThat(response).contains("CONFIG_ACK");
        assertThat(response).contains("feature.a");
        assertThat(response).contains("rate.limit");
        assertThat(flag.testField).isEqualTo(true);
        assertThat(limit.testField).isEqualTo(500);
    }

    // ═══════════════════════════════════════════════════════════════════
    // SCOPE AND PERSISTENCE
    // ═══════════════════════════════════════════════════════════════════

    static class LocalSettings {
        volatile int limit = 1;
        volatile boolean flag = false;
        volatile String token = "old";
    }

    private LocalSettings bindLocal(Path file) throws Exception {
        LocalSettings bean = new LocalSettings();
        for (Field f : LocalSettings.class.getDeclaredFields()) {
            if (f.isSynthetic()) continue;
            f.setAccessible(true);
            registry.register(f.getName(), new FieldBinding(bean, "LocalSettings", f.getName(), f,
                    new AtomicReference<>(f.get(bean)), f.getType(), f.getName(),
                    "file://" + file, f.getName().equals("token")));
        }
        return bean;
    }

    private static String sync(String changes) {
        return "{\"type\":\"CONFIG_SYNC\",\"changes\":" + changes + ",\"hmac\":\"" + computeHmac(changes, API_KEY) + "\"}";
    }

    @Test
    @DisplayName("a file-bound setting is refused unless overriding local sources is authorized")
    void localSourceRefused(@TempDir Path dir) throws Exception {
        LocalSettings bean = bindLocal(dir.resolve("a.yml"));

        assertThat(handler.onMessage(sync("{\"limit\":\"5\"}"))).contains("SOURCE_NOT_ALLOWED").doesNotContain("CONFIG_ACK");
        assertThat(bean.limit).isEqualTo(1);
    }

    @Test
    @DisplayName("a value outside the range is answered with OUT_OF_RANGE and not saved; its siblings are")
    void outOfRange(@TempDir Path dir) throws Exception {
        Path file = Files.writeString(dir.resolve("a.yml"), "limit: 1\n");
        LocalSettings bean = new LocalSettings();
        for (String name : List.of("limit", "flag")) {
            Field f = LocalSettings.class.getDeclaredField(name);
            f.setAccessible(true);
            String max = name.equals("limit") ? "10" : "";
            registry.register(name, new FieldBinding(bean, "LocalSettings", name, f,
                    new AtomicReference<>(f.get(bean)), f.getType(), name, "file://" + file, false, "",
                    "file://" + file, NumericRange.of("", max, f.getType(), new TypeCoercer())));
        }
        ConfigUpdateHandler persisting = new ConfigUpdateHandler(registry, agent, API_KEY, "i", true, true);

        String response = persisting.onMessage(sync("{\"limit\":\"11\",\"flag\":\"true\"}"));

        assertThat(response).contains("\"reason\":\"OUT_OF_RANGE\"", "CONFIG_ACK");
        assertThat(bean.limit).isEqualTo(1);
        assertThat(bean.flag).isTrue();
        await().untilAsserted(() -> assertThat(Files.readString(file)).contains("flag: true"));
        assertThat(Files.readString(file)).contains("limit: 1").doesNotContain("11");
    }

    @Test
    @DisplayName("a partly successful sync saves only accepted, non-sensitive values and keeps JSON as JSON")
    void partialSyncPersistsAcceptedOnly(@TempDir Path dir) throws Exception {
        Path file = Files.writeString(dir.resolve("a.json"), "{\"limit\": 1, \"token\": \"old\"}");
        LocalSettings bean = bindLocal(file);
        ConfigUpdateHandler persisting = new ConfigUpdateHandler(registry, agent, API_KEY, "i", true, true);

        String response = persisting.onMessage(sync("{\"limit\":\"not-a-number\",\"flag\":\"true\",\"token\":\"new-secret\"}"));

        assertThat(response).contains("TYPE_MISMATCH");
        assertThat(bean.flag).isTrue();
        assertThat(bean.token).isEqualTo("new-secret");
        await().untilAsserted(() ->
                assertThat(Files.readString(file)).contains("\"flag\" : true"));
        assertThat(Files.readString(file))
                .startsWith("{").contains("\"limit\" : 1", "\"token\" : \"old\"")
                .doesNotContain("new-secret", "not-a-number");
    }

    private void bind(String name, boolean sensitive, String declaredSource, Path file) throws Exception {
        LocalSettings bean = new LocalSettings();
        Field field = LocalSettings.class.getDeclaredField(name);
        field.setAccessible(true);
        registry.register(name, new FieldBinding(bean, "LocalSettings", name, field,
                new AtomicReference<>(field.get(bean)), field.getType(), name, declaredSource, sensitive, "", "file:" + file));
    }

    @ParameterizedTest(name = "sensitive field first: {0}, through a link: {1}, in the same file: {2}")
    @CsvSource({"true,false,true", "false,false,true", "true,true,true", "false,true,true",
            "true,false,false", "false,false,false"})
    @DisplayName("a value is not saved when a field the platform may not change marks it sensitive in that file")
    void sensitiveLocalBinding(boolean sensitiveFirst, boolean link, boolean sameFile, @TempDir Path dir) throws Exception {
        Path file = Files.writeString(dir.resolve("a.yml"), "keep: 1\n");
        Path path = link ? Files.createSymbolicLink(dir.resolve("link.yml"), file) : file;
        Path careful = sameFile ? file : Files.writeString(dir.resolve("b.yml"), "keep: 1\n");
        if (sensitiveFirst) bind("token", true, "file://" + careful, careful);
        bind("token", false, "platform://marz", path);
        if (!sensitiveFirst) bind("token", true, "file://" + careful, careful);
        bind("flag", false, "platform://marz", path);
        ConfigUpdateHandler persisting = new ConfigUpdateHandler(registry, agent, API_KEY, "i", false, true);

        assertThat(persisting.onMessage(sync("{\"token\":\"new-secret\",\"flag\":\"true\"}"))).doesNotContain("NACK");

        // Both values go into one write, so the file is final once it has the other one.
        await().untilAsserted(() -> assertThat(Files.readString(file)).contains("flag: true"));
        if (sameFile) {
            assertThat(file).hasContent("keep: 1\nflag: true");
        } else {
            assertThat(Files.readString(file)).contains("token: new-secret");
            assertThat(careful).hasContent("keep: 1");
        }
    }

    /** Send a secret and an ordinary value. Both go into one write, so the file is final once it has the other one. */
    private void assertTokenIsNotSaved(Path file) throws Exception {
        ConfigUpdateHandler persisting = new ConfigUpdateHandler(registry, agent, API_KEY, "i", false, true);

        assertThat(persisting.onMessage(sync("{\"token\":\"synthetic-secret\",\"flag\":\"true\"}"))).doesNotContain("NACK");

        await().untilAsserted(() -> assertThat(Files.readString(file)).contains("flag: true"));
        assertThat(file).hasContent("keep: 1\nflag: true");
    }

    @ParameterizedTest(name = "sensitive field first: {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("a value is not saved after the bean that marks it sensitive is removed")
    void sensitiveBeanRemoved(boolean sensitiveFirst, @TempDir Path dir) throws Exception {
        Path file = Files.writeString(dir.resolve("a.yml"), "keep: 1\n");
        if (sensitiveFirst) bind("token", true, "platform://marz", file);
        bind("token", false, "platform://marz", file);
        if (!sensitiveFirst) bind("token", true, "platform://marz", file);
        bind("flag", false, "platform://marz", file);
        registry.getBindings("token").stream().filter(FieldBinding::sensitive).toList()
                .forEach(b -> registry.unregister(b.bean()));

        assertTokenIsNotSaved(file);
    }

    @ParameterizedTest(name = "through a link: {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("a value is not saved when the beans of the setting are replaced while it is applied")
    void sensitiveBeanReplacedDuringUpdate(boolean link, @TempDir Path dir) throws Exception {
        Path file = Files.writeString(dir.resolve("a.yml"), "keep: 1\n");
        Path careful = link ? Files.createSymbolicLink(dir.resolve("link.yml"), file) : file;
        AtomicBoolean replaced = new AtomicBoolean();
        registry = new MarzRegistry(event -> {
            if (!replaced.compareAndSet(false, true)) return;
            List.copyOf(registry.getBindings("token")).forEach(b -> registry.unregister(b.bean()));
            assertThatCode(() -> bind("token", false, "platform://marz", file)).doesNotThrowAnyException();
        }, new TypeCoercer());
        bind("token", false, "platform://marz", file);
        bind("token", true, "file://" + careful, careful);
        bind("flag", false, "platform://marz", file);

        assertTokenIsNotSaved(file);
        assertThat(replaced).isTrue();
        assertThat(registry.getBindings("token")).hasSize(1);
    }

    @Test
    @DisplayName("write-back is off by default: the file is not touched")
    void noPersistenceByDefault(@TempDir Path dir) throws Exception {
        Path file = Files.writeString(dir.resolve("a.yml"), "limit: 1\n");
        LocalSettings bean = bindLocal(file);

        new ConfigUpdateHandler(registry, agent, API_KEY, "i", true, false).onMessage(sync("{\"limit\":\"5\"}"));

        assertThat(bean.limit).isEqualTo(5);
        Thread.sleep(200); // a write would happen on another thread
        assertThat(file).hasContent("limit: 1");
    }

    @Test
    @DisplayName("a field write that fails is answered with a NACK")
    void failedWriteIsNacked() throws Exception {
        Field field = TestFields.class.getDeclaredField("testField");
        registry.register("k", new FieldBinding(new Object(), "WrongBean", "testField", field,
                new AtomicReference<>(1), int.class, "k", "platform://marz", false));

        assertThat(handler.onMessage(sync("{\"k\":\"2\"}"))).contains("WRITE_FAILED").doesNotContain("CONFIG_ACK");
        assertThat(registry.getStateSnapshot().get("k").value()).isEqualTo(1);
    }

    // ═══════════════════════════════════════════════════════════════════
    // JSON HELPERS
    // ═══════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("extractJsonString: finds string values")
    void extractString() {
        String json = "{\"type\":\"CONFIG_UPDATE\",\"key\":\"feature.x\"}";
        assertThat(ConfigUpdateHandler.extractJsonString(json, "type")).isEqualTo("CONFIG_UPDATE");
        assertThat(ConfigUpdateHandler.extractJsonString(json, "key")).isEqualTo("feature.x");
    }

    @Test
    @DisplayName("extractJsonString: returns null for missing key")
    void extractStringMissing() {
        assertThat(ConfigUpdateHandler.extractJsonString("{\"a\":\"b\"}", "missing")).isNull();
    }

    @Test
    @DisplayName("extractJsonBlock: finds nested object")
    void extractBlock() {
        String json = "{\"type\":\"SYNC\",\"changes\":{\"a\":\"1\",\"b\":\"2\"}}";
        String block = ConfigUpdateHandler.extractJsonBlock(json, "changes");
        assertThat(block).isEqualTo("{\"a\":\"1\",\"b\":\"2\"}");
    }

    @Test
    @DisplayName("parseSimpleJsonMap: parses flat map")
    void parseMap() {
        Map<String, String> result = ConfigUpdateHandler.parseSimpleJsonMap("{\"a\":\"1\",\"b\":\"hello\"}");
        assertThat(result).containsEntry("a", "1");
        assertThat(result).containsEntry("b", "hello");
    }

    // ═══════════════════════════════════════════════════════════════════
    // HELPERS
    // ═══════════════════════════════════════════════════════════════════

    private TestFields registerBinding(String key, Object value, Class<?> type) throws Exception {
        TestFields fields = new TestFields();
        fields.testField = value;
        Field field = TestFields.class.getDeclaredField("testField");
        field.setAccessible(true); // as the BeanPostProcessor does
        FieldBinding binding = new FieldBinding(
                fields, "TestBean", "testField", field,
                new AtomicReference<>(value), type, key,
                "platform://marz", false
        );
        registry.register(key, binding);
        return fields;
    }

    private static String computeHmac(String payload, String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] hash = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : hash) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    static class TestFields {
        volatile Object testField;
    }
}
