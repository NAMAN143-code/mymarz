package com.mymarz.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a Spring bean field for runtime hot-swap configuration.
 *
 * <p>The annotated field's value will be dynamically updated from an external
 * configuration source without requiring a JVM restart. Thread-safety is
 * guaranteed via Java's {@code volatile} keyword — the field <strong>must</strong>
 * be declared {@code volatile}. The application will fail fast at startup
 * if a non-volatile field is annotated with {@code @Marz}. An optional annotation
 * processor reports the same mistake at compile time.</p>
 *
 * <p><strong>Read path:</strong> Application code reads the volatile field
 * directly (~5ns, zero IO, zero reflection). This is a standard JVM volatile
 * read — the fastest possible cross-thread visibility mechanism.</p>
 *
 * <p><strong>Write path:</strong> When the config source detects a change,
 * the new value is written to the volatile field via reflection from a
 * background thread. The volatile write guarantees that every thread sees it on its
 * next read. Fields are updated one at a time, so a request can see the new value of one
 * field and the old value of another.</p>
 *
 * <p><strong>Initialization:</strong> the first value is applied after the bean's
 * initialization callbacks. A constructor or {@code @PostConstruct} method still sees the
 * field initializer, and a value copied there never changes.</p>
 *
 * <p>Settings that must agree can be bound to one field, see {@link #type()}.</p>
 *
 * <p>Minimal usage:</p>
 * <pre>
 * &#64;Marz(key = "feature.dark-mode.enabled")
 * private volatile boolean darkModeEnabled = false;
 * </pre>
 *
 * <p>Full usage:</p>
 * <pre>
 * &#64;Marz(
 *     key = "rate.limit.max-requests",
 *     source = "file:///etc/myapp/config.yml",
 *     defaultValue = "100",
 *     min = "1",
 *     max = "1000",
 *     type = MarzType.INTEGER,
 *     description = "Maximum API requests per minute"
 * )
 * private volatile int maxRequests;
 * </pre>
 *
 * @since 1.0.0
 * @see MarzType
 */
@Target(ElementType.FIELD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface Marz {

    /**
     * The configuration key to resolve from the source.
     * Uses dot-notation for hierarchical config structures.
     *
     * @return the configuration key (required)
     */
    String key();

    /**
     * Configuration source URI.
     * <p>Supported schemes: {@code file://}, {@code classpath:},
     * {@code http(s)://}, {@code platform://marz}.</p>
     *
     * @return the source URI (default: platform://marz)
     */
    String source() default "platform://marz";

    /**
     * Reserved. The value is checked at startup but does not change how often a source is
     * read: file sources run a fixed backup check, and HTTP sources use
     * {@code marz.safety-net-interval-ms}.
     *
     * @return interval in ms (default: 60000); currently has no effect
     */
    long safetyNetInterval() default 60_000L;

    /**
     * Default value as a String, coerced to the target field type.
     * Used when the source is unreachable or the key is not found.
     *
     * @return default value string (default: "")
     */
    String defaultValue() default "";

    /**
     * Smallest permitted value, inclusive. Supported on {@code int}, {@code long} and
     * {@code double} fields and their wrappers. It is a String so that every {@code long} can be
     * written exactly, and is converted to the type of the field.
     *
     * <p>A source value outside the range is rejected before the field changes, in the same way as
     * a value of the wrong type. With a bound declared, {@code NaN} and infinite values are
     * rejected too. The application does not start if a bound is not a number of the field's type,
     * if {@code min} is greater than {@code max}, or if {@link #defaultValue()} is not permitted.</p>
     *
     * @return the lower bound, or {@code ""} for none (default: "")
     * @since 0.1.3
     */
    String min() default "";

    /**
     * Largest permitted value, inclusive. See {@link #min()} for the rules.
     *
     * @return the upper bound, or {@code ""} for none (default: "")
     * @since 0.1.3
     */
    String max() default "";

    /**
     * Explicit type hint for value coercion.
     * When {@link MarzType#INFERRED}, type is detected via reflection.
     *
     * <p>With {@link MarzType#RECORD}, the field is a record, and each of its components takes the setting of the same
     * name below {@link #key()}. The field changes only when a document has a valid value for every component and the
     * constructor accepts them, and then once. The components can be {@code String}, {@code boolean}, {@code int},
     * {@code long} and {@code double}, or their wrappers.</p>
     *
     * <pre>
     * record Bounds(int min, int max) {}
     *
     * &#64;Marz(key = "bounds", type = MarzType.RECORD, defaultValue = "{\"min\": 1, \"max\": 5}")
     * private volatile Bounds bounds;
     * </pre>
     *
     * <p>JSON text is accepted too, in the document and as {@link #defaultValue()}. The other types have no effect.</p>
     *
     * <p>A component can have this annotation itself, to take another setting of the same source. Its {@link #key()},
     * {@link #min()}, {@link #max()} and {@link #sensitive()} are used. The {@link #source()} and the
     * {@link #defaultValue()} belong to the field. {@link #key()} of the field is then the name of the record in events
     * and logs, and all settings of the record have to be in the document.</p>
     *
     * <pre>
     * record Limits(&#64;Marz(key = "quota.min") int min, &#64;Marz(key = "burst.max") int max) {}
     *
     * &#64;Marz(key = "limits", type = MarzType.RECORD)
     * private volatile Limits limits;
     * </pre>
     *
     * @return the type hint (default: INFERRED)
     */
    MarzType type() default MarzType.INFERRED;

    /**
     * Human-readable description shown in the MARZ Platform dashboard.
     *
     * @return description text (default: "")
     */
    String description() default "";

    /**
     * Reserved for a future approval workflow. <strong>Not enforced:</strong> setting it does
     * not block or delay any change.
     *
     * @return the declared intent (default: false); currently has no effect
     */
    boolean requiresApproval() default false;

    /**
     * Whether this config value is sensitive (e.g., secrets, tokens, PII).
     * When {@code true}, MARZ masks values as {@code ***} in its log output, in
     * {@link com.mymarz.core.MarzEvent} and in platform reports, and never writes them to a file.
     * It applies to every field that shares the source and key, until the last of them is removed.
     * This is protection against accidental disclosure, not a replacement for a secrets manager.
     *
     * @return true if value should be masked in logs (default: false)
     */
    boolean sensitive() default false;
}
