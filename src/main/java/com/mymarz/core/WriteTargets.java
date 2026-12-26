package com.mymarz.core;

import com.mymarz.source.ConfigFileWriter;
import com.mymarz.source.FileConfigSource;
import org.springframework.util.FileSystemUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.Locale;
import java.util.Set;

/**
 * Decides what may be written back to a config file.
 *
 * <p>Two paths can lead to the same file, also when that file does not exist yet. Unlike
 * {@link SourceIds}, which identifies what is watched, this follows links, because a write
 * updates the file behind a link.</p>
 *
 * @since 0.1.3
 */
public final class WriteTargets {

    private WriteTargets() {}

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
        return sourceIds.stream().anyMatch(id -> id.startsWith("file:")
                && isSame(FileConfigSource.resolveFilePath(id), file));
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
