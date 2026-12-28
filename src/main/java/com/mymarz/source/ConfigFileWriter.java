package com.mymarz.source;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.stream.IntStream;

/**
 * Writes settings back into a config file. Used only when the application has opted in
 * with {@code marz.write-back-enabled=true}.
 *
 * <p>The file keeps its format (YAML, JSON or properties). The new content is parsed again
 * before it is used, and the write is abandoned unless it contains exactly the previous
 * settings plus the requested ones. The file is then replaced atomically, so readers see
 * either the old or the new document. Comments survive in {@code .properties} files but not
 * in YAML, whose parser does not keep them.</p>
 *
 * @since 0.1.3
 */
public final class ConfigFileWriter {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Ends the search in a chain of links that leads back to itself. */
    private static final int MAX_LINKS = 16;

    private final ConfigFormatParser parser = new ConfigFormatParser();

    /**
     * Set the given keys in the file, creating it if it does not exist.
     *
     * @param file    the config file
     * @param changes flat dot-notation keys and their raw values
     * @return the number of settings that differ from the previous content
     * @throws IOException if the file cannot be read, updated without loss, or replaced
     */
    public int write(Path file, Map<String, String> changes) throws IOException {
        return commit(prepare(file, changes));
    }

    /**
     * Add the given keys to the file, creating it if it does not exist. A key that the file
     * already contains is left alone, also when it has no value or holds a map or a list.
     *
     * @param file     the config file
     * @param defaults flat dot-notation keys and their raw values
     * @return the number of settings that were added
     * @throws IOException if the file cannot be read, updated without loss, or replaced
     */
    public int writeMissing(Path file, Map<String, String> defaults) throws IOException {
        return commit(prepareMissing(file, defaults));
    }

    /**
     * Do all the work of {@link #write} except for writing to disk.
     *
     * @param file    the config file
     * @param changes flat dot-notation keys and their raw values
     * @return the update, which changes nothing until it is {@linkplain Update#commit committed}
     * @throws IOException if the file cannot be read, or updated without loss
     */
    public Update prepare(Path file, Map<String, String> changes) throws IOException {
        return update(file, changes, false);
    }

    /**
     * Do all the work of {@link #writeMissing} except for writing to disk.
     *
     * @param file     the config file
     * @param defaults flat dot-notation keys and their raw values
     * @return the update, which changes nothing until it is {@linkplain Update#commit committed}
     * @throws IOException if the file cannot be read, or updated without loss
     */
    public Update prepareMissing(Path file, Map<String, String> defaults) throws IOException {
        return update(file, defaults, true);
    }

    private static int commit(Update prepared) throws IOException {
        prepared.commit();
        return prepared.size();
    }

    /**
     * New content for a config file. It exists only in memory until it is committed, so an update that
     * is not used leaves no trace on disk.
     */
    public static final class Update {
        private final int size;
        private final Path target;
        /** Null when there is nothing to change. */
        private final String content;

        private Update(int size, Path target, String content) {
            this.size = size;
            this.target = target;
            this.content = content;
        }

        /** @return the number of settings that differ from the previous content */
        public int size() { return size; }

        /**
         * Write the content to a temporary file next to the config file, and replace the config file with
         * it in one step. The temporary file is deleted if that fails.
         *
         * @throws IOException if the file cannot be replaced; it is unchanged then
         */
        public void commit() throws IOException {
            if (content == null) return;
            Path temp = stage();
            try {
                if (Files.exists(target)) {
                    var existing = Files.getFileAttributeView(target, PosixFileAttributeView.class);
                    if (existing != null) Files.setPosixFilePermissions(temp, existing.readAttributes().permissions());
                }
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temp);
            }
        }

