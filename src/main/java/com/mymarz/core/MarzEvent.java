package com.mymarz.core;

import com.mymarz.type.MarzTypeException;
import org.springframework.context.ApplicationEvent;

/**
 * Published via Spring's {@link org.springframework.context.ApplicationEventPublisher}
 * whenever a {@code @Marz} field value changes at runtime.
 *
 * <p>When the field is marked {@code @Marz(sensitive = true)},
 * {@link #getOldValue()}, {@link #getNewValue()} and {@link #toString()} return
 * {@code ***}, so a listener that logs events cannot leak a secret by accident. A
 * listener that needs the real value asks for it with {@link #getUnmaskedNewValue()}
 * or {@link #getUnmaskedOldValue()}.</p>
 *
 * <p><strong>Failure events</strong> (KAN-98): when a change cannot be applied —
 * e.g. an un-coercible value such as {@code "abc"} for an {@code int} key — a
 * failure event is published instead of a change event. Failure events carry the
 * offending raw value as {@link #getNewValue()} (masked when sensitive) and the cause via
 * {@link #getFailure()}, and report {@code true} from {@link #isFailure()}. This
 * is the seam the observability module (ADR-008) consumes for a swap-failure
 * metric; ordinary change listeners can ignore them via {@code !event.isFailure()}.</p>
 *
 * @since 1.0.0
 */
public class MarzEvent extends ApplicationEvent {

    private static final String MASKED = Redaction.MASK;

    private final String key;
    private final Object oldValue;
    private final Object newValue;
    private final String configSource;
    private final boolean sensitive;
    private final Throwable failure;

    /**
     * Create a new MarzEvent for a successfully applied change.
     *
     * @param bean         the Spring bean containing the changed field
     * @param key          the configuration key that changed
     * @param oldValue     the previous value
     * @param newValue     the new value
     * @param configSource the source URI that provided the change
     * @param sensitive    whether values should be masked in toString()
     */
    public MarzEvent(Object bean, String key, Object oldValue, Object newValue,
                        String configSource, boolean sensitive) {
        this(bean, key, oldValue, newValue, configSource, sensitive, null);
    }

    /**
     * Full constructor. When {@code failure} is non-null the event represents a
     * change that could not be applied (see {@link #isFailure()}).
     *
     * @param failure the cause of an apply failure, or {@code null} for a normal change
     */
    public MarzEvent(Object bean, String key, Object oldValue, Object newValue,
                        String configSource, boolean sensitive, Throwable failure) {
        super(bean);
        this.key = key;
        this.oldValue = oldValue;
        this.newValue = newValue;
        this.configSource = Redaction.uri(configSource);
        this.sensitive = sensitive;
        // Messages from converters and field access can quote the value.
        this.failure = failure != null && sensitive
                ? new MarzTypeException("value could not be applied (" + Redaction.cause(failure) + ")")
                : failure;
    }

    /**
     * Build a failure event for a value that could not be coerced or written.
     *
     * @param bean              the bean whose field could not be updated
     * @param key               the configuration key
     * @param attemptedRawValue the raw source value that failed to apply (may be {@code null} for a removed key)
     * @param configSource      the source URI that provided the change
     * @param sensitive         whether the value should be masked in logs
     * @param cause             the coercion/write failure
     * @return a failure {@code MarzEvent}
     */
    public static MarzEvent failure(Object bean, String key, String attemptedRawValue,
                                    String configSource, boolean sensitive, Throwable cause) {
        return new MarzEvent(bean, key, null, attemptedRawValue, configSource, sensitive,
                cause != null ? cause : new IllegalStateException("unknown apply failure"));
    }

    public String getKey() { return key; }

    /** @return the previous value, or {@code ***} when the setting is sensitive */
    public Object getOldValue() { return sensitive ? MASKED : oldValue; }

    /**
     * @return the new value, {@code ***} when the setting is sensitive, or null when the field is a record that takes
     *         several settings. The event is published after the update, so read the field instead.
     */
    public Object getNewValue() { return sensitive ? MASKED : newValue; }

    /** @return the previous value even when it is sensitive. Never log the result. */
    public Object getUnmaskedOldValue() { return oldValue; }

    /** @return the new value even when it is sensitive. Never log the result. */
    public Object getUnmaskedNewValue() { return newValue; }

    /** @return the source of the change, without URI credentials or query parameters */
    public String getConfigSource() { return configSource; }
    public boolean isSensitive() { return sensitive; }

    /** @return {@code true} if this event represents a change that failed to apply. */
    public boolean isFailure() { return failure != null; }

    /** @return the apply-failure cause (without the original exception when sensitive), or {@code null} for a normal change event. */
    public Throwable getFailure() { return failure; }

    @Override
    public String toString() {
        if (failure != null) {
            String attempted = sensitive ? MASKED : String.valueOf(newValue);
            return "MarzEvent{FAILED key='" + key + "', attemptedValue=" + attempted
                    + ", source='" + configSource + "', error=" + failure.getMessage() + "}";
        }
        if (!sensitive && oldValue == null && newValue == null) {
            return "MarzEvent{key='" + key + "', source='" + configSource + "'}"; // of a record
        }
        if (sensitive) {
            return "MarzEvent{key='" + key + "', oldValue=" + MASKED
                    + ", newValue=" + MASKED + ", source='" + configSource + "'}";
        }
        return "MarzEvent{key='" + key + "', oldValue=" + oldValue
                + ", newValue=" + newValue + ", source='" + configSource + "'}";
    }
}
