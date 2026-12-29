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
 * when any field bound to it is sensitive, or when its fields have different defaults. A default
 * is also left out once the field that declared it is gone, even if another field took its place.</p>
 *
 * @since 1.0.0
 */
public class SelfRegistrar {

    private static final Logger log = LoggerFactory.getLogger(SelfRegistrar.class);

    private final Queue<MissingKey> missingKeys = new ConcurrentLinkedQueue<>();
    private final ConfigFileWriter writer = new ConfigFileWriter();
    private final boolean writeBackEnabled;
    /** The registered fields, which can prevent a default from being saved, or null when used without a {@link MarzBeanPostProcessor}. */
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
        missingKeys.add(new MissingKey(key, defaultValue, sourceUri, null));
    }

    /**
     * Record the declared default of a registered field, for as long as that field stays registered.
     *
     * @param binding a field whose key was not found in its source, and which holds its default instead
     */
    void recordMissing(FieldBinding binding, MarzRegistry registry) {
        MarzRegistry.RegistrationState owner = registry.stateOf(binding);
        if (owner == null) return; // removed already
        missingKeys.add(new MissingKey(binding.key(), binding.defaultValue(), binding.sourceId(), owner));
    }

    /**
     * Write all missing keys to their respective config files, if write-back is enabled.
     * Called by SmartLifecycle after BPP scanning completes.
     */
    public void writeAll() {
        missingKeys.removeIf(MissingKey::isAbandoned);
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
                Path known = byFile.keySet().stream().filter(p -> WriteTargets.isSame(p, file)).findFirst().orElse(file);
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

        Set<String> conflicts = new TreeSet<>();
        int added;
        MarzRegistry bindings = registry;
        if (bindings == null) {
            added = writer.writeMissing(filePath, writableNow(filePath, keys, conflicts));
        } else {
            added = WriteTargets.save(bindings, keys.stream().map(MissingKey::key).collect(Collectors.toSet()),
                    () -> writableNow(filePath, keys, conflicts), values -> writer.prepareMissing(filePath, values));
        }
        if (added > 0) {
            log.info("Self-registration: wrote {} missing key(s) to '{}'", added, filePath);
        }
    }

    /** @param conflicts receives the keys that are left out because of different defaults; logged when first found */
    private Map<String, String> writableNow(Path filePath, List<MissingKey> keys, Set<String> conflicts) {
        Map<String, String> defaults = new LinkedHashMap<>();
        Set<String> found = new TreeSet<>();
        for (MissingKey mk : keys) {
            // The owner is checked last: all fields can be replaced after the check for sensitive ones.
            if (!isBound(mk) || isSensitive(mk.key(), filePath) || mk.isAbandoned()) continue;
            String other = defaults.putIfAbsent(mk.key(), mk.defaultValue());
            if (other != null && !other.equals(mk.defaultValue()) || isContradicted(mk, filePath)) found.add(mk.key());
        }
        defaults.keySet().removeAll(found);
        if (conflicts.addAll(found)) {
            // Saving one of them would change the other fields at the next start.
            log.warn("Self-registration: fields bound to '{}' have different defaults for {}. "
                    + "These settings are not written.", filePath, found);
        }
        return defaults;
    }

    /** A setting whose fields are all gone is not written: whether one of them was sensitive is no longer known. */
    private boolean isBound(MissingKey missing) {
        MarzRegistry bindings = registry;
        if (bindings == null) return true;
        String sourceId = SourceIds.canonical(missing.sourceUri());
        return bindings.getBindings(missing.key()).stream().anyMatch(b -> b.sourceId().equals(sourceId));
    }

    /**
     * Whether a registered field that reads the same setting declares another default. The declarations are
     * compared, not the recorded defaults: a field is registered before its missing default is recorded.
     * A default that could not be converted counts too, because its field would take the saved one instead.
     */
    private boolean isContradicted(MissingKey missing, Path file) {
        MarzRegistry bindings = registry;
        if (bindings == null) return false;
        return bindings.getBindings(missing.key()).stream()
                .filter(b -> b.defaultValue() != null && !b.defaultValue().isEmpty())
                .filter(b -> !b.defaultValue().equals(missing.defaultValue()))
                .anyMatch(b -> WriteTargets.isAnyFile(Set.of(b.sourceId()), file));
    }

    private boolean isSensitive(String key, Path file) {
        MarzRegistry bindings = registry;
        return bindings != null && WriteTargets.isSensitive(bindings, key, file);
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
     *
     * @param owner the registration of the field that declared the default, or null if not known
     */
    record MissingKey(String key, String defaultValue, String sourceUri, MarzRegistry.RegistrationState owner) {

        /** @return whether the field that declared the default is gone; false when that field is not known */
        boolean isAbandoned() {
            return owner != null && owner.isRetired();
        }
    }
}
