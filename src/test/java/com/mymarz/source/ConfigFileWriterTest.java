package com.mymarz.source;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConfigFileWriterTest {

    @TempDir Path dir;

    private final ConfigFileWriter writer = new ConfigFileWriter();

    private Path file(String name, String content) throws IOException {
        return Files.writeString(dir.resolve(name), content);
    }

    private Map<String, String> read(Path file) throws IOException {
        return new ConfigFormatParser().parseStrict(Files.readString(file), file.toString());
    }

    @Test
    @DisplayName("JSON stays JSON, with its value types")
    void json() throws IOException {
        Path file = file("a.json", "{\"a\": {\"on\": false, \"n\": 1}, \"list\": [1, 2]}");
        assertThat(writer.write(file, Map.of("a.on", "true", "b.name", "x"))).isEqualTo(2);
        assertThat(Files.readString(file)).startsWith("{").contains("\"on\" : true", "\"n\" : 1");
        assertThat(read(file)).containsEntry("list.1", "2").containsEntry("b.name", "x");
    }

    @Test
    @DisplayName("YAML updates a key wherever it lives, including dotted keys and list items")
    void yaml() throws IOException {
        Path file = file("a.yml", "a.b: 1\nnested:\n  c.d: 2\nlist: [x, y]\n");
        writer.write(file, Map.of("a.b", "10", "nested.c.d", "20", "list.1", "z"));
        assertThat(read(file)).containsOnly(
                Map.entry("a.b", "10"), Map.entry("nested.c.d", "20"),
                Map.entry("list.0", "x"), Map.entry("list.1", "z"));
    }

    @Test
    @DisplayName("text that looks like a number keeps its exact form")
    void ambiguousScalars() throws IOException {
        Path file = file("a.yml", "x: 1\n");
        Map<String, String> values = Map.of("zip", "007", "version", "1.10", "word", "yes", "n", "42", "date", "2026-01-02");
        writer.write(file, values);
        assertThat(read(file)).containsAllEntriesOf(values);
    }

    @Test
    @DisplayName("properties keep comments, order and untouched lines")
    void properties() throws IOException {
        Path file = file("a.properties", "# limits\nmax=1\nlong=a,\\\n  b\n\nname=x\n");
        writer.write(file, Map.of("max", "2", "new key", "a=b"));
        assertThat(Files.readString(file))
                .isEqualTo("# limits\nmax=2\nlong=a,\\\n  b\n\nname=x\nnew\\ key=a\\=b\n");
    }

    @Test
    @DisplayName("a prepared update writes nothing until it is committed")
    void preparedInMemory() throws IOException {
        Path file = file("a.yml", "a: 1\n");
        ConfigFileWriter.Update update = writer.prepare(file, Map.of("a", "2"));
        ConfigFileWriter.Update missing = writer.prepareMissing(dir.resolve("new/b.yml"), Map.of("b", "1"));

        assertThat(dir).isDirectoryNotContaining(path -> !path.equals(file));
        assertThat(file).hasContent("a: 1\n");

        update.commit();
        missing.commit();
        assertThat(read(file)).containsOnly(Map.entry("a", "2"));
        assertThat(read(dir.resolve("new/b.yml"))).containsOnly(Map.entry("b", "1"));
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    @DisplayName("the temporary file is private, and the config file keeps its permissions")
    void stagedPermissions() throws IOException {
        Path file = file("a.yml", "a: 1\n");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
        ConfigFileWriter.Update update = writer.prepare(file, Map.of("a", "2"));

        Path staged = update.stage();
        assertThat(read(staged.toAbsolutePath())).containsOnly(Map.entry("a", "2"));
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(staged))).isEqualTo("rw-------");
        Files.delete(staged);

        update.commit();
        assertThat(read(file)).containsOnly(Map.entry("a", "2"));
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file))).isEqualTo("rw-r--r--");
    }

    @Test
    @DisplayName("the temporary file is deleted when the config file cannot be replaced")
    void failedCommit() throws IOException {
        Path file = dir.resolve("a.yml");
        ConfigFileWriter.Update update = writer.prepare(file, Map.of("a", "1"));
        Files.createDirectories(file.resolve("child"));

        assertThatThrownBy(update::commit).isInstanceOf(IOException.class);

        assertThat(dir).isDirectoryNotContaining(path -> !path.equals(file));
    }

    @Test
    @DisplayName("nothing is written when the values are already there")
    void unchanged() throws IOException {
        Path file = file("a.yml", "a:   1   # keep\n");
        assertThat(writer.write(file, Map.of("a", "1"))).isZero();
        assertThat(Files.readString(file)).isEqualTo("a:   1   # keep\n");
    }

    @Test
    @DisplayName("defaults fill only keys that the document does not contain")
    void missingOnly() throws IOException {
        Path file = file("a.yml", "a.b: 1\nempty:\nsection:\nmap: {x: 1}\nlist: [x, null]\n");
        Map<String, String> defaults = Map.of("a.b", "9", "empty", "9", "map", "9", "map.x", "9",
                "list", "9", "list.1", "9", "map.y", "2", "section.z", "3");
        assertThat(writer.writeMissing(file, defaults)).isEqualTo(2);
        assertThat(read(file)).containsOnly(Map.entry("a.b", "1"), Map.entry("map.x", "1"),
                Map.entry("list.0", "x"), Map.entry("map.y", "2"), Map.entry("section.z", "3"));
        assertThat(writer.writeMissing(file, defaults)).isZero();
    }

    @Test
    @DisplayName("a broken file or a key that does not fit is refused and the file is untouched")
    void refusals() throws IOException {
        Path broken = file("broken.yml", "a: [1\n");
        assertThatThrownBy(() -> writer.write(broken, Map.of("b", "1"))).isInstanceOf(IOException.class);
        assertThat(Files.readString(broken)).isEqualTo("a: [1\n");

        Path scalar = file("scalar.yml", "a: 1\n");
        assertThatThrownBy(() -> writer.write(scalar, Map.of("a.b", "1"))).isInstanceOf(IOException.class);
        assertThat(Files.readString(scalar)).isEqualTo("a: 1\n");
    }

    @Test
    @DisplayName("replacement keeps links and permissions and leaves no temp file")
    void replacement() throws IOException {
        Path real = file("real.yml", "a: 1\n");
        Files.setPosixFilePermissions(real, PosixFilePermissions.fromString("rw-r-----"));
        Path link = Files.createSymbolicLink(dir.resolve("link.yml"), real);

        writer.write(link, Map.of("a", "2"));

        assertThat(link).isSymbolicLink();
        assertThat(read(real)).containsEntry("a", "2");
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(real))).isEqualTo("rw-r-----");
        try (var entries = Files.list(dir)) {
            assertThat(entries).hasSize(2);
        }
    }

    @Test
    @DisplayName("a link to a file that does not exist yet is kept, and the file is created")
    void missingBehindLinks() throws IOException {
        Path real = Files.createDirectory(dir.resolve("real"));
        Path alias = Files.createSymbolicLink(dir.resolve("alias"), real);
        Path link = Files.createSymbolicLink(dir.resolve("link.yml"), Path.of("alias/new/a.yml"));

        writer.write(link, Map.of("a", "1"));

        assertThat(link).isSymbolicLink();
        assertThat(read(real.resolve("new/a.yml"))).containsOnly(Map.entry("a", "1"));
        assertThat(ConfigFileWriter.destination(alias.resolve("absent.yml")))
                .isEqualTo(ConfigFileWriter.destination(real.resolve("absent.yml")))
                .isNotEqualTo(ConfigFileWriter.destination(dir.resolve("absent.yml")));
    }

    @Test
    @DisplayName("links that lead back to themselves have a destination")
    void linkLoop() throws IOException {
        Path a = Files.createSymbolicLink(dir.resolve("a.yml"), Path.of("b.yml"));
        Files.createSymbolicLink(dir.resolve("b.yml"), Path.of("a.yml"));
        assertThat(ConfigFileWriter.destination(a).getParent()).isEqualTo(dir.toRealPath());
    }

    @ParameterizedTest
    @ValueSource(strings = {"cycle.yml", "self.yml", "cycle-dir/a.yml", "cycle-dir/../a.yml", "chain-0.yml"})
    @DisplayName("a path with links that cannot be resolved is refused, and the links stay")
    void unresolvableLinks(String path) throws IOException {
        Files.createSymbolicLink(dir.resolve("cycle.yml"), Path.of("back.yml"));
        Files.createSymbolicLink(dir.resolve("back.yml"), Path.of("cycle.yml"));
        Files.createSymbolicLink(dir.resolve("self.yml"), Path.of("self.yml"));
        Files.createSymbolicLink(dir.resolve("cycle-dir"), Path.of("cycle-dir"));
        for (int i = 0; i < 50; i++) { // longer than any limit, and its end is missing
            Files.createSymbolicLink(dir.resolve("chain-" + i + ".yml"), Path.of("chain-" + (i + 1) + ".yml"));
        }
        Map<Path, Path> before = links();

        assertThatThrownBy(() -> writer.write(dir.resolve(path), Map.of("a", "1"))).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> writer.writeMissing(dir.resolve(path), Map.of("a", "1"))).isInstanceOf(IOException.class);

        assertThat(links()).isEqualTo(before);
    }

    /** Every entry of the directory with its target; reading an entry that is not a link fails. */
    private Map<Path, Path> links() throws IOException {
        Map<Path, Path> links = new HashMap<>();
        try (var entries = Files.list(dir)) {
            for (Path entry : entries.toList()) links.put(entry, Files.readSymbolicLink(entry));
        }
        return links;
    }
}
