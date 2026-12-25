package com.mymarz.core;

import com.mymarz.source.ConfigFileWriter;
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
 * in the config source, and has applied the {@code defaultValue} instead, that key is
 * recorded as "missing." After all beans are post-processed, this component
 * groups missing keys by file and adds them to the config files. A setting is left out
 * when any field bound to it is sensitive, or when its fields have different defaults.</p>
 *
 * @since 1.0.0
 */
public class SelfRegistrar {

    private static final Logger log = LoggerFactory.getLogger(SelfRegistrar.class);

    private final Queue<MissingKey> missingKeys = new ConcurrentLinkedQueue<>();
    private final ConfigFileWriter writer = new ConfigFileWriter();
    private final boolean writeBackEnabled;
    /** Bindings to check for sensitive fields, or null when used without a {@link MarzBeanPostProcessor}. */
    private volatile MarzRegistry registry;

    /** Create a registrar that never changes a config file. */
    public SelfRegistrar() {
        this(false);
    }

    /** @param writeBackEnabled whether the application has allowed MARZ to change its config files */
    public SelfRegistrar(boolean writeBackEnabled) {
        this.writeBackEnabled = writeBackEnabled;
    }

    /** Let {@link #writeAll} see every binding, because a sensitive field may be registered last. */
    void useBindings(MarzRegistry registry) {
        this.registry = registry;
    }

    /**
     * Record a key that was not found in the config source.
     *
     * @param key          the config key
     * @param defaultValue the declared default, which has been converted and applied
     * @param sourceUri    the source that was read, after resolving the default source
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

        // Group by source, and then by file, because links can lead from two sources to one file
        Map<String, List<MissingKey>> bySource = missingKeys.stream().collect(Collectors.groupingBy(
                mk -> SourceIds.canonical(mk.sourceUri()), LinkedHashMap::new, Collectors.toList()));
        Map<Path, List<MissingKey>> byFile = new LinkedHashMap<>();
        bySource.forEach((sourceUri, keys) -> {
            try {
                if (!isFile(sourceUri)) return;
                Path file = resolveFilePath(sourceUri);
                Path known = byFile.keySet().stream().filter(p -> isSameFile(p, file)).findFirst().orElse(file);
                byFile.computeIfAbsent(known, p -> new ArrayList<>()).addAll(keys);
            } catch (Exception e) {
                log.warn("Self-registration: skipping {} missing key(s), cannot locate '{}': {}",
                        keys.size(), ConfigSourceResolver.display(sourceUri), Redaction.cause(e));
            }
        });

        byFile.forEach((file, keys) -> {
            try {
                writeToFile(file, keys);
            } catch (Exception e) {
                log.warn("Self-registration: failed to write {} missing key(s) to '{}': {}",
                        keys.size(), file, e.getMessage());
            }
        });
    }

    /** @return whether the source is a file that may be updated; the reason is logged when it is not */
    private boolean isFile(String sourceUri) {
        switch (extractScheme(sourceUri)) {
            case "file" -> { return true; }
            case "classpath" -> {
                if (isClasspathFile(sourceUri)) return true;
                log.info("Self-registration: skipping classpath source '{}' (inside a JAR or not found)", sourceUri);
            }
            case "http", "https" -> log.debug("Self-registration: skipping HTTP source '{}' (not a file)", Redaction.uri(sourceUri));
            case "platform" -> log.debug("Self-registration: skipping platform source '{}'", ConfigSourceResolver.display(sourceUri));
            default -> log.debug("Self-registration: skipping unsupported source '{}'", ConfigSourceResolver.display(sourceUri));
        }
        return false;
    }

    private void writeToFile(Path filePath, List<MissingKey> keys) throws IOException {
        // Check if writable
        if (Files.exists(filePath) && !Files.isWritable(filePath)) {
            log.warn("Self-registration: config file '{}' is read-only. Skipping {} missing key(s).",
                    filePath, keys.size());
            return;
        }

        Map<String, String> defaults = new LinkedHashMap<>();
        Set<String> conflicts = new TreeSet<>();
        for (MissingKey mk : keys) {
            if (isSensitive(mk.key(), filePath)) continue;
            String other = defaults.putIfAbsent(mk.key(), mk.defaultValue());
            if (other != null && !other.equals(mk.defaultValue())) conflicts.add(mk.key());
        }
        if (!conflicts.isEmpty()) {
            // Saving one of them would change the other fields at the next start.
            log.warn("Self-registration: fields bound to '{}' have different defaults for {}. "
                    + "These settings are not written.", filePath, conflicts);
            defaults.keySet().removeAll(conflicts);
        }
        if (defaults.isEmpty()) return;
        int added = writer.writeMissing(filePath, defaults);
        if (added > 0) {
            log.info("Self-registration: wrote {} missing key(s) to '{}'", added, filePath);
        }
    }

    /** @return whether any registered field reads this key from this file and is sensitive */
    private boolean isSensitive(String key, Path file) {
        MarzRegistry bindings = registry;
        return bindings != null && bindings.getBindings(key).stream()
                .anyMatch(b -> b.sensitive() && b.sourceId().startsWith("file:")
                        && isSameFile(FileConfigSource.resolveFilePath(b.sourceId()), file));
    }

    /** Unlike {@link SourceIds}, this follows links: the writer updates the file behind a link. */
    private static boolean isSameFile(Path a, Path b) {
        try {
            return Files.isSameFile(a, b);
        } catch (IOException e) {
            // At least one does not exist yet or is not accessible: compare where a write would go.
            return ConfigFileWriter.destination(a).equals(ConfigFileWriter.destination(b));
        }
    }

    private boolean isClasspathFile(String sourceUri) {
        String resourcePath = sourceUri.replace("classpath:", "").replaceAll("^/+", "");
        var url = Thread.currentThread().getContextClassLoader().getResource(resourcePath);
        return url != null && "file".equals(url.getProtocol());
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
