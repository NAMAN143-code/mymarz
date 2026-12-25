package com.mymarz.type;

/**
 * The inclusive range declared with {@code @Marz(min=..., max=...)}.
 *
 * <p>Bounds are converted to the type of the field, so a value and a bound that are written the
 * same way are always equal. {@code long} bounds keep their full precision.</p>
 *
 * @since 0.1.3
 */
public final class NumericRange {

    /** No constraint: accepts every value of every type. */
    public static final NumericRange NONE = new NumericRange(null, null);

    private final Number min;
    private final Number max;

    private NumericRange(Number min, Number max) {
        this.min = min;
        this.max = max;
    }

    /**
     * Convert the declared bounds and check that they make sense for the field.
     *
     * @param min     smallest permitted value, or {@code ""} for no lower bound
     * @param max     largest permitted value, or {@code ""} for no upper bound
     * @param type    the type of the field
     * @param coercer converts the bounds the way it converts the values
     * @return the range, or {@link #NONE} when neither bound is declared
     * @throws IllegalArgumentException if the field is not numeric, a bound is not a finite number
     *                                  of the field's type, or {@code min} is greater than {@code max}
     */
    public static NumericRange of(String min, String max, Class<?> type, TypeCoercer coercer) {
        if (min.isEmpty() && max.isEmpty()) return NONE;
        if (!isSupported(type)) {
            throw new IllegalArgumentException("min and max are supported on int, long and double fields "
                    + "and their wrappers, not on " + type.getSimpleName());
        }
        Number lower = bound("min", min, type, coercer);
        Number upper = bound("max", max, type, coercer);
        if (lower != null && upper != null && isLess(upper, lower)) {
            throw new IllegalArgumentException("min " + lower + " is greater than max " + upper);
        }
        return new NumericRange(lower, upper);
    }

    /**
     * @param value a value that has been converted to the type of the field
     * @throws MarzRangeException if the value is outside the range, or is not a finite number
     */
    public void check(Object value) {
        if (!contains(value)) {
            throw new MarzRangeException("Value is outside the permitted range (" + this + ")");
        }
    }

    /**
     * @param value a value that has been converted to the type of the field
     * @return whether the value is permitted. NaN and the infinities are permitted only by {@link #NONE}.
     */
    public boolean contains(Object value) {
        if (this == NONE) return true;
        return value instanceof Number number && isFinite(number)
                && (min == null || !isLess(number, min))
                && (max == null || !isLess(max, number));
    }

    @Override
    public String toString() {
        if (this == NONE) return "any value";
        if (max == null) return "at least " + min;
        if (min == null) return "at most " + max;
        return "from " + min + " to " + max;
    }

    private static boolean isSupported(Class<?> type) {
        return type == int.class || type == Integer.class
                || type == long.class || type == Long.class
                || type == double.class || type == Double.class;
    }

    private static Number bound(String name, String raw, Class<?> type, TypeCoercer coercer) {
        if (raw.isEmpty()) return null;
        Number bound = null;
        try {
            bound = (Number) coercer.coerce(raw, type);
        } catch (MarzTypeException e) {
            // Reported below, together with bounds that are not finite.
        }
        if (bound == null || !isFinite(bound)) {
            throw new IllegalArgumentException(
                    name + " \"" + raw + "\" is not a finite " + type.getSimpleName() + " value");
        }
        return bound;
    }

    private static boolean isFinite(Number number) {
        return !(number instanceof Double) || Double.isFinite(number.doubleValue());
    }

    /** Compares as primitives: -0.0 equals 0.0, and a long is never rounded to a double. */
    private static boolean isLess(Number a, Number b) {
        return a instanceof Double ? a.doubleValue() < b.doubleValue() : a.longValue() < b.longValue();
    }
}
