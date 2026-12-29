package com.mymarz.core;

import com.mymarz.source.ConfigFileWriter;
import com.mymarz.source.FileConfigSource;
import org.springframework.util.FileSystemUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Decides what may be written back to a config file, and keeps to that until the file is replaced.
 * A value that may not be saved does not reach the disk at all, not even in a temporary file.
 *
 * <p>Two paths can lead to the same file, also when that file does not exist yet. Unlike
 * {@link SourceIds}, which identifies what is watched, this follows links, because a write
 * updates the file behind a link.</p>
 *
 * @since 0.1.3
 */
public final class WriteTargets {

    /** After this many attempts, a setting whose fields have changed again is left out. */
    private static final int MAX_ATTEMPTS = 5;

    private WriteTargets() {}

    /** Prepares an update of the config file with the given keys and raw values, without writing to disk. */
    @FunctionalInterface
    public interface Preparation {
        /**
         * @param values the keys and raw values to write
         * @return the update, which has not changed anything yet
         * @throws IOException if the file cannot be read, or updated without loss
         */
        ConfigFileWriter.Update prepare(Map<String, String> values) throws IOException;
    }

    /**
     * Save settings to a config file, but only values that may still be saved when they are written.
     *
     * <p>If a field of one of these settings is registered or removed after the values were chosen, the
     * update is discarded before anything is written, and they are chosen again. So a setting that has
     * become sensitive, or whose field has been replaced, does not reach the disk, and the other settings do.</p>
     *
     * @param registry the fields that decide what may be saved
     * @param keys     the config keys that may be among the values
     * @param eligible returns the values that may be saved at the time of the call, in a new map;
     *                 it can be called more than once
     * @param update   how the values are written
     * @return the number of settings that were changed in the file
     * @throws IOException if the file cannot be read, updated without loss, or replaced
     */
    public static int save(MarzRegistry registry, Set<String> keys, Supplier<Map<String, String>> eligible,
                           Preparation update) throws IOException {
        Set<String> unsettled = new HashSet<>();
        for (int attempt = 1; ; attempt++) {
            // Taken before the values are chosen, so that no change in between goes unnoticed
            Map<String, Object> versions = registry.versionsOf(keys);
            Map<String, String> values = eligible.get();
            values.keySet().removeAll(unsettled);
            if (values.isEmpty()) return 0;
            versions.keySet().retainAll(values.keySet());
            ConfigFileWriter.Update prepared = update.prepare(values);
            Set<String> changed = registry.commitIfUnchanged(versions, prepared);
            if (changed.isEmpty()) return prepared.size();
            if (attempt >= MAX_ATTEMPTS) unsettled.addAll(changed);
        }
    }

    /**
     * @param registry the fields to check, whether or not they take part in the write
     * @param key      the config key
     * @param file     the config file that would be written
     * @return whether this key is sensitive for any registered field that reads it from this file
     */
    public static boolean isSensitive(MarzRegistry registry, String key, Path file) {
        return isAnyFile(registry.getSensitiveSources(key), file);
    }

    /** @return whether any of these sources, given by their canonical identity, is this file */
    public static boolean isAnyFile(Set<String> sourceIds, Path file) {
        return sourceIds.stream().anyMatch(id -> isFile(id, file));
    }

    private static boolean isFile(String sourceId, Path file) {
        if (!sourceId.startsWith("file:")) return false;
        Path path;
        try {
            path = FileConfigSource.resolveFilePath(sourceId);
        } catch (InvalidPathException e) {
            return false; // no file can have this path
        }
        return isSame(path, file);
    }

    /** @return whether a write to either path changes the same file; true when that cannot be determined */
    static boolean isSame(Path a, Path b) {
        try {
            return Files.isSameFile(a, b);
        } catch (IOException e) {
            // At least one does not exist yet or is not accessible: compare where a write would go.
        }
        Path first = ConfigFileWriter.destination(a);
        Path second = ConfigFileWriter.destination(b);
        if (first.equals(second)) return true;
        if (!fold(first).equals(fold(second))) return false;

        Path directory = existingPart(first);
        Path other = existingPart(second);
        try {
            return Files.isSameFile(directory, other)
                    && namesSameFile(directory, directory.relativize(first), other.relativize(second));
        } catch (IOException e) {
            return true; // a setting that is not saved does less harm than a sensitive one that is
        }
    }

    /** Equal for all names that some file system may treat as one, and for a few that none does. */
    private static String fold(Path path) {
        return Normalizer.normalize(path.toString(), Normalizer.Form.NFD)
                .toUpperCase(Locale.ROOT).toLowerCase(Locale.ROOT);
    }

    private static Path existingPart(Path path) {
        Path part = path;
        while (!Files.exists(part) && part.getParent() != null) part = part.getParent();
        return part;
    }

    /**
     * Ask the file system, because the answer depends on the volume, and on some systems on the
     * directory: create one name in a temporary directory and look for the other.
     */
    private static boolean namesSameFile(Path directory, Path a, Path b) throws IOException {
        Path probe = Files.createTempDirectory(directory, ".marz-probe-");
        try {
            Files.createDirectories(probe.resolve(a));
            return Files.exists(probe.resolve(b));
        } finally {
            FileSystemUtils.deleteRecursively(probe);
        }
    }
}
