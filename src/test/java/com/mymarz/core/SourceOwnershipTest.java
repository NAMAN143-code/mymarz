package com.mymarz.core;

import com.mymarz.annotation.Marz;
import com.mymarz.source.ConfigFormatParser;
import com.mymarz.source.FileConfigSource;
import com.mymarz.type.TypeCoercer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** A setting is owned by its source and its key; a source never changes another source's setting. */
@ExtendWith(OutputCaptureExtension.class)
class SourceOwnershipTest {

    static class Holder {
        volatile int limit;
    }

    private final List<MarzEvent> events = new CopyOnWriteArrayList<>();
    private MarzRegistry registry;

    @BeforeEach
    void setUp() {
        registry = new MarzRegistry(e -> events.add((MarzEvent) e), new TypeCoercer());
    }

    private Holder bind(int value, String declared, String resolved, boolean sensitive) throws Exception {
        Holder holder = new Holder();
        holder.limit = value;
        Field f = Holder.class.getDeclaredField("limit");
        registry.register("limit", new FieldBinding(holder, "Holder", "limit", f,
                new AtomicReference<>(value), int.class, "limit", declared, sensitive, "1", resolved));
        return holder;
    }

    private Holder bind(int value, String source) throws Exception {
        return bind(value, source, source, false);
    }

    @Test
    @DisplayName("a change in one file leaves the same key from another file alone")
    void sameKeyInTwoFiles() throws Exception {
        Holder a = bind(10, "file:///etc/a.yml");
        Holder b = bind(20, "file:///etc/b.yml");

        registry.onSourceChange("file:///etc/a.yml", Map.of("limit", "11"));

        assertThat(a.limit).isEqualTo(11);
        assertThat(b.limit).isEqualTo(20);
        assertThat(events).singleElement().satisfies(e -> assertThat(e.getSource()).isSameAs(a));
    }

    @Test
    @DisplayName("removing a key from one file does not reset the other file's field")
    void removalIsScoped() throws Exception {
        Holder a = bind(10, "file:///etc/a.yml");
        Holder b = bind(20, "file:///etc/b.yml");
        Map<String, String> removed = new HashMap<>();
        removed.put("limit", null);

        registry.onSourceChange("file:///etc/a.yml", removed);

        assertThat(a.limit).isEqualTo(1);
        assertThat(b.limit).isEqualTo(20);
    }

    @Test
    @DisplayName("snapshots keep both settings, and the by-key view leaves out the ambiguous key")
    void snapshotsBySetting() throws Exception {
        bind(10, "file:///etc/a.yml");
        bind(20, "file:///etc/b.yml");

        assertThat(registry.getSettingSnapshots())
                .hasSize(2)
                .extractingByKey(new MarzRegistry.SettingId("file:/etc/b.yml", "limit"))
                .extracting(MarzRegistry.FieldStateSnapshot::value).isEqualTo(20);
        assertThat(registry.getStateSnapshot()).isEmpty();
    }

    @Test
    @DisplayName("destroying a bean keeps the index of a sibling from another source")
    void unregisterIsScoped() throws Exception {
        Holder a = bind(10, "file:///etc/a.yml");
        bind(20, "file:///etc/b.yml");

        registry.unregister(a);

        assertThat(registry.getKeysForSource("file:///etc/a.yml")).isEmpty();
        assertThat(registry.getKeysForSource("file:///etc/b.yml")).containsExactly("limit");
    }

    @Test
    @DisplayName("one sensitive field makes the setting sensitive for every field that reads it")
    void sensitivityIsShared() throws Exception {
        bind(10, "file:///etc/a.yml");
        bind(10, "file:///etc/a.yml", "file:///etc/a.yml", true);

        registry.onSourceChange("file:///etc/a.yml", Map.of("limit", "77"));

        assertThat(events).hasSize(2).allMatch(MarzEvent::isSensitive);
        assertThat(registry.getStateSnapshot().get("limit").sensitive()).isTrue();
    }

