package com.mymarz.core;

import com.mymarz.source.ConfigFileWriter;
import com.mymarz.type.MarzRangeException;
import com.mymarz.type.MarzTypeException;
import com.mymarz.type.TypeCoercer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;

import java.io.IOException;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.Spliterator;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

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
 * <p>Registrations are added and removed under one lock for all keys. A platform message takes its
 * targets for all of its keys under that lock, and a config file is written and replaced under it, so
 * neither can see one key before and another key after a change to the registrations. The lock is never
 * held while a value is converted, a field is written or a listener runs.</p>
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

    /** The registrations whose field takes several settings at once. They are in the index too, under their own key. */
    private final List<Registration> records = new CopyOnWriteArrayList<>();

    /**
     * Held while registrations are added or removed. Never wait for {@link Registration#lock} while
     * holding it: that one can be held by application code, for example an {@code equals} method.
     */
    private final Object registrationLock = new Object();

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
        register(key, new Registration(binding));
    }

    /**
     * Register a field that takes several settings at once.
     *
     * @param values what the components of the current record hold, or null if there is no record
     */
    void registerRecord(FieldBinding binding, RecordBinding record, List<Object> values) {
        register(binding.key(), new Registration(binding, record, values));
    }

    private void register(String key, Registration registration) {
        FieldBinding binding = registration.binding;
        synchronized (registrationLock) {
            keyToBindings.compute(key, (k, existing) -> {
                Registrations registrations = existing != null ? existing : new Registrations();
                registrations.add(registration);
                return registrations;
            });
            if (registration.record != null) {
                records.add(registration);
                // A value that waits to be written to a file can have become sensitive.
                registration.keys.forEach(this::renewVersion);
            }
            shareSensitivity(registration);
        }

        // Never log the value here: a field registered later can make this setting sensitive.
        log.info("Registered @Marz field: {}.{} key='{}'",
                binding.beanClassName(), binding.fieldName(), key);
    }

    /**
     * Mask every field that shares a sensitive setting with the new one. A field with several settings is masked if
     * one of them is sensitive, which does not make its other settings sensitive for fields of their own.
     */
    private void shareSensitivity(Registration added) {
        if (added.binding.sensitive()) markSensitive(added.binding.sourceId(), added.binding.key());
        if (added.record != null) added.record.sensitiveKeys().forEach(key -> markSensitive(added.binding.sourceId(), key));
        for (String key : added.keys) {
            if (holders(added.binding.sourceId(), key).anyMatch(r -> r.sensitiveKeys.contains(key))) {
                markSensitive(added.binding.sourceId(), key);
            }
        }
    }

    private void markSensitive(String sourceId, String key) {
        for (Registration holder : holders(sourceId, key).toList()) {
            if (!holder.sensitiveKeys.add(key)) continue;
            String ownKey = holder.binding.key();
            holders(sourceId, ownKey).filter(r -> r.binding.key().equals(ownKey)).forEach(r -> r.state.masked = true);
            renewVersion(ownKey);
            if (key.equals(ownKey)) holder.keys.forEach(part -> markSensitive(sourceId, part));
        }
    }

    /** The registrations that contain the value of a setting, on its own or together with others. */
    private Stream<Registration> holders(String sourceId, String key) {
        Registrations own = keyToBindings.get(key);
        return Stream.concat(own != null ? own.entries.stream() : Stream.empty(),
                        records.stream().filter(r -> r.keys.contains(key) && !r.binding.key().equals(key)))
                .filter(r -> r.binding.sourceId().equals(sourceId));
    }

    private void renewVersion(String key) {
        Registrations registrations = keyToBindings.get(key);
        if (registrations != null) registrations.version = new Object();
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
     * converted (e.g. {@code "abc"} for an {@code int} key), is outside the declared range,
     * cannot be compared with the current one or cannot be written affects only that binding — every
     * other key and binding in the batch is still applied. A failure publishes a {@linkplain MarzEvent#failure failure event} and an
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
        Predicate<FieldBinding> owned = ownedBy(sourceId);
        SourceUpdate update = new SourceUpdate();
        // The bindings are looked up when the turn of the key comes. A field registered during this call
        // read its value from the source before the change, and the source reports a change only once.
        changedKeys.forEach((key, newRawValue) -> {
            // Reverse index lookup — O(1). A key without bindings is normal: not every
            // key in a document is used by a @Marz field.
            Registrations all = keyToBindings.get(key);
            if (all == null) return;
            List<Registration> recipients = all.entries.stream()
                    .filter(r -> r.record == null && owned.test(r.binding)).toList();
            Outcome outcome = dispatch(sourceId, key, newRawValue, recipients);
            if (outcome.failure() != null) update.add(key);
            if (outcome.changed()) update.addChanged(key);
        });
        return update;
    }

    /**
     * Process a new document of a config source. In addition to {@link #onSourceChange(String, Map)}, this updates the
     * fields that take several settings at once. Each of them is compared with the whole document, not only with the
     * changed keys, because the document does not have to change all settings of a field.
     *
     * <p>If such a field cannot take the document, its own key is returned as a failed one, even if the document has
     * no setting with that key.</p>
     *
     * @param sourceId    as for {@link #onSourceChange(String, Map)}
     * @param changedKeys as for {@link #onSourceChange(String, Map)}; can be empty
     * @param document    the document, also with those settings that some field has rejected before
     * @return the keys that failed to apply to at least one binding
     * @since 0.1.3
     */
    public Set<String> onSourceChange(String sourceId, Map<String, String> changedKeys, SourceDocument document) {
        Set<String> failed = onSourceChange(sourceId, changedKeys);
        SourceUpdate update = SourceUpdate.of(failed, changedKeys.keySet());
        String id = SourceIds.canonical(sourceId);
        for (Registration registration : records) {
            if (registration.binding.sourceId().equals(id)) updateRecord(registration, document, update);
        }
        return update;
    }

    /**
     * Update one field that takes several settings at once, if it is still registered.
     *
     * @param document a document that was accepted while the field was being registered
     */
    void updateRecord(FieldBinding binding, SourceDocument document) {
        records.stream().filter(r -> r.binding == binding)
                .forEach(r -> updateRecord(r, document, new SourceUpdate()));
    }

    private void updateRecord(Registration registration, SourceDocument document, SourceUpdate update) {
        FieldBinding binding = registration.binding;
        try {
            if (applyRecord(registration, document)) update.addChanged(binding.key());
            registration.failing = false;
        } catch (ApplyException e) {
            if (registration.state.retired) return;
            update.add(binding.key());
            String reason = e.reason == ApplyFailure.WRITE_FAILED ? Redaction.cause(e) : e.getCause().getMessage();
            if (registration.failing) {
                log.debug("MARZ: record '{}' still failing on {}.{}: {}", binding.key(), binding.beanClassName(), binding.fieldName(), reason);
            } else {
                registration.failing = true;
                log.error("MARZ: could not apply record '{}' from {} to {}.{}: {} ({}). The field keeps its current value.",
                        binding.key(), Redaction.uri(binding.sourceId()), binding.beanClassName(), binding.fieldName(), e.reason, reason);
            }
            publish(binding, MarzEvent.failure(binding.bean(), binding.key(), null, binding.sourceId(),
                    registration.state.masked, e.getCause()));
        }
    }

    /**
     * Replace the record of a field if the document has other values for it. They are compared one by one, so an
     * {@code equals} method of the record is not needed. As in {@link #applyToBinding}, no lock is held while code of
     * the application runs, and a registration that is removed meanwhile is skipped.
     *
     * @return whether the field changed
     */
    private boolean applyRecord(Registration registration, SourceDocument document) throws ApplyException {
        FieldBinding binding = registration.binding;
        List<Object> values;
        Object created;
        try {
            values = registration.record.read(document);
            if (values == null) { // removed: as for other fields, use the default if there is one
                if (binding.defaultValue() == null || binding.defaultValue().isEmpty()) return false;
                values = registration.record.decode(binding.defaultValue());
            }
            if (values.equals(registration.values)) return false;
            created = registration.record.create(values);
        } catch (MarzRangeException e) {
            throw new ApplyException(ApplyFailure.OUT_OF_RANGE, e);
        } catch (MarzTypeException e) {
            throw new ApplyException(ApplyFailure.TYPE_MISMATCH, e);
        }
        synchronized (registration.lock) {
            if (registration.state.retired || values.equals(registration.values)) return false;
            try {
                binding.field().set(binding.bean(), created);
            } catch (Exception e) {
                throw new ApplyException(ApplyFailure.WRITE_FAILED, e);
            }
            binding.ref().set(created);
            registration.values = values;
        }
        // Without values: which of them are sensitive can differ, and the field has them all.
        log.info("MARZ: {}.{} changed [{}]", binding.beanClassName(), binding.fieldName(), binding.key());
        publish(binding, new MarzEvent(binding.bean(), binding.key(), null, null, binding.sourceId(), registration.state.masked));
        return true;
    }

    /**
     * Apply changes sent by the MARZ Platform to the fields that are registered when this method
     * is called. A field that is registered while it runs is not changed.
     *
     * @param changes              map of key to new raw value
     * @param overrideLocalSources whether the operator has authorized the platform to change
     *                             fields bound to a file, classpath or HTTP source
     * @return the keys that failed, with the reason; empty when everything applied
     */
    public Map<String, ApplyFailure> onPlatformChange(Map<String, String> changes, boolean overrideLocalSources) {
        Map<String, ApplyFailure> failures = new LinkedHashMap<>();
        acceptPlatformChanges(changes, overrideLocalSources).forEach(change -> change.apply().ifPresent(failure -> failures.put(change.key, failure)));
        return failures;
    }

    /**
     * Tie the changes of one message from the MARZ Platform to the fields that are registered now,
     * without applying them yet. The fields of all keys are taken at the same moment: a field that is
     * registered later, by any thread, is not changed, whichever key it uses.
     *
     * @param changes              map of key to new raw value
     * @param overrideLocalSources as for {@link #onPlatformChange}
     * @return one change for each key, in the order of the map, to be applied with {@link PlatformChange#apply}
     * @since 0.1.3
     */
    public List<PlatformChange> acceptPlatformChanges(Map<String, String> changes, boolean overrideLocalSources) {
        // Copied first, so that no code of the caller runs under the lock
        Map<String, String> values = new LinkedHashMap<>(changes);
        Map<String, List<Registration>> registered = new HashMap<>();
        synchronized (registrationLock) {
            for (String key : values.keySet()) {
                Registrations all = keyToBindings.get(key);
                registered.put(key, all != null ? List.copyOf(all.entries) : List.of());
            }
        }
        List<PlatformChange> accepted = new ArrayList<>();
        values.forEach((key, value) -> accepted.add(
                new PlatformChange(key, value, registered.get(key), platformMayChange(overrideLocalSources))));
        return accepted;
    }

    /**
     * Accept a message with a single change. Changes that arrive together must be accepted together,
     * with {@link #acceptPlatformChanges}.
     *
     * @param key                  the config key
     * @param value                the new raw value
     * @param overrideLocalSources as for {@link #onPlatformChange}
     * @return the change, to be applied with {@link PlatformChange#apply}
     * @since 0.1.3
     */
    public PlatformChange acceptPlatformChange(String key, String value, boolean overrideLocalSources) {
        return acceptPlatformChanges(Collections.singletonMap(key, value), overrideLocalSources).get(0);
    }

    /**
     * A platform change and the fields it was accepted for. It never reaches a field that was registered
     * later, and it remembers that the setting was sensitive, also after all these fields are gone.
     *
     * <p>Once applied, it holds no reference to a bean, so it can wait for a file to be written.</p>
     *
     * @since 0.1.3
     */
    public final class PlatformChange {
        private final String key;
        private final String value;
        private final List<RegistrationState> bound;
        private final List<RegistrationState> targets;
        /** The registrations behind {@link #targets}, until the change is applied. */
        private List<Registration> recipients;
        private boolean applied;

        private PlatformChange(String key, String value, List<Registration> registrations,
                               Predicate<FieldBinding> mayChange) {
            this.key = key;
            this.value = value;
            this.recipients = registrations.stream().filter(r -> r.record == null && mayChange.test(r.binding)).toList();
            this.bound = registrations.stream().map(r -> r.state).toList();
            this.targets = recipients.stream().map(r -> r.state).toList();
        }

        /** @return the config key */
        public String key() { return key; }

        /** @return the raw value, also when the setting is sensitive. Never log the result. */
        public String value() { return value; }

        /** @return whether any field used the key when the change was accepted */
        public boolean isBound() { return !bound.isEmpty(); }

        /** @return whether the platform may change any of these fields */
        public boolean hasTargets() { return !targets.isEmpty(); }

        /**
         * Write the value to the fields that are still registered. Has an effect only once.
         *
         * @return the reason why a field could not take the value, or empty
         */
        public Optional<ApplyFailure> apply() {
            List<Registration> registrations = recipients;
            recipients = List.of();
            Outcome outcome = dispatch(SourceIds.PLATFORM, key, value, registrations);
            if (outcome.reached()) applied = true;
            return Optional.ofNullable(outcome.failure());
        }

        /** @return whether a field took the value; false when all of them had been removed before */
        public boolean isApplied() { return applied; }

        /**
         * @return the sources in which the key has been sensitive for the fields of this change, up to now
         *         or until they were removed
         */
        public Set<String> getSensitiveSources() {
            return bound.stream().filter(s -> s.masked).map(s -> s.sourceId).collect(Collectors.toUnmodifiableSet());
        }

        /**
         * @return the sources to which the value may be saved now: those of the changed fields that are
         *         still registered, or none if the setting has been sensitive for any changed field
         */
        public Set<String> getSourcesToSave() {
            // In this order: a sensitive field that joins after the first check, and is then replaced
            // together with all others, is caught by the second one.
            if (targets.stream().anyMatch(s -> s.masked)) return Set.of();
            return targets.stream().filter(s -> !s.retired).map(s -> s.sourceId).collect(Collectors.toUnmodifiableSet());
        }
    }

    /**
     * @return the bindings of {@code key} that {@link #onPlatformChange} would change
     */
    public List<FieldBinding> getPlatformTargets(String key, boolean overrideLocalSources) {
        Registrations registrations = keyToBindings.get(key);
        if (registrations == null) return List.of();
        return registrations.entries.stream().filter(r -> r.record == null).map(r -> r.binding)
                .filter(platformMayChange(overrideLocalSources)).toList();
    }

    private static Predicate<FieldBinding> platformMayChange(boolean overrideLocalSources) {
        return b -> overrideLocalSources || b.declaredOnPlatform();
    }

    private static Predicate<FieldBinding> ownedBy(String sourceId) {
        String id = SourceIds.canonical(sourceId);
        boolean platform = SourceIds.isPlatform(id);
        return b -> b.sourceId().equals(id) || (platform && b.declaredOnPlatform());
    }

    /**
     * @param failure the first reason why a binding did not take the value, or null
     * @param reached whether a binding took the value or already had it
     * @param changed whether a binding took the value and had another one before
     */
    private record Outcome(ApplyFailure failure, boolean reached, boolean changed) {}

    /** What happened to a binding that did not reject the value. */
    private enum Applied { CHANGED, UNCHANGED, SKIPPED }

    /** Apply the value of one key to the given registrations, skipping those that have been removed. */
    private Outcome dispatch(String sourceId, String key, String newRawValue, List<Registration> recipients) {
        ApplyFailure failure = null;
        boolean changed = false;
        Set<SettingId> applied = new HashSet<>();
        Set<SettingId> failed = new HashSet<>();
        for (Registration registration : recipients) {
            FieldBinding binding = registration.binding;
            SettingId setting = new SettingId(binding.sourceId(), key);
            try {
                Applied result = applyToBinding(sourceId, key, newRawValue, registration);
                if (result != Applied.SKIPPED) applied.add(setting);
                if (result == Applied.CHANGED) changed = true;
            } catch (ApplyException ex) {
                // Nobody needs the value any more, so the source must not retry it.
                if (registration.state.retired) continue;
                failed.add(setting);
                if (failure == null) failure = ex.reason;
                logApplyFailure(setting, binding, ex);
                publish(binding, MarzEvent.failure(
                        binding.bean(), key, newRawValue, sourceId, registration.state.masked, ex.getCause()));
            }
        }
        boolean reached = !applied.isEmpty();
        applied.removeAll(failed);
        failingSettings.removeAll(applied); // recovered: log the next failure as new
        return new Outcome(failure, reached, changed);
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
     * before the write. That is checked under the lock, and again after the old and new values are compared,
     * because an {@code equals} method can remove the binding. A retired registration is skipped. If the comparison
     * fails, the field keeps its value.</p>
     *
     * @return whether the value changed, or {@link Applied#SKIPPED} if the registration had been removed
     */
    private Applied applyToBinding(String sourceId, String key, String newRawValue,
                                Registration registration) throws ApplyException {
        FieldBinding binding = registration.binding;
        String raw = newRawValue;
        if (raw == null) {
            // Removed key: revert to declared default if present, else retain current value.
            raw = binding.defaultValue();
            if (raw == null || raw.isEmpty()) {
                return Applied.UNCHANGED; // retain last value — never write null to a (possibly primitive) field
            }
        }

        final Object coerced;
        try {
            coerced = typeCoercer.coerce(raw, binding.targetType());
        } catch (Exception | LinkageError | AssertionError | StackOverflowError e) {
            throw new ApplyException(ApplyFailure.TYPE_MISMATCH, e);
        }
        try {
            binding.range().check(coerced);
        } catch (MarzRangeException e) {
            throw new ApplyException(ApplyFailure.OUT_OF_RANGE, e);
        }

        final Object oldValue;
        synchronized (registration.lock) {
            if (registration.state.retired) return Applied.SKIPPED;
            oldValue = binding.ref().get();
            boolean unchanged;
            try {
                unchanged = Objects.equals(oldValue, coerced);
            } catch (Exception | LinkageError | AssertionError | StackOverflowError e) {
                throw new ApplyException(ApplyFailure.WRITE_FAILED, e);
            }
            // The comparison can run application code, which can remove this binding on the same thread.
            if (registration.state.retired) return Applied.SKIPPED;
            if (unchanged) return Applied.UNCHANGED; // no-op — protects against duplicate WatchService events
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
        boolean sensitive = registration.state.masked;
        log.info("MARZ: {}.{} changed [{}] {} -> {}",
                binding.beanClassName(), binding.fieldName(), key,
                sensitive ? Redaction.MASK : oldValue, sensitive ? Redaction.MASK : coerced);

        publish(binding, new MarzEvent(binding.bean(), key, oldValue, coerced, sourceId, sensitive));
        return Applied.CHANGED;
    }

    /**
     * Publish an event. A listener that throws is an application problem: the change has
     * already happened (or already failed), so it must not alter the reported outcome.
     */
    private void publish(FieldBinding binding, MarzEvent event) {
        try {
            eventPublisher.publishEvent(event);
        } catch (Exception | LinkageError | AssertionError | StackOverflowError e) {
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
        private final RegistrationState state;
        /** Null if the field takes a single setting. */
        private final RecordBinding record;
        /** The settings whose values the field contains. */
        private final Set<String> keys;
        /** Those that are sensitive. Only grows, so it outlives the field that declared one. */
        private final Set<String> sensitiveKeys = ConcurrentHashMap.newKeySet();
        /** The values from which the current record was created, or null. Written under the lock. */
        private volatile List<Object> values;
        /** Whether the last document was rejected. For the log only. */
        private volatile boolean failing;

        Registration(FieldBinding binding) {
            this(binding, null, null);
        }

        Registration(FieldBinding binding, RecordBinding record, List<Object> values) {
            this.record = record;
            this.keys = record != null ? Set.copyOf(record.keys()) : Set.of(binding.key());
            this.values = values;
            this.binding = binding;
            this.state = new RegistrationState(binding.sourceId(), binding.sensitive());
            this.lock = binding.ref() != null ? binding.ref() : this;
        }

        /** Waits for a write in progress. No write starts after this method returns. */
        void retire() {
            synchronized (lock) {
                state.retired = true;
            }
        }
    }

    /**
     * What pending work needs to know about a registration, also after its removal. Has no reference
     * to the bean, so work that waits does not keep a removed bean in memory.
     */
    static final class RegistrationState {
        private final String sourceId;
        /** Changes once, under the lock of the registration, and never back. */
        private volatile boolean retired;
        /**
         * Whether this field shares, or has shared, its setting with a sensitive field. Never changes
         * back, so it outlives the sensitive field, but does not pass to a later registration on its own.
         */
        private volatile boolean masked;

        private RegistrationState(String sourceId, boolean masked) {
            this.sourceId = sourceId;
            this.masked = masked;
        }

        boolean isRetired() {
            return retired;
        }
    }

    /**
     * The registrations of one key, which callers see as a live, read-only list of bindings.
     * Like the list behind it, it can be iterated while bindings are added and removed.
     */
    private static final class Registrations extends AbstractList<FieldBinding> {
        private final List<Registration> entries = new CopyOnWriteArrayList<>();
        /** Replaced whenever a registration is added or removed. Guarded by {@link MarzRegistry#registrationLock}. */
        private Object version = new Object();

        /** Add a registration, so that all fields of its setting are masked if one of them is. */
        void add(Registration added) {
            List<Registration> siblings = entries.stream()
                    .filter(r -> r.binding.sourceId().equals(added.binding.sourceId())).toList();
            if (added.state.masked || siblings.stream().anyMatch(r -> r.state.masked)) {
                added.state.masked = true;
                siblings.forEach(r -> r.state.masked = true);
            }
            entries.add(added);
            version = new Object();
        }

        /** Remove the matching registrations that have been retired. */
        int removeRetired(Predicate<Registration> which) {
            int before = entries.size();
            entries.removeIf(r -> r.state.retired && which.test(r));
            int removed = before - entries.size();
            if (removed > 0) version = new Object();
            return removed;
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

        ApplyException(ApplyFailure reason, Throwable cause) {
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
     *         current fields, also if the field that declared it has been removed (unmodifiable). A field that
     *         takes several settings counts for each of them.
     * @since 0.1.3
     */
    public Set<String> getSensitiveSources(String key) {
        Registrations registrations = keyToBindings.get(key);
        Stream<Registration> own = registrations != null
                ? registrations.entries.stream().filter(r -> r.state.masked) : Stream.empty();
        return Stream.concat(own, records.stream().filter(r -> r.sensitiveKeys.contains(key)))
                .map(r -> r.binding.sourceId()).collect(Collectors.toUnmodifiableSet());
    }

    /** @return the state of the current registration of this very object, or null if there is none */
    RegistrationState stateOf(FieldBinding binding) {
        Registrations registrations = keyToBindings.get(binding.key());
        if (registrations == null) return null;
        return registrations.entries.stream().filter(r -> r.binding == binding)
                .map(r -> r.state).findFirst().orElse(null);
    }

    // ═══════════════════════════════════════════════════════════════════
    // WRITE-BACK — see WriteTargets.save
    // ═══════════════════════════════════════════════════════════════════

    /** @return for each key, what {@link #commitIfUnchanged} needs to notice a later change to its registrations */
    Map<String, Object> versionsOf(Set<String> keys) {
        Map<String, Object> versions = new HashMap<>();
        synchronized (registrationLock) {
            for (String key : keys) versions.put(key, versionOf(key));
        }
        return versions;
    }

    /**
     * Replace a config file, unless a field of one of its keys has been registered or removed since the
     * versions were taken. No field is registered or removed from this check until the file is replaced,
     * so a value that has become sensitive is not written to a temporary file either. All registrations
     * wait for this, so the content must be complete by now.
     *
     * @return the keys whose registrations have changed; nothing is written unless there are none
     */
    Set<String> commitIfUnchanged(Map<String, Object> versions, ConfigFileWriter.Update update) throws IOException {
        synchronized (registrationLock) {
            Set<String> changed = versions.entrySet().stream()
                    .filter(e -> versionOf(e.getKey()) != e.getValue())
                    .map(Map.Entry::getKey).collect(Collectors.toSet());
            if (changed.isEmpty()) update.commit();
            return changed;
        }
    }

    private Object versionOf(String key) {
        Registrations registrations = keyToBindings.get(key);
        return registrations != null ? registrations.version : null;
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
     * Returns what the fields of every setting hold, and whether they agree. Fields that are updated or
     * removed while this method runs can be seen before or after the change.
     *
     * @return the state of each setting, identified by source and key
     * @since 0.1.3
     */
    public Map<SettingId, SettingState> getSettingStates() {
        Map<SettingId, List<Registration>> bySetting = new LinkedHashMap<>();
        keyToBindings.forEach((key, registrations) -> registrations.entries.forEach(r ->
                bySetting.computeIfAbsent(new SettingId(r.binding.sourceId(), key), id -> new ArrayList<>()).add(r)));

        Map<SettingId, SettingState> observed = new LinkedHashMap<>();
        bySetting.forEach((id, registrations) -> observed.put(id, observe(registrations)));
        // After all values have been read and compared, because masking can be switched on meanwhile
        observed.replaceAll((id, state) -> new SettingState(state.agreement(), state.value(),
                bySetting.get(id).stream().anyMatch(r -> r.state.masked), state.bindingCount(), state.types()));
        return observed;
    }

    /** @return the state of one setting, marked as sensitive until that has been checked */
    private static SettingState observe(List<Registration> registrations) {
        // Sorted, so that the reported field does not depend on which bean was created first
        List<FieldBinding> bindings = registrations.stream().map(r -> r.binding)
                .sorted(Comparator.comparing((FieldBinding b) -> b.targetType().getSimpleName())
                        .thenComparing(b -> b.targetType().getName()))
                .toList();
        List<Object> values = new ArrayList<>();
        for (FieldBinding binding : bindings) values.add(binding.ref().get());
        return new SettingState(ValueComparison.compare(values), values.get(0), true, bindings.size(),
                bindings.stream().map(b -> b.targetType().getSimpleName()).distinct().toList());
    }

    /**
     * Returns the current value of every setting whose fields agree on one, identified by source and key.
     *
     * <p>A setting whose fields hold different values, or values that cannot be compared, has no single
     * value and is left out. Use {@link #getSettingStates()} to see every setting.</p>
     */
    public Map<SettingId, FieldStateSnapshot> getSettingSnapshots() {
        Map<SettingId, FieldStateSnapshot> snapshot = new LinkedHashMap<>();
        getSettingStates().forEach((id, state) -> {
            if (state.isAgreed()) snapshot.put(id, snapshotOf(state));
        });
        return snapshot;
    }

    private static FieldStateSnapshot snapshotOf(SettingState state) {
        return new FieldStateSnapshot(state.value(), state.sensitive(), state.bindingCount(), state.types().get(0));
    }

    /**
     * Returns a snapshot of all registered keys and their current values.
     *
     * <p>A key that is bound to more than one source, or whose fields do not agree, has no single
     * value, so it is left out here. Use {@link #getSettingStates()} to see every setting.</p>
     */
    public Map<String, FieldStateSnapshot> getStateSnapshot() {
        Map<String, FieldStateSnapshot> snapshot = new HashMap<>();
        getSettingStatesByKey().forEach((key, state) -> {
            if (state.isAgreed()) snapshot.put(key, snapshotOf(state));
        });
        return snapshot;
    }

    /**
     * Returns the state of every key that is bound to a single source. A key that is bound to more than
     * one source is left out, because each of them has a state of its own.
     *
     * @return the state of each such key, see {@link #getSettingStates()}
     * @since 0.1.3
     */
    public Map<String, SettingState> getSettingStatesByKey() {
        Map<String, SettingState> byKey = new HashMap<>();
        Set<String> ambiguous = new HashSet<>();
        getSettingStates().forEach((id, state) -> {
            if (byKey.put(id.key(), state) != null) ambiguous.add(id.key());
        });
        byKey.keySet().removeAll(ambiguous);
        return byKey;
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
        int removed = remove(r -> r.binding.bean() == bean);
        if (removed > 0) {
            log.debug("Unregistered {} @Marz binding(s) for destroyed bean {}",
                    removed, bean.getClass().getName());
        }
        return removed;
    }

    /**
     * Clear all registrations (used during shutdown). The removed bindings are no longer
     * written to when this method returns, as described for {@link #unregister}.
     */
    public void clear() {
        remove(r -> true);
        failingSettings.clear();
        log.info("MarzRegistry cleared");
    }

    /** @return the number of registrations that this call removed */
    private int remove(Predicate<Registration> which) {
        // Retired while still listed, so that a concurrent call cannot find a registration gone and
        // return while it can still be written. This can wait, so it is done without the lock.
        keyToBindings.values().forEach(registrations ->
                registrations.entries.stream().filter(which).forEach(Registration::retire));
        int[] removed = {0};
        synchronized (registrationLock) {
            for (String key : keyToBindings.keySet()) {
                keyToBindings.computeIfPresent(key, (k, registrations) -> {
                    removed[0] += registrations.removeRetired(which);
                    return registrations.isEmpty() ? null : registrations;
                });
            }
            records.removeIf(r -> r.state.retired && which.test(r));
        }
        return removed[0];
    }

    /**
     * Identity of a setting: the source that owns it and its key.
     */
    public record SettingId(String sourceId, String key) {}

    /**
     * The common value of the fields of a setting, for reporting.
     */
    public record FieldStateSnapshot(
            Object value,
            boolean sensitive,
            int bindingCount,
            String type
    ) {}
}
