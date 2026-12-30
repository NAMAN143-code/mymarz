package com.mymarz.core;

import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * One accepted document of a config source: its settings, and where its structure says more than they do.
 *
 * <p>The settings alone do not tell whether a key was left out or has no value, or whether two entries of the
 * document have the same key. A field that takes several settings at once must not guess.</p>
 *
 * @param settings   the values by flat dot-notation key
 * @param duplicates keys that the document has more than once, for example as {@code a.b} and as {@code b} inside {@code a}
 * @param valueless  keys of entries that hold null, or an empty map or list
 * @since 0.1.3
 */
public record SourceDocument(Map<String, String> settings, Set<String> duplicates, Set<String> valueless) {

    public SourceDocument {
        settings = Map.copyOf(settings);
        duplicates = Set.copyOf(duplicates);
        valueless = Set.copyOf(valueless);
    }

    /** @return whether the document has an entry with this key, or below it */
    boolean contains(String key) {
        return settings.containsKey(key) || valueless.contains(key) || hasEntriesBelow(key);
    }

    /** @return whether the document has an entry below this key, whichever way the key is split over its levels */
    boolean hasEntriesBelow(String key) {
        String prefix = key + ".";
        return Stream.concat(settings.keySet().stream(), valueless.stream()).anyMatch(k -> k.startsWith(prefix));
    }

    /** @return whether the value depends on which of several entries is used: with this key, below it, or for a parent of it */
    boolean isAmbiguous(String key) {
        if (duplicates.stream().anyMatch(d -> key.equals(d) || key.startsWith(d + "."))) return true;
        return Stream.of(settings.containsKey(key), valueless.contains(key), hasEntriesBelow(key)).filter(found -> found).count() > 1;
    }

    /** Does not show the settings, because some can be sensitive. */
    @Override
    public String toString() {
        return "SourceDocument[" + settings.size() + " settings]";
    }
}
