package com.mymarz.core;

import com.mymarz.source.ConfigFormatParser;
import com.mymarz.source.ConfigParseException;
import com.mymarz.source.FileConfigSource;
import com.mymarz.source.HttpConfigSource;
import com.mymarz.source.HttpSourceOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collection;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Resolves source URI strings into {@link ConfigSource} instances.
 * Manages lifecycle (start/stop) for all created sources.
 *
 * @since 1.0.0
 */
public class ConfigSourceResolver {

    private static final Logger log = LoggerFactory.getLogger(ConfigSourceResolver.class);

    private static final Pattern SCHEME = Pattern.compile("[A-Za-z][A-Za-z0-9+.-]*://");

    private final ConfigFormatParser parser;
    private final MarzRegistry registry;
    private final SourceStrategyResolver strategyResolver;
    private final String defaultSource;
    private final long safetyNetIntervalMs;
    private final HttpSourceOptions httpOptions;

    /** Sources by identity, so that two spellings of one file share a watcher. */
    private final Map<String, ConfigSource> sources = new ConcurrentHashMap<>();

    /** Create a resolver whose HTTP sources use {@link HttpSourceOptions#DEFAULTS}. */
    public ConfigSourceResolver(ConfigFormatParser parser, MarzRegistry registry,
                                 SourceStrategyResolver strategyResolver,
                                 String defaultSource, long safetyNetIntervalMs) {
        this(parser, registry, strategyResolver, defaultSource, safetyNetIntervalMs, HttpSourceOptions.DEFAULTS);
    }

    /**
     * @param defaultSource       the source of fields that name none, or null
     * @param safetyNetIntervalMs how often HTTP sources are polled
     * @param httpOptions         limits for HTTP sources
     * @since 0.1.3
     */
    public ConfigSourceResolver(ConfigFormatParser parser, MarzRegistry registry,
                                 SourceStrategyResolver strategyResolver,
                                 String defaultSource, long safetyNetIntervalMs, HttpSourceOptions httpOptions) {
        this.parser = parser;
        this.registry = registry;
        this.strategyResolver = strategyResolver;
        this.defaultSource = defaultSource;
        this.safetyNetIntervalMs = Math.max(500L, safetyNetIntervalMs);
        this.httpOptions = httpOptions;
    }

    /**
     * Resolve or create a ConfigSource for the given URI.
     * If the URI is {@code platform://marz} and a defaultSource is configured,
     * the defaultSource is used instead.
     *
     * @throws com.mymarz.source.InsecureSourceException if it is an HTTP source that the options do not permit
     */
    public ConfigSource resolve(String sourceUri) {
        if (sourceUri == null || sourceUri.isEmpty()) return null;

        // Platform fallback: use defaultSource if configured
        if ("platform".equals(extractScheme(sourceUri)) && defaultSource != null && !defaultSource.isEmpty()) {
            log.debug("Resolving platform source '{}' via defaultSource '{}'", display(sourceUri), display(defaultSource));
            return resolve(defaultSource);
        }

        String id = SourceIds.canonical(sourceUri);
        ConfigSource cached = sources.get(id);
        if (cached != null) return cached;
        ConfigSource created = createSource(sourceUri);
        if (created != null) sources.put(SourceIds.canonical(created.sourceId()), created);
        return created;
    }

    /** Start all created sources. Called by SmartLifecycle after BPP completes. */
    public void startAll() {
        int started = 0;
        for (ConfigSource source : sources.values()) {
            try { source.start(); started++; }
            catch (Exception e) { log.error("Failed to start source '{}': {}", Redaction.uri(source.sourceId()), Redaction.cause(e)); }
        }
        log.info("Started {} config source(s)", started);
    }

    /** Stop all created sources. Called on context shutdown. */
    public void stopAll() {
        for (ConfigSource source : sources.values()) {
            try { source.stop(); }
            catch (Exception e) { log.error("Failed to stop source '{}': {}", Redaction.uri(source.sourceId()), Redaction.cause(e)); }
        }
    }

    /** @return the sources created so far (unmodifiable) */
    public Collection<ConfigSource> getAllSources() {
        return Collections.unmodifiableCollection(sources.values());
    }

