package com.mymarz.core;

import com.mymarz.source.ConfigFileWriter;
import com.mymarz.source.ConfigFormatParser;
import com.mymarz.source.FileConfigSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.stream.Collectors;

/**
 * Self-registration: writes missing {@code @Marz} keys to their config files at startup.
 *
 * <p><strong>Off by default.</strong> Config files are inputs, so MARZ does not change them
 * unless the application sets {@code marz.write-back-enabled=true}.</p>
 *
 * <p>When {@link MarzBeanPostProcessor} finds a field whose key does not exist
 * in the config source (resolved via {@code defaultValue} instead), that key is
 * recorded as "missing." After all beans are post-processed, this component
 * groups missing keys by source URI and adds them to the config files. Defaults of
 * sensitive settings are never recorded.</p>
 *
 * @since 1.0.0
 */
public class SelfRegistrar {

    private static final Logger log = LoggerFactory.getLogger(SelfRegistrar.class);

    private final Queue<MissingKey> missingKeys = new ConcurrentLinkedQueue<>();
    private final ConfigFileWriter writer = new ConfigFileWriter();
    private final boolean writeBackEnabled;

    /** Create a registrar that never changes a config file. */
    public SelfRegistrar() {
        this(false);
    }

    /** @param writeBackEnabled whether the application has allowed MARZ to change its config files */
    public SelfRegistrar(boolean writeBackEnabled) {
        this.writeBackEnabled = writeBackEnabled;
    }

    /**
     * Record a key that was not found in the config source.
     */
    public void recordMissing(String key, String defaultValue, String sourceUri) {
        missingKeys.add(new MissingKey(key, defaultValue, sourceUri));
    }

    /**
     * Write all missing keys to their respective config files, if write-back is enabled.
     * Called by SmartLifecycle after BPP scanning completes.
     */
    public void writeAll() {
        if (missingKeys.isEmpty()) {
            log.debug("Self-registration: all @Marz keys present in config files.");
            return;
        }

        if (!writeBackEnabled) {
            log.info("{} @Marz key(s) are missing from their source and use the declared default: {}",
                    missingKeys.size(), missingKeys.stream().map(MissingKey::key).distinct().toList());
            return;
        }

        // Group by source, so that two spellings of one file are written together
        Map<String, List<MissingKey>> bySource = missingKeys.stream()
                .collect(Collectors.groupingBy(mk -> SourceIds.canonical(mk.sourceUri())));

        for (var entry : bySource.entrySet()) {
            String sourceUri = entry.getKey();
            List<MissingKey> keys = entry.getValue();

            try {
                writeToSource(sourceUri, keys);
            } catch (Exception e) {
                log.warn("Self-registration: failed to write {} missing key(s) to '{}': {}",
                        keys.size(), Redaction.uri(sourceUri), e.getMessage());
            }
        }
    }

    private void writeToSource(String sourceUri, List<MissingKey> keys) throws IOException {
        String scheme = extractScheme(sourceUri);

        switch (scheme) {
            case "file" -> writeToFile(sourceUri, keys);
            case "classpath" -> {
                if (isClasspathInJar(sourceUri)) {
                    log.info("Self-registration: skipping classpath source '{}' (inside JAR, read-only)", sourceUri);
                } else {
                    writeToFile(sourceUri, keys);
                }
            }
            case "http", "https" -> log.debug("Self-registration: skipping HTTP source '{}' (not a file)", Redaction.uri(sourceUri));
            case "platform" -> log.debug("Self-registration: skipping platform source '{}'", sourceUri);
            default -> log.debug("Self-registration: skipping unsupported source '{}'", sourceUri);
        }
    }

    private void writeToFile(String sourceUri, List<MissingKey> keys) throws IOException {
        Path filePath = resolveFilePath(sourceUri);

        // Check if writable
        if (Files.exists(filePath) && !Files.isWritable(filePath)) {
            log.warn("Self-registration: config file '{}' is read-only. Skipping {} missing key(s).",
                    filePath, keys.size());
            return;
        }

        Map<String, String> existing = Files.exists(filePath)
                ? new ConfigFormatParser().parseStrict(Files.readString(filePath), filePath.toString())
                : Map.of();
        Map<String, String> missing = new LinkedHashMap<>();
        for (MissingKey mk : keys) {
            if (!existing.containsKey(mk.key())) missing.putIfAbsent(mk.key(), mk.defaultValue());
        }
        int added = writer.write(filePath, missing);
        if (added > 0) {
            log.info("Self-registration: wrote {} missing key(s) to '{}'", added, filePath);
        }
    }

    private boolean isClasspathInJar(String sourceUri) {
        String resourcePath = sourceUri.replace("classpath:", "").replaceAll("^/+", "");
        var url = Thread.currentThread().getContextClassLoader().getResource(resourcePath);
        return url != null && !"file".equals(url.getProtocol());
    }

    private Path resolveFilePath(String uri) {
        // For classpath, resolve via ClassLoader
        if (uri.startsWith("classpath:")) {
            String resourcePath = uri.substring("classpath:".length());
            var url = Thread.currentThread().getContextClassLoader()
                    .getResource(resourcePath.replaceAll("^/+", ""));
            if (url != null && "file".equals(url.getProtocol())) {
                try { return Path.of(url.toURI()); }
                catch (Exception e) { /* fall through */ }
            }
            return Path.of(resourcePath);
        }
        // file:// URIs — delegate to the canonical resolver so that file:/// keeps
        // its leading slash (otherwise absolute paths would become relative).
        return FileConfigSource.resolveFilePath(uri);
    }

    private String extractScheme(String uri) {
        if (uri == null || uri.isEmpty()) return "";
        int colon = uri.indexOf(':');
        return colon <= 0 ? "" : uri.substring(0, colon).toLowerCase();
    }

    /**
     * Record of a key that was missing from the config source.
     */
    record MissingKey(String key, String defaultValue, String sourceUri) {}
}