        /** Write the content to a new file that, where the file system supports it, only its owner can access. */
        Path stage() throws IOException {
            Path dir = target.getParent();
            Files.createDirectories(dir);
            // On POSIX file systems, this creates the file with the permissions rw-------.
            Path temp = Files.createTempFile(dir, ".marz-write-", ".tmp");
            try {
                return Files.writeString(temp, content);
            } catch (IOException | RuntimeException e) {
                Files.deleteIfExists(temp);
                throw e;
            }
        }
    }

    private Update update(Path file, Map<String, String> changes, boolean onlyMissing) throws IOException {
        Path target = resolve(file.toAbsolutePath(), MAX_LINKS);
        String name = file.toString();
        String before = Files.exists(target) ? Files.readString(target) : "";

        Map<String, String> expected = new LinkedHashMap<>(parse(before, name));
        String format = formatOf(name, before);
        Object document = onlyMissing ? load(format, before) : null;
        Map<String, String> pending = new LinkedHashMap<>();
        changes.forEach((key, value) -> {
            boolean unchanged = onlyMissing
                    ? expected.containsKey(key) || contains(document, key)
                    : value.equals(expected.get(key));
            if (!unchanged) pending.put(key, value);
        });
        if (pending.isEmpty()) return new Update(0, target, null);
        expected.putAll(pending);

        String after = switch (format) {
            case "json" -> updateJson(before, pending);
            case "properties" -> updateProperties(before, pending);
            default -> updateYaml(before, pending);
        };
        if (!parse(after, name).equals(expected)) {
            throw new IOException("the update would change other settings in the file");
        }
        return new Update(pending.size(), target, after);
    }

    /**
     * The file that a write to the given path creates or replaces: the one a link points to,
     * not the link itself. Links are followed even when the file does not exist yet, so
     * different links to one missing file have the same destination. A write is refused when a
     * link cannot be resolved, for example because it leads back to itself.
     *
     * @param file the config file
     * @return its absolute path without links, as far as they can be resolved
     */
    public static Path destination(Path file) {
        Path path = file.toAbsolutePath();
        try {
            return resolve(path, MAX_LINKS);
        } catch (IOException e) {
            Path parent = path.getParent();
            return parent == null ? path : destination(parent).resolve(path.getFileName()).normalize();
        }
    }

    /** @throws IOException if a link in the path cannot be resolved, so that a write could replace it */
    private static Path resolve(Path file, int linksLeft) throws IOException {
        try {
            return file.toRealPath();
        } catch (IOException e) {
            // It does not exist or is not accessible: resolve the part of the path that is.
        }
        Path parent = file.getParent();
        if (parent == null) return file;
        Path path = resolve(parent, linksLeft).resolve(file.getFileName()).normalize();
        if (!Files.isSymbolicLink(path)) return path;
        if (linksLeft == 0) throw new IOException("the path has a link cycle or too many links");
        return resolve(path.resolveSibling(Files.readSymbolicLink(path)), linksLeft - 1);
    }

    private Map<String, String> parse(String content, String name) throws IOException {
        try {
            return parser.parseStrict(content, name);
        } catch (ConfigParseException e) {
            throw new IOException(e.getMessage());
        }
    }

    private static String formatOf(String name, String content) {
        String format = ConfigFormatParser.detectFormat(name, content);
        boolean namedYaml = name.toLowerCase().endsWith(".yml") || name.toLowerCase().endsWith(".yaml");
        // A new file without a known extension has no content to identify it by.
        return content.isBlank() && !namedYaml && "yaml".equals(format) ? "properties" : format;
    }

    // ── Formats ─────────────────────────────────────────────────────

    private static String updateYaml(String content, Map<String, String> changes) throws IOException {
        DumperOptions options = new DumperOptions();
        options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        Object root = new Yaml().load(content);
        Map<Object, Object> document = root == null ? new LinkedHashMap<>() : asMap(root);
        for (var change : changes.entrySet()) set(document, change.getKey(), change.getValue());
        return new Yaml(options).dump(document);
    }

    private static String updateJson(String content, Map<String, String> changes) throws IOException {
        Map<Object, Object> document = content.isBlank()
                ? new LinkedHashMap<>() : asMap(JSON.readValue(content, LinkedHashMap.class));
        for (var change : changes.entrySet()) set(document, change.getKey(), change.getValue());
        return JSON.writerWithDefaultPrettyPrinter().writeValueAsString(document) + "\n";
    }

    /** Replace changed entries in place and append new ones, leaving every other line as it is. */
    private static String updateProperties(String content, Map<String, String> changes) throws IOException {
        Map<String, String> remaining = new LinkedHashMap<>(changes);
        StringBuilder out = new StringBuilder();
        List<String> lines = content.lines().toList();
        for (int i = 0; i < lines.size(); i++) {
            StringBuilder entry = new StringBuilder(lines.get(i));
            String start = lines.get(i).stripLeading();
            boolean comment = start.startsWith("#") || start.startsWith("!");
            while (!comment && continues(lines.get(i)) && i + 1 < lines.size()) {
                entry.append('\n').append(lines.get(++i));
            }
            Properties parsed = new Properties();
            parsed.load(new StringReader(entry.toString()));
            String key = parsed.isEmpty() ? null : parsed.stringPropertyNames().iterator().next();
            if (key != null && changes.containsKey(key)) {
                // A key listed more than once collapses into its first position.
                if (remaining.remove(key) != null) out.append(property(key, changes.get(key)));
            } else {
                out.append(entry).append('\n');
            }
        }
        remaining.forEach((key, value) -> out.append(property(key, value)));
        return out.toString();
    }

    private static boolean continues(String line) {
        int slashes = 0;
        while (slashes < line.length() && line.charAt(line.length() - 1 - slashes) == '\\') slashes++;
        return slashes % 2 == 1;
    }

    private static String property(String key, String value) {
        Properties single = new Properties();
        single.setProperty(key, value);
        StringWriter escaped = new StringWriter();
        try {
            single.store(escaped, null);
        } catch (IOException e) {
            throw new UncheckedIOException(e); // a StringWriter does not fail
        }
        // store() starts with a timestamp comment
        return escaped.toString().lines().filter(line -> !line.startsWith("#")).findFirst().orElseThrow() + "\n";
    }

    // ── Nested documents ────────────────────────────────────────────

    /** The nested form of an accepted document; null when it is blank or has a flat format. */
    private static Object load(String format, String content) throws IOException {
        if (content.isBlank() || format.equals("properties")) return null;
        return format.equals("json") ? JSON.readValue(content, Object.class) : new Yaml().load(content);
    }

    /** Whether a flat key is present, including one without a value, which the parser leaves out. */
    private static boolean contains(Object node, String key) {
        if (node instanceof Map<?, ?> map) {
            return map.entrySet().stream().anyMatch(e -> contains(String.valueOf(e.getKey()), e.getValue(), key));
        }
        if (node instanceof List<?> list) {
            return IntStream.range(0, list.size()).anyMatch(i -> contains(String.valueOf(i), list.get(i), key));
        }
        return false;
    }

    private static boolean contains(String name, Object child, String key) {
        return key.equals(name)
                || (key.startsWith(name + ".") && contains(child, key.substring(name.length() + 1)));
    }

    @SuppressWarnings("unchecked")
    private static Map<Object, Object> asMap(Object node) throws IOException {
        if (node instanceof Map<?, ?> map) return (Map<Object, Object>) map;
        throw new IOException("the document root is not a map");
    }

    /**
     * Set a flat key in a nested document. An existing entry is found however its key is
     * split over the levels ("a.b.c" may live under "a.b" then "c"); otherwise the key is
     * added below the deepest level that already exists.
     */
    private static void set(Map<Object, Object> document, String key, String value) throws IOException {
        if (replaceExisting(document, key, value)) return;

        String[] parts = key.split("\\.");
        Map<Object, Object> level = document;
        for (int i = 0; i < parts.length - 1; i++) {
            Object child = level.get(parts[i]);
            if (child == null) {
                child = new LinkedHashMap<>();
                level.put(parts[i], child);
            } else if (!(child instanceof Map)) {
                throw new IOException("key '" + key + "' does not fit the structure of the file");
            }
            level = asMap(child);
        }
        level.put(parts[parts.length - 1], scalar(value));
    }

    @SuppressWarnings("unchecked")
    private static boolean replaceExisting(Object node, String key, String value) {
        if (node instanceof Map<?, ?> map) {
            for (Map.Entry<Object, Object> entry : ((Map<Object, Object>) map).entrySet()) {
                String name = String.valueOf(entry.getKey());
                Object child = entry.getValue();
                if (key.equals(name) && !(child instanceof Map) && !(child instanceof List)) {
                    entry.setValue(scalar(value));
                    return true;
                }
                if (key.startsWith(name + ".")
                        && replaceExisting(child, key.substring(name.length() + 1), value)) {
                    return true;
                }
            }
        } else if (node instanceof List<?> list) {
            for (int i = 0; i < list.size(); i++) {
                Object child = list.get(i);
                if (key.equals(String.valueOf(i)) && !(child instanceof Map) && !(child instanceof List)) {
                    ((List<Object>) list).set(i, scalar(value));
                    return true;
                }
                if (key.startsWith(i + ".")
                        && replaceExisting(child, key.substring(key.indexOf('.') + 1), value)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Write booleans and numbers as such, but only when they read back as the same text. */
    private static Object scalar(String value) {
        if (value.equals("true") || value.equals("false")) return Boolean.valueOf(value);
        try {
            Long number = Long.valueOf(value);
            if (number.toString().equals(value)) return number;
        } catch (NumberFormatException notAnInteger) {
            // try the next type
        }
        try {
            Double number = Double.valueOf(value);
            if (number.toString().equals(value) && Double.isFinite(number)) return number;
        } catch (NumberFormatException notANumber) {
            // keep it as text
        }
        return value;
    }
}
