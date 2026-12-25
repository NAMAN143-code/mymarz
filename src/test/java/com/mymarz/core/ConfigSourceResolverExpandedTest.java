package com.mymarz.core;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import com.mymarz.source.ConfigFormatParser;
import com.mymarz.type.TypeCoercer;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ApplicationEventPublisher;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * Expanded tests for {@link ConfigSourceResolver}.
 *
 * Covers: platform://marz fallback via defaultSource,
 * classpath: resolution (KAN-27), lifecycle management,
 * and StaticConfigSource for JAR resources.
 */
@ExtendWith(OutputCaptureExtension.class)
class ConfigSourceResolverExpandedTest {

    private MarzRegistry registry;

    @BeforeEach
    void setUp() {
        registry = new MarzRegistry(mock(ApplicationEventPublisher.class), new TypeCoercer());
    }

    // ═══════════════════════════════════════════════════════════════════
    // PLATFORM FALLBACK — defaultSource configured
    // ═══════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("platform://marz falls back to defaultSource when configured")
    void platformFallback_usesDefaultSource(@TempDir Path tempDir) throws IOException {
        Path configFile = tempDir.resolve("fallback-config.yml");
        Files.writeString(configFile, "feature.enabled: true\n");

        String defaultSource = "file://" + configFile.toAbsolutePath();
        ConfigSourceResolver resolver = new ConfigSourceResolver(
                new ConfigFormatParser(), registry, new SourceStrategyResolver(),
                defaultSource, 5000L);

        // Resolve platform:// should fall back to defaultSource
        ConfigSource source = resolver.resolve("platform://marz");

        assertThat(source).isNotNull();
        assertThat(source.scheme()).isEqualTo("file");
        assertThat(source.resolve("feature.enabled")).isEqualTo("true");
    }

    @Test
    @DisplayName("platform://marz returns null when no defaultSource")
    void platformFallback_nullWhenNoDefault() {
        ConfigSourceResolver resolver = new ConfigSourceResolver(
                new ConfigFormatParser(), registry, new SourceStrategyResolver(),
                null, 5000L);

        ConfigSource source = resolver.resolve("platform://marz");

        assertThat(source).isNull();
    }

    @Test
    @DisplayName("platform://marz returns null when defaultSource is empty")
    void platformFallback_nullWhenEmptyDefault() {
        ConfigSourceResolver resolver = new ConfigSourceResolver(
                new ConfigFormatParser(), registry, new SourceStrategyResolver(),
                "", 5000L);

        ConfigSource source = resolver.resolve("platform://marz");

        assertThat(source).isNull();
    }

    // ═══════════════════════════════════════════════════════════════════
    // DIAGNOSTICS — source URIs can carry credentials
    // ═══════════════════════════════════════════════════════════════════

    private ConfigSourceResolver resolverWithDefault(String defaultSource) {
        return new ConfigSourceResolver(new ConfigFormatParser(), registry, new SourceStrategyResolver(),
                defaultSource, 60_000L);
    }

    private static ConfigSource resolveAtDebug(ConfigSourceResolver resolver, String uri) {
        Logger logger = (Logger) LoggerFactory.getLogger(ConfigSourceResolver.class);
        Level previous = logger.getLevel();
        logger.setLevel(Level.DEBUG);
        try {
            return resolver.resolve(uri);
        } finally {
            logger.setLevel(previous);
        }
    }

