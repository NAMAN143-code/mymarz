package com.mymarz.core;

import com.mymarz.core.SettingState.Agreement;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Compares the values that different fields hold for one setting. The result does not depend on their order.
 *
 * <p>This can call {@code equals} methods of the application, so no lock may be held.</p>
 */
final class ValueComparison {

    private ValueComparison() {}

    static Agreement compare(List<Object> values) {
        Object first = values.get(0);
        if (values.stream().allMatch(value -> value == first)) return Agreement.AGREED;
        if (values.stream().anyMatch(Objects::isNull)) return Agreement.MIXED;

        boolean unknown = false;
        // For each kind of value, those that have not been found equal to an earlier one
        Map<Class<?>, List<Object>> kinds = new HashMap<>();
        for (Object value : values) {
            Object comparable = value instanceof Number number ? normalize(number) : value;
            Class<?> kind = comparable instanceof BigDecimal || comparable instanceof Double
                    ? Number.class : comparable.getClass();
            List<Object> distinct = kinds.computeIfAbsent(kind, k -> new ArrayList<>());
            boolean known = false;
            for (Object other : distinct) {
                Agreement agreement = compare(other, comparable);
                if (agreement == Agreement.MIXED) return Agreement.MIXED;
                if (agreement == Agreement.AGREED) known = true;
                else unknown = true;
            }
            if (!known) distinct.add(comparable);
        }
        return unknown || kinds.size() > 1 ? Agreement.UNKNOWN : Agreement.AGREED;
    }

    /** Give equal numbers of different types the same representation. Unknown number types are left as they are. */
    private static Object normalize(Number number) {
        Class<?> type = number.getClass();
        if (type == Integer.class || type == Long.class || type == Short.class || type == Byte.class) {
            return BigDecimal.valueOf(number.longValue()).stripTrailingZeros();
        }
        if (type == Double.class || type == Float.class) {
            // Negative zero, NaN and the infinities have no exact decimal representation.
            Double value = number.doubleValue();
            boolean exact = Double.isFinite(value) && !value.equals(-0.0);
            return exact ? new BigDecimal(value).stripTrailingZeros() : value;
        }
        if (type == BigInteger.class) return new BigDecimal((BigInteger) number).stripTrailingZeros();
        if (type == BigDecimal.class) return ((BigDecimal) number).stripTrailingZeros();
        return number;
    }

    private static Agreement compare(Object a, Object b) {
        if (a == b) return Agreement.AGREED;
        try {
            boolean equal = Objects.deepEquals(a, b);
            if (equal != Objects.deepEquals(b, a)) return Agreement.UNKNOWN;
            if (equal) return Agreement.AGREED;
        } catch (RuntimeException | LinkageError | AssertionError | StackOverflowError e) {
            return Agreement.UNKNOWN;
        }
        return definesEquality(a.getClass()) ? Agreement.MIXED : Agreement.UNKNOWN;
    }

    /** @return false if two objects with the same content can be reported as different */
    private static boolean definesEquality(Class<?> type) {
        Class<?> element = type;
        while (element.isArray()) element = element.getComponentType();
        if (element.isPrimitive()) return true;
        try {
            return element.getMethod("equals", Object.class).getDeclaringClass() != Object.class;
        } catch (NoSuchMethodException e) {
            return false; // an interface
        }
    }
}
