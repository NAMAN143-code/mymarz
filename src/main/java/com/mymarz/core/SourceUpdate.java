package com.mymarz.core;

import java.util.Collection;
import java.util.HashSet;
import java.util.Set;

/**
 * The keys that failed, as {@link MarzRegistry#onSourceChange} returns them, together with those that changed a field.
 * One key can be both, if its fields differ.
 *
 * @since 0.1.3
 */
public final class SourceUpdate extends HashSet<String> {

    private static final long serialVersionUID = 1L;

    private final HashSet<String> changed = new HashSet<>();

    SourceUpdate() {}

    void addChanged(String key) {
        changed.add(key);
    }

    /** @return what the registry returned, as an update to which more keys can be added */
    static SourceUpdate of(Set<String> failed, Collection<String> attempted) {
        if (failed instanceof SourceUpdate update) return update;
        SourceUpdate update = new SourceUpdate();
        update.addAll(failed);
        update.changed.addAll(changedKeys(failed, attempted));
        return update;
    }

    /**
     * @param failed    what {@link MarzRegistry#onSourceChange} returned
     * @param attempted the keys that were passed to it
     * @return the keys that changed at least one field. If a registry of the application returned an ordinary set, these
     *         are the keys that did not fail.
     */
    public static Set<String> changedKeys(Set<String> failed, Collection<String> attempted) {
        if (failed instanceof SourceUpdate update) return Set.copyOf(update.changed);
        Set<String> changed = new HashSet<>(attempted);
        changed.removeAll(failed);
        return changed;
    }
}