    private ConfigSource createSource(String uri) {
        String scheme = extractScheme(uri);
        return switch (scheme) {
            case "file" -> createFileSource(uri);
            case "classpath" -> createClasspathSource(uri);
            case "http", "https" -> createHttpSource(uri);
            case "platform" -> {
                log.warn("Platform source '{}' not available — set marz.default-source or connect to MARZ Platform.", display(uri));
                yield null;
            }
            default -> {
                log.warn("Unsupported source '{}'. Use file, classpath, http, https or platform.", display(uri));
                yield null;
            }
        };
    }

    private ConfigSource createFileSource(String uri) {
        Path filePath = FileConfigSource.resolveFilePath(uri);
        SourceStrategyResolver.Strategy strategy = strategyResolver.resolveFileStrategy(filePath, false);
        return new FileConfigSource(uri, parser, registry, strategy);
    }

    /**
     * KAN-27: Resolve classpath: URIs via ClassLoader instead of filesystem Path.
     * Works in both exploded directories and JAR files (read-once for JARs).
     */
    private ConfigSource createClasspathSource(String uri) {
        String resourcePath = uri;
        if (resourcePath.startsWith("classpath:")) {
            resourcePath = resourcePath.substring("classpath:".length());
        }
        // Strip leading slashes for ClassLoader compatibility
        while (resourcePath.startsWith("/")) {
            resourcePath = resourcePath.substring(1);
        }

        URL resourceUrl = Thread.currentThread().getContextClassLoader().getResource(resourcePath);
        if (resourceUrl == null) {
            log.warn("Classpath resource not found: {} (resolved from '{}')", resourcePath, uri);
            return null;
        }

        if ("file".equals(resourceUrl.getProtocol())) {
            // Resource is on filesystem (exploded classdir) — use FileConfigSource with WatchService
            try {
                Path filePath = Paths.get(resourceUrl.toURI());
                String fileUri = "file://" + filePath.toAbsolutePath();
                log.debug("Classpath '{}' resolved to filesystem: {}", uri, fileUri);
                return resolve(fileUri);
            } catch (Exception e) {
                log.error("Failed to resolve classpath URI '{}' to filesystem: {}", uri, Redaction.cause(e));
                return null;
            }
        } else {
            // Resource is inside a JAR — read once, no watching possible
            log.info("Classpath resource '{}' is inside a JAR (protocol: {}). " +
                    "Initial values will load but changes require restart.", uri, resourceUrl.getProtocol());
            try (var is = resourceUrl.openStream()) {
                String content = new String(is.readAllBytes(), StandardCharsets.UTF_8);
                Map<String, String> parsed = parser.parseStrict(content, uri);
                return new StaticConfigSource(uri, parsed);
            } catch (ConfigParseException e) {
                log.error("Classpath resource '{}' was not accepted: {}", uri, e.getMessage());
                return null;
            } catch (Exception e) {
                log.error("Failed to read classpath resource '{}': {}", uri, Redaction.cause(e));
                return null;
            }
        }
    }

    private ConfigSource createHttpSource(String uri) {
        long httpPollSeconds = safetyNetIntervalMs / 1000;
        return new HttpConfigSource(uri, parser, registry, Math.max(1, httpPollSeconds), httpOptions);
    }

    /**
     * A source URI that is safe to log. The structure of an unsupported source is unknown and any
     * part of it may be a credential, so only a well-formed scheme is kept.
     */
    static String display(String uri) {
        return switch (extractScheme(uri)) {
            case "file", "classpath", "http", "https", "platform" -> Redaction.uri(uri);
            default -> {
                Matcher m = SCHEME.matcher(uri);
                yield (m.lookingAt() ? m.group() : "") + Redaction.MASK;
            }
        };
    }

    static String extractScheme(String uri) {
        if (uri == null || uri.isEmpty()) return "";
        int colonIndex = uri.indexOf(':');
        if (colonIndex < 0) return uri.toLowerCase();   // no colon — whole string is the scheme
        if (colonIndex == 0) return "";                 // leading colon — no scheme prefix
        return uri.substring(0, colonIndex).toLowerCase();
    }

    /**
     * Read-only config source for JAR-internal classpath resources.
     * Loads once at creation — no change detection (can't watch inside JARs).
     */
    private static class StaticConfigSource implements ConfigSource {
        private final String uri;
        private final Map<String, String> values;

        StaticConfigSource(String uri, Map<String, String> values) {
            this.uri = uri;
            this.values = Map.copyOf(values);
        }

        @Override public String resolve(String key) { return values.get(key); }
        @Override public boolean isAvailable() { return true; }
        @Override public String sourceId() { return uri; }
        @Override public String scheme() { return "classpath"; }
    }
}