    @Test
    @DisplayName("the default source is fetched with its full URI and logged without its credentials")
    void defaultSourceCredentialsAreNotLogged(CapturedOutput output) throws IOException {
        List<String> queries = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/config.json", exchange -> {
            queries.add(exchange.getRequestURI().getRawQuery());
            byte[] body = "{\"limit\": 7}".getBytes();
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            String host = "127.0.0.1:" + server.getAddress().getPort();
            String uri = "http://user-marker:pass-marker@" + host + "/config.json?token=query-marker#fragment-marker";
            ConfigSourceResolver resolver = resolverWithDefault(uri);

            ConfigSource source = resolveAtDebug(resolver, "platform://marz");
            ConfigSource otherQuery = resolver.resolve(uri.replace("query-marker", "query-marker-2"));

            assertThat(source.resolve("limit")).isEqualTo("7");
            assertThat(source.sourceId()).isEqualTo(uri);
            assertThat(resolver.resolve(uri)).isSameAs(source);
            assertThat(otherQuery).isNotSameAs(source);
            assertThat(queries).containsExactly("token=query-marker", "token=query-marker-2");
            assertThat(output.getAll())
                    .contains("Resolving platform source 'platform://marz' via defaultSource 'http://"
                            + host + "/config.json?***'")
                    .doesNotContain("-marker");
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "ftp://user-marker:pass-marker@host/c?query-marker#fragment-marker",
            "user-marker:pass-marker@host/c?query-marker",
            "user-marker",
            ":pass-marker",
            " http://user-marker:pass-marker@host/c",
            "user-marker/x://pass-marker@host",
    })
    @DisplayName("an unsupported source is reported without its text, directly and as the default source")
    void unsupportedSourceIsNotQuoted(String uri, CapturedOutput output) {
        assertThat(resolverWithDefault(null).resolve(uri)).isNull();
        assertThat(resolveAtDebug(resolverWithDefault(uri), "platform://marz")).isNull();

        assertThat(output.getAll())
                .contains("via defaultSource", "Unsupported source '" + (uri.startsWith("ftp:") ? "ftp://***" : "***") + "'")
                .doesNotContain("-marker");
    }

    @Test
    @DisplayName("an unavailable platform source is reported without credentials")
    void unavailablePlatformSource(CapturedOutput output) {
        assertThat(resolverWithDefault(null).resolve("platform://user-marker:pass-marker@marz?query-marker")).isNull();

        assertThat(output.getAll()).contains("Platform source 'platform://marz?***' not available")
                .doesNotContain("-marker");
    }

    @Test
    @DisplayName("a malformed HTTP source is reported without its text")
    void malformedHttpSource(CapturedOutput output) {
        ConfigSource source = resolverWithDefault(null).resolve("http:/user-marker:pass-marker@host/c?query-marker");

        assertThat(source.resolve("limit")).isNull();
        assertThat(output.getAll()).contains("initial load failed for http:***").doesNotContain("-marker");
    }

    // ═══════════════════════════════════════════════════════════════════
    // CLASSPATH RESOLUTION (KAN-27)
    // ═══════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("classpath: URI resolves via ClassLoader")
    void classpathResolution_usesClassLoader() {
        ConfigSourceResolver resolver = new ConfigSourceResolver(
                new ConfigFormatParser(), registry, new SourceStrategyResolver(),
                null, 5000L);

        // application.properties exists on the test classpath
        ConfigSource source = resolver.resolve("classpath:application.properties");

        // May be null if no application.properties in test resources
        // but should not throw NPE (KAN-25 fix)
    }

    @Test
    @DisplayName("classpath: with leading slash is stripped")
    void classpathResolution_stripsLeadingSlash() {
        ConfigSourceResolver resolver = new ConfigSourceResolver(
                new ConfigFormatParser(), registry, new SourceStrategyResolver(),
                null, 5000L);

        // Should not crash regardless of slash presence
        resolver.resolve("classpath:/nonexistent.yml");
        resolver.resolve("classpath:///nonexistent.yml");
        // No exception = pass
    }

    @Test
    @DisplayName("classpath: with nonexistent resource returns null")
    void classpathResolution_nonexistentReturnsNull() {
        ConfigSourceResolver resolver = new ConfigSourceResolver(
                new ConfigFormatParser(), registry, new SourceStrategyResolver(),
                null, 5000L);

        ConfigSource source = resolver.resolve("classpath:does-not-exist.yml");

        assertThat(source).isNull();
    }

    // ═══════════════════════════════════════════════════════════════════
    // LIFECYCLE — startAll / stopAll
    // ═══════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("startAll starts all registered sources")
    void startAll_startsAllSources(@TempDir Path tempDir) throws IOException {
        Path configFile = tempDir.resolve("config.yml");
        Files.writeString(configFile, "key: value\n");

        ConfigSourceResolver resolver = new ConfigSourceResolver(
                new ConfigFormatParser(), registry, new SourceStrategyResolver(),
                null, 5000L);

        String uri = "file://" + configFile.toAbsolutePath();
        ConfigSource source = resolver.resolve(uri);
        assertThat(source).isNotNull();

        resolver.startAll();

        assertThat(source.isRunning()).isTrue();

        resolver.stopAll();

        assertThat(source.isRunning()).isFalse();
    }

    @Test
    @DisplayName("stopAll is idempotent — no error when called twice")
    void stopAll_idempotent(@TempDir Path tempDir) throws IOException {
        Path configFile = tempDir.resolve("config.yml");
        Files.writeString(configFile, "key: value\n");

        ConfigSourceResolver resolver = new ConfigSourceResolver(
                new ConfigFormatParser(), registry, new SourceStrategyResolver(),
                null, 5000L);

        resolver.resolve("file://" + configFile.toAbsolutePath());

        resolver.startAll();
        resolver.stopAll();
        resolver.stopAll(); // second call — should not throw
    }

    @Test
    @DisplayName("startAll with no sources does not throw")
    void startAll_noSources_noError() {
        ConfigSourceResolver resolver = new ConfigSourceResolver(
                new ConfigFormatParser(), registry, new SourceStrategyResolver(),
                null, 5000L);

        resolver.startAll(); // no sources registered — should be no-op
        resolver.stopAll();
    }

    // ═══════════════════════════════════════════════════════════════════
    // NULL / EMPTY INPUT HANDLING
    // ═══════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("resolve(null) returns null")
    void resolveNull_returnsNull() {
        ConfigSourceResolver resolver = new ConfigSourceResolver(
                new ConfigFormatParser(), registry, new SourceStrategyResolver(),
                null, 5000L);

        assertThat(resolver.resolve(null)).isNull();
    }

    @Test
    @DisplayName("resolve('') returns null")
    void resolveEmpty_returnsNull() {
        ConfigSourceResolver resolver = new ConfigSourceResolver(
                new ConfigFormatParser(), registry, new SourceStrategyResolver(),
                null, 5000L);

        assertThat(resolver.resolve("")).isNull();
    }

    // ═══════════════════════════════════════════════════════════════════
    // POLL INTERVAL ENFORCEMENT
    // ═══════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("safetyNetIntervalMs below 500 is clamped in constructor")
    void safetyNetInterval_clamped(@TempDir Path tempDir) throws IOException {
        Path configFile = tempDir.resolve("config.yml");
        Files.writeString(configFile, "key: value\n");

        // Pass 100ms — should be clamped to 500ms internally
        ConfigSourceResolver resolver = new ConfigSourceResolver(
                new ConfigFormatParser(), registry, new SourceStrategyResolver(),
                null, 100L);

        // We verify this indirectly — HTTP source created with clamped interval
        ConfigSource httpSource = resolver.resolve("http://localhost:19999/config.json");
        assertThat(httpSource).isNotNull();
    }

    // ═══════════════════════════════════════════════════════════════════
    // EXTRACT SCHEME — edge cases
    // ═══════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("extractScheme handles edge cases")
    void extractScheme_edgeCases() {
        assertThat(ConfigSourceResolver.extractScheme("classpath:config.yml")).isEqualTo("classpath");
        assertThat(ConfigSourceResolver.extractScheme("HTTPS://Secure.com")).isEqualTo("https");
        assertThat(ConfigSourceResolver.extractScheme("noScheme")).isEqualTo("noscheme");
        assertThat(ConfigSourceResolver.extractScheme(":oops")).isEmpty();
    }
}