    @ParameterizedTest(name = "sensitive field first: {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("registration never logs an initial value, whichever field of a shared setting comes first")
    void registrationLogsNoValue(boolean sensitiveFirst, CapturedOutput output) throws Exception {
        String source = "file:///etc/a.yml";
        bind(73519001, source, source, sensitiveFirst);
        bind(73519001, source, source, !sensitiveFirst);

        assertThat(output.getAll().split("Registered @Marz field: Holder.limit key='limit'", -1)).hasSize(3);
        assertThat(output.getAll()).doesNotContain("73519001");
        assertThat(registry.getStateSnapshot().get("limit").sensitive()).isTrue();
    }

    @Test
    @DisplayName("different spellings of one source have one identity")
    void aliases() {
        String absolute = Path.of("config/a.yml").toAbsolutePath().toString();
        assertThat(SourceIds.canonical("file://config/a.yml"))
                .isEqualTo(SourceIds.canonical("file://" + absolute))
                .isEqualTo(SourceIds.canonical("file:config/../config/a.yml"));
        assertThat(SourceIds.canonical("classpath:/a.yml")).isEqualTo(SourceIds.canonical("classpath:a.yml"));
        assertThat(SourceIds.canonical("HTTPS://Me:Pw@Host/Path?Q=1")).isEqualTo("https://Me:Pw@host/Path?Q=1");
        assertThat(SourceIds.canonical("file:///a.yml")).isNotEqualTo(SourceIds.canonical("file:///b.yml"));
    }

    // ── Platform ────────────────────────────────────────────────────

    @Test
    @DisplayName("the platform cannot change a file-bound field unless that is authorized")
    void platformNeedsAuthorizationForLocalSources() throws Exception {
        Holder local = bind(10, "file:///etc/a.yml");

        registry.onSourceChange("platform://marz", Map.of("limit", "99"));
        registry.onPlatformChange(Map.of("limit", "99"), false);
        assertThat(local.limit).isEqualTo(10);

        registry.onPlatformChange(Map.of("limit", "99"), true);
        assertThat(local.limit).isEqualTo(99);
    }

    // ── Through the resolver and post-processor ─────────────────────

    static class DefaultSourceBean {
        @Marz(key = "limit")
        volatile int limit = 5;
    }

    @Test
    @DisplayName("a platform field served by the default source follows both that file and the platform")
    void defaultSourceOwnsPlatformFields(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("default.yml");
        Files.writeString(file, "limit: 7\n");
        ConfigSourceResolver resolver = new ConfigSourceResolver(new ConfigFormatParser(), registry,
                new SourceStrategyResolver(), "file://" + file, 60_000);
        DefaultSourceBean bean = new DefaultSourceBean();
        new MarzBeanPostProcessor(registry, new TypeCoercer(), resolver, null)
                .postProcessAfterInitialization(bean, "bean");
        assertThat(bean.limit).isEqualTo(7);

        registry.onSourceChange(resolver.resolve("file://" + file).sourceId(), Map.of("limit", "8"));
        assertThat(bean.limit).isEqualTo(8);
        registry.onPlatformChange(Map.of("limit", "9"), false);
        assertThat(bean.limit).isEqualTo(9);
    }

    @Test
    @DisplayName("two spellings of one file share a single source")
    void resolverSharesAliases(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("a.yml"), "limit: 1\n");
        ConfigSourceResolver resolver = new ConfigSourceResolver(new ConfigFormatParser(), registry,
                new SourceStrategyResolver(), null, 60_000);

        ConfigSource first = resolver.resolve("file://" + dir + "/a.yml");
        ConfigSource second = resolver.resolve("file:" + dir + "/./a.yml");

        assertThat(second).isSameAs(first).isInstanceOf(FileConfigSource.class);
        assertThat(resolver.getAllSources()).hasSize(1);
    }
}
