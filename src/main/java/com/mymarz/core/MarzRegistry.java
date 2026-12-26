package com.mymarz.core;

import com.mymarz.type.MarzRangeException;
import com.mymarz.type.TypeCoercer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.Spliterator;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Central registry for all {@code @Marz} field bindings.
 *
 * <p>Maintains a <strong>reverse index</strong>: config key to list of memory
 * locations ({@link FieldBinding}) bound to that key. When a source reports
 * a change, ONLY the bindings that belong to that source and key are swapped.
 * Everything else is untouched.</p>
 *
 * <p>Thread-safety: {@link ConcurrentHashMap} for the index,
 * {@link CopyOnWriteArrayList} for binding lists (writes are rare — only
 * during Spring context startup; reads are frequent — every time a source
 * change is detected). Writes to one binding are serialized on its reference, and
 * removing the binding takes the same lock. So once {@link #unregister} or {@link #clear}
 * returns, an update that was already running can no longer write to a removed binding.</p>
 *
 * <p>Sensitivity: a setting (source and key) is masked as soon as one of its fields is sensitive.
 * It stays masked until its last field is removed, also when the sensitive field goes first,
 * because the remaining fields still hold the value.</p>
 *
 * @since 1.0.0
 */
public class MarzRegistry {

    private static final Logger log = LoggerFactory.getLogger(MarzRegistry.class);

    // ═══════════════════════════════════════════════════════════════════
    // THE REVERSE INDEX — the core data structure of the entire system
    //
    // Key:   config key (e.g., "feature.newCheckout.enabled")
    // Value: all FieldBindings that read from this key
    //
    // When a key changes, we look up this map ONCE and update the bindings
    // that belong to the source reporting the change.
    // ═══════════════════════════════════════════════════════════════════
    private final Map<String, Registrations> keyToBindings = new ConcurrentHashMap<>();

    private final ApplicationEventPublisher eventPublisher;
    private final TypeCoercer typeCoercer;

    // Settings currently in a failed state. Used to dedupe repeated ERROR logs:
    // a setting logs ERROR on its first failure, then DEBUG while it keeps
    // failing, and is cleared once it applies cleanly again.
    private final Set<SettingId> failingSettings = ConcurrentHashMap.newKeySet();

    public MarzRegistry(ApplicationEventPublisher eventPublisher, TypeCoercer typeCoercer) {
        this.eventPublisher = eventPublisher;
        this.typeCoercer = typeCoercer;
    }

    // ═══════════════════════════════════════════════════════════════════
    // REGISTRATION — called by BeanPostProcessor during Spring startup
    // ═══════════════════════════════════════════════════════════════════

    /**
     * Register a {@code @Marz} field binding.
     * Called once per annotated field during BeanPostProcessor scanning.
     *
     * @param key     the config key (e.g., "feature.newCheckout.enabled")
     * @param binding the field binding (bean + AtomicReference + metadata)
     */
    public void register(String key, FieldBinding binding) {
        // The add happens inside compute so that it cannot race with unregister()
        // dropping a list that has just become empty.
        keyToBindings.compute(key, (k, existing) -> {
            Registrations registrations = existing != null ? existing : new Registrations();
            registrations.add(new Registration(binding));
            return registrations;
        });

        // Never log the value here: a field registered later can make this setting sensitive.
        log.info("Registered @Marz field: {}.{} key='{}'",
                binding.beanClassName(), binding.fieldName(), key);
    }

    // ═══════════════════════════════════════════════════════════════════
    // TARGETED SWAP — called when a source detects a change
    // ═══════════════════════════════════════════════════════════════════

    /**
     * Process a set of changed keys from a config source.
     *
     * <p>Only the bindings <strong>owned by that source</strong> are touched. Two sources
     * may contain the same key; a change in one never reaches fields bound to the other.
     * The exception is {@code platform://marz}, which also reaches fields that were declared
     * with a platform source but currently resolve through {@code marz.default-source}.</p>
     *
     * <p><strong>Per-key / per-binding isolation (KAN-98):</strong> a value that cannot be
     * converted (e.g. {@code "abc"} for an {@code int} key), is outside the declared range or
     * cannot be written affects only that binding — every other key and binding in the batch is
     * still applied. A failure publishes a {@linkplain MarzEvent#failure failure event} and an
     * ERROR log (deduped), and the key is returned so the calling source can keep it pending and
     * retry it on the next detection cycle instead of swallowing it permanently.</p>
     *
     * <p><strong>Removed-key semantics:</strong> a {@code null} value (key removed
     * from the source) reverts the field to its {@code @Marz(defaultValue)} when one
     * is declared; otherwise the field retains its current value. A {@code null} is
     * never written to a primitive field.</p>
     *
     * <p><strong>Concurrent removal:</strong> a binding that is removed while this method runs
     * is skipped. It is not written to, publishes no event and does not make the key fail.</p>
     *
     * @param sourceId    identifier for the source that detected the change; any spelling
     *                    accepted by {@link SourceIds#canonical}
     * @param changedKeys map of key to new raw string value (only the keys that changed;
     *                    a {@code null} value means the key was removed from the source)
     * @return the subset of {@code changedKeys} that failed to apply to at least one
     *         binding (empty when everything applied cleanly)
     */
    public Set<String> onSourceChange(String sourceId, Map<String, String> changedKeys) {
        return new HashSet<>(dispatch(sourceId, changedKeys, ownedBy(sourceId)).keySet());
    }

    /**
     * Apply changes sent by the MARZ Platform.
     *
     * @param changes              map of key to new raw value
     * @param overrideLocalSources whether the operator has authorized the platform to change
     *                             fields bound to a file, classpath or HTTP source
     * @return the keys that failed, with the reason; empty when everything applied
     */
    public Map<String, ApplyFailure> onPlatformChange(Map<String, String> changes, boolean overrideLocalSources) {
        return dispatch(SourceIds.PLATFORM, changes, platformMayChange(overrideLocalSources));
    }

    /**
     * @return the bindings of {@code key} that {@link #onPlatformChange} would change
     */
    public List<FieldBinding> getPlatformTargets(String key, boolean overrideLocalSources) {
        return getBindings(key).stream().filter(platformMayChange(overrideLocalSources)).toList();
    }

    private static Predicate<FieldBinding> platformMayChange(boolean overrideLocalSources) {
        return b -> overrideLocalSources || b.declaredOnPlatform();
    }

    private static Predicate<FieldBinding> ownedBy(String sourceId) {
        String id = SourceIds.canonical(sourceId);
        boolean platform = SourceIds.isPlatform(id);
        return b -> b.sourceId().equals(id) || (platform && b.declaredOnPlatform());
    }

    private Map<String, ApplyFailure> dispatch(String sourceId, Map<String, String> changedKeys,
                                               Predicate<FieldBinding> recipients) {
        Map<String, ApplyFailure> failures = new LinkedHashMap<>();

        changedKeys.forEach((key, newRawValue) -> {
            // Reverse index lookup — O(1). A key without bindings is normal: not every
            // key in a document is used by a @Marz field.
            Registrations all = keyToBindings.get(key);
            if (all == null) return;
            Set<SettingId> applied = new HashSet<>();
            Set<SettingId> failed = new HashSet<>();
            for (Registration registration : all.entries) {
                FieldBinding binding = registration.binding;
                if (!recipients.test(binding)) continue;

                SettingId setting = new SettingId(binding.sourceId(), key);
                try {
                    applyToBinding(sourceId, key, newRawValue, registration);
                    applied.add(setting);
                } catch (ApplyException ex) {
                    // Nobody needs the value any more, so the source must not retry it.
                    if (registration.retired) continue;
                    failed.add(setting);
                    failures.putIfAbsent(key, ex.reason);
                    logApplyFailure(setting, binding, ex);
                    publish(binding, MarzEvent.failure(
                            binding.bean(), key, newRawValue, sourceId, registration.masked, ex.getCause()));
                }
            }
            applied.removeAll(failed);
            failingSettings.removeAll(applied); // recovered: log the next failure as new
        });

        return failures;
    }

    /**
     * Apply a single resolved value to one binding.
     *
     * <p>The field is written first; the recorded state advances and the event is published
     * only if that write succeeds. Competing writers of one binding are serialized, so the
     * field and the recorded state always agree. Listeners run outside the lock so that a
     * slow listener cannot block another writer or the removal of a binding.</p>
     *
     * <p>Conversion also runs outside the lock, so the registration can be retired at any time
     * before the write. That is checked under the lock, and a retired registration is skipped.</p>
     */
    private void applyToBinding(String sourceId, String key, String newRawValue,
                                Registration registration) throws ApplyException {
        FieldBinding binding = registration.binding;
        String raw = newRawValue;
        if (raw == null) {
            // Removed key: revert to declared default if present, else retain current value.
            raw = binding.defaultValue();
            if (raw == null || raw.isEmpty()) {
                return; // retain last value — never write null to a (possibly primitive) field
            }
        }

        final Object coerced;
        try {
            coerced = typeCoercer.coerce(raw, binding.targetType());
        } catch (Exception e) {
            throw new ApplyException(ApplyFailure.TYPE_MISMATCH, e);
        }
        try {
            binding.range().check(coerced);
        } catch (MarzRangeException e) {
            throw new ApplyException(ApplyFailure.OUT_OF_RANGE, e);
        }

        final Object oldValue;
        synchronized (registration.lock) {
            if (registration.retired) return;
            oldValue = binding.ref().get();
            if (Objects.equals(oldValue, coerced)) {
                return; // no-op — protects against duplicate WatchService events
            }
            if (binding.field() != null) {
                try {
                    // The field is volatile by contract (enforced at startup by the
                    // BeanPostProcessor), so all threads see the value on their next read.
                    binding.field().set(binding.bean(), coerced);
                } catch (Exception e) {
                    throw new ApplyException(ApplyFailure.WRITE_FAILED, e);
                }
            }
            binding.ref().set(coerced);
        }

        // Read as late as possible: a sensitive field can be registered while the value is converted.
        boolean sensitive = registration.masked;
        log.info("MARZ: {}.{} changed [{}] {} -> {}",
                binding.beanClassName(), binding.fieldName(), key,
                sensitive ? Redaction.MASK : oldValue, sensitive ? Redaction.MASK : coerced);

        publish(binding, new MarzEvent(binding.bean(), key, oldValue, coerced, sourceId, sensitive));
    }

    /**
     * Publish an event. A listener that throws is an application problem: the change has
     * already happened (or already failed), so it must not alter the reported outcome.
     */
    private void publish(FieldBinding binding, MarzEvent event) {
        try {
            eventPublisher.publishEvent(event);
        } catch (Exception e) {
            log.error("MARZ: a MarzEvent listener failed for key '{}' on {}.{} ({}). "
                            + "The outcome of the change is not affected.",
                    event.getKey(), binding.beanClassName(), binding.fieldName(), Redaction.cause(e));
        }
    }

    /**
     * Log an apply failure without the rejected value, deduping repeated failures of the
     * same setting down to DEBUG so a persistently bad value cannot flood the logs.
     */
    private void logApplyFailure(SettingId setting, FieldBinding binding, ApplyException ex) {
        String source = Redaction.uri(setting.sourceId());
        if (failingSettings.add(setting)) {
            log.error("MARZ: could not apply key '{}' from {} to {}.{} (type {}): {} ({}). "
                            + "The field keeps its current value.",
                    setting.key(), source, binding.beanClassName(), binding.fieldName(),
                    binding.targetType().getSimpleName(), ex.reason, Redaction.cause(ex));
        } else {
            log.debug("MARZ: key '{}' from {} still failing on {}.{}: {}",
                    setting.key(), source, binding.beanClassName(), binding.fieldName(), ex.reason);
        }
    }

    /**
     * One call to {@link #register}. The same bean, or even the same {@link FieldBinding}, can be
     * registered again after its removal, so an update that is still running must be able to tell
     * the old registration from the new one.
     */
    private static final class Registration {
        private final FieldBinding binding;
        /** Shared by all registrations that write through the same reference. */
        private final Object lock;
        /** Changes once, under the lock, and never back. */
        private volatile boolean retired;
        /**
         * Whether this field shares, or has shared, its setting with a sensitive field. Never changes
         * back, so it outlives the sensitive field, but not this registration.
         */
        private volatile boolean masked;

        Registration(FieldBinding binding) {
            this.binding = binding;
            this.masked = binding.sensitive();
            this.lock = binding.ref() != null ? binding.ref() : this;
        }

        /** Waits for a write in progress. No write starts after this method returns. */
        void retire() {
            synchronized (lock) {
                retired = true;
            }
        }
    }

    /**
     * The registrations of one key, which callers see as a live, read-only list of bindings.
     * Like the list behind it, it can be iterated while bindings are added and removed.
     */
    private static final class Registrations extends AbstractList<FieldBinding> {
        private final List<Registration> entries = new CopyOnWriteArrayList<>();

        /**
         * Add a registration, so that all fields of its setting are masked if one of them is.
         * Calls for one key must not overlap.
         */
        void add(Registration added) {
            List<Registration> siblings = entries.stream()
                    .filter(r -> r.binding.sourceId().equals(added.binding.sourceId())).toList();
            if (added.masked || siblings.stream().anyMatch(r -> r.masked)) {
                added.masked = true;
                siblings.forEach(r -> r.masked = true);
            }
            entries.add(added);
        }

        @Override
        public FieldBinding get(int index) {
            return entries.get(index).binding;
        }

        @Override
        public int size() {
            return entries.size();
        }

        @Override
        public Iterator<FieldBinding> iterator() {
            return entries.stream().map(r -> r.binding).iterator();
        }

        @Override
        public Spliterator<FieldBinding> spliterator() {
            return entries.stream().map(r -> r.binding).spliterator();
        }
    }

    /** Carries the reason a value was not applied from the write to the dispatcher. */
    private static final class ApplyException extends Exception {
        private final ApplyFailure reason;

        ApplyException(ApplyFailure reason, Exception cause) {
            super(reason.name(), cause);
            this.reason = reason;
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // QUERY — for health checks, metrics, and BeanPostProcessor
    // ═══════════════════════════════════════════════════════════════════

    /**
     * Get all bindings for a given config key.
     *
     * @param key the config key
     * @return list of bindings (never null, may be empty)
     */
    public List<FieldBinding> getBindings(String key) {
        List<FieldBinding> bindings = keyToBindings.get(key);
        return bindings != null ? bindings : Collections.emptyList();
    }

    /**
     * @param key the config key
     * @return the {@linkplain FieldBinding#sourceId() sources} in which this key is sensitive for its
     *         current fields, also if the field that declared it has been removed (unmodifiable)
     * @since 0.1.3
     */
    public Set<String> getSensitiveSources(String key) {
        Registrations registrations = keyToBindings.get(key);
        if (registrations == null) return Set.of();
        return registrations.entries.stream().filter(r -> r.masked)
                .map(r -> r.binding.sourceId()).collect(Collectors.toUnmodifiableSet());
    }

    /**
     * @param sourceUri a source, in any spelling accepted by {@link SourceIds#canonical}
     * @return the keys bound to that source, one entry per bound field
     */
    public List<String> getKeysForSource(String sourceUri) {
        String id = SourceIds.canonical(sourceUri);
        List<String> keys = new ArrayList<>();
        keyToBindings.forEach((key, bindings) -> bindings.stream()
                .filter(b -> b.sourceId().equals(id))
                .forEach(b -> keys.add(key)));
        return Collections.unmodifiableList(keys);
    }

    /**
     * Returns the number of registered keys (for metrics).
     */
    public int getRegisteredKeyCount() {
        return keyToBindings.size();
    }

    /**
     * Returns the total number of field bindings across all keys (for metrics).
     */
    public int getTotalBindingCount() {
        return keyToBindings.values().stream().mapToInt(List::size).sum();
    }

    /**
     * Returns the current value of every setting, identified by source and key.
     */
    public Map<SettingId, FieldStateSnapshot> getSettingSnapshots() {
        Map<SettingId, List<Registration>> bySetting = new LinkedHashMap<>();
        keyToBindings.forEach((key, registrations) -> registrations.entries.forEach(r ->
                bySetting.computeIfAbsent(new SettingId(r.binding.sourceId(), key), id -> new ArrayList<>()).add(r)));

        Map<SettingId, FieldStateSnapshot> snapshot = new LinkedHashMap<>();
        bySetting.forEach((id, registrations) -> {
            FieldBinding first = registrations.get(0).binding;
            Object value = first.ref().get(); // before the masking, which can be switched on meanwhile
            snapshot.put(id, new FieldStateSnapshot(
                    value,
                    registrations.stream().anyMatch(r -> r.masked),
                    registrations.size(),
                    first.targetType().getSimpleName()));
        });
        return snapshot;
    }

    /**
     * Returns a snapshot of all registered keys and their current values.
     *
     * <p>A key that is bound to more than one source has no single value, so it is left out
     * here. Use {@link #getSettingSnapshots()} to see every setting.</p>
     */
    public Map<String, FieldStateSnapshot> getStateSnapshot() {
        Map<String, FieldStateSnapshot> snapshot = new HashMap<>();
        Set<String> ambiguous = new HashSet<>();
        getSettingSnapshots().forEach((id, state) -> {
            if (snapshot.put(id.key(), state) != null) ambiguous.add(id.key());
        });
        snapshot.keySet().removeAll(ambiguous);
        return snapshot;
    }

    /**
     * @return all registered key → bindings entries (unmodifiable)
     */
    public Map<String, List<FieldBinding>> getAllBindings() {
        return Collections.unmodifiableMap(keyToBindings);
    }

    /**
     * Remove every binding that targets the given bean instance (KAN-99).
     *
     * <p>Called by {@link MarzBeanPostProcessor} when a bean is destroyed (context
     * close, child-context teardown, scope end). Without this, {@link FieldBinding}'s
     * strong reference to the bean would pin it forever — an unbounded registry-growth
     * leak that also made the swap loop iterate dead instances.</p>
     *
     * <p>Bean identity ({@code ==}), not {@code equals}, is used so that two distinct
     * instances of the same class are treated independently.</p>
     *
     * <p>When this method returns, MARZ no longer writes to the removed bindings, also not
     * from an update that was already running. It waits for a write in progress, but never
     * for a listener or a conversion. The event of a write that completed before the removal
     * can still arrive later.</p>
     *
     * @param bean the destroyed bean whose bindings should be dropped
     * @return the number of bindings removed
     */
    public int unregister(Object bean) {
        if (bean == null) return 0;
        int[] removed = {0};

        for (String key : keyToBindings.keySet()) {
            // Retired inside compute, so that a concurrent unregister() or clear() cannot find the
            // binding gone and return while it can still be written.
            keyToBindings.computeIfPresent(key, (k, registrations) -> {
                for (Registration registration : registrations.entries) {
                    if (registration.binding.bean() == bean) {
                        registration.retire();
                        removed[0]++;
                    }
                }
                registrations.entries.removeIf(r -> r.retired);
                return registrations.isEmpty() ? null : registrations;
            });
        }

        if (removed[0] > 0) {
            log.debug("Unregistered {} @Marz binding(s) for destroyed bean {}",
                    removed[0], bean.getClass().getName());
        }
        return removed[0];
    }

    /**
     * Clear all registrations (used during shutdown). The removed bindings are no longer
     * written to when this method returns, as described for {@link #unregister}.
     */
    public void clear() {
        for (String key : keyToBindings.keySet()) {
            keyToBindings.computeIfPresent(key, (k, registrations) -> {
                registrations.entries.forEach(Registration::retire);
                return null;
            });
        }
        failingSettings.clear();
        log.info("MarzRegistry cleared");
    }

    /**
     * Identity of a setting: the source that owns it and its key.
     */
    public record SettingId(String sourceId, String key) {}

    /**
     * Snapshot of a field's current state for reporting.
     */
    public record FieldStateSnapshot(
            Object value,
            boolean sensitive,
            int bindingCount,
            String type
    ) {}
}
