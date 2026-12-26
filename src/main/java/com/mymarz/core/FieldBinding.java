package com.mymarz.core;

import com.mymarz.type.NumericRange;

import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Immutable binding between a config key and a volatile field's in-memory location.
 *
 * <p>Created once during {@link MarzBeanPostProcessor} scanning.
 * Never modified after creation.</p>
 *
 * <p><strong>Read path:</strong> Application code reads the {@code volatile} field
 * directly (~5ns volatile read, zero IO, zero reflection). This is the hot path.</p>
 *
 * <p><strong>Write path:</strong> {@link MarzRegistry#onSourceChange} writes the
 * new value to the volatile field via {@code field.set(bean, newValue)}. Because the
 * field is volatile, the JMM guarantees the write is visible to all threads immediately.
 * The {@code ref} records the last value that reached the field. It is advanced only
 * after that write succeeds, and is used to skip duplicate changes and to report state.</p>
 *
 * <p>Part of the reverse index in {@link MarzRegistry}:
 * config key → List&lt;FieldBinding&gt;</p>
 *
 * @param bean          the Spring bean instance containing the field
 * @param beanClassName e.g., "com.acme.PaymentService" (for logging)
 * @param fieldName     e.g., "newCheckoutEnabled" (for logging)
 * @param field         the volatile {@link Field} on the bean — written via reflection on swap
 * @param ref           last value written to the field, for duplicate checks and state snapshots (not the read path);
 *                      also the lock that serializes writes to this binding and its removal
 * @param targetType    e.g., boolean.class, String.class, int.class
 * @param key           e.g., "feature.newCheckout.enabled"
 * @param sourceUri     the source as declared, e.g., "file:///etc/myapp/config.yml"
 * @param sensitive     from {@code @Marz(sensitive=true)} — mask in logs. Declared by this field only; see
 *                      {@link MarzRegistry#getSensitiveSources} for the setting it shares with others
 * @param defaultValue  raw {@code @Marz(defaultValue=...)} string ({@code ""} if none);
 *                      used to revert the field when its key is removed from the source
 *                      (see {@link MarzRegistry#onSourceChange})
 * @param sourceId      canonical identity of the source that owns this setting, after resolving
 *                      the default source and aliases (see {@link SourceIds})
 * @param range         from {@code @Marz(min=..., max=...)}; {@link NumericRange#NONE} when unconstrained
 * @since 1.0.0
 */
public record FieldBinding(
        Object bean,
        String beanClassName,
        String fieldName,
        Field field,
        AtomicReference<Object> ref,
        Class<?> targetType,
        String key,
        String sourceUri,
        boolean sensitive,
        String defaultValue,
        String sourceId,
        NumericRange range
) {

    public FieldBinding {
        sourceId = SourceIds.canonical(sourceId);
        if (range == null) range = NumericRange.NONE;
    }

    /**
     * Constructor for bindings without a numeric range.
     */
    public FieldBinding(Object bean, String beanClassName, String fieldName, Field field,
                        AtomicReference<Object> ref, Class<?> targetType, String key,
                        String sourceUri, boolean sensitive, String defaultValue, String sourceId) {
        this(bean, beanClassName, fieldName, field, ref, targetType, key, sourceUri, sensitive,
                defaultValue, sourceId, NumericRange.NONE);
    }

    /**
     * Constructor for bindings whose declared source is also the source that owns them.
     */
    public FieldBinding(Object bean, String beanClassName, String fieldName, Field field,
                        AtomicReference<Object> ref, Class<?> targetType, String key,
                        String sourceUri, boolean sensitive, String defaultValue) {
        this(bean, beanClassName, fieldName, field, ref, targetType, key, sourceUri, sensitive,
                defaultValue, sourceUri);
    }

    /**
     * Backward-compatible constructor for bindings without a declared default value.
     * Equivalent to passing {@code defaultValue = ""}.
     */
    public FieldBinding(Object bean, String beanClassName, String fieldName, Field field,
                        AtomicReference<Object> ref, Class<?> targetType, String key,
                        String sourceUri, boolean sensitive) {
        this(bean, beanClassName, fieldName, field, ref, targetType, key, sourceUri, sensitive, "");
    }

    /** @return true when the field was declared with a platform source, so the platform may change it */
    boolean declaredOnPlatform() {
        return SourceIds.isPlatform(sourceUri);
    }
}
