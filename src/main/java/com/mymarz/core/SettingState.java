package com.mymarz.core;

import java.util.List;

/**
 * What the fields of one setting hold, taken from the last value written to each of them. Fields are
 * updated one at a time and can reject a value on their own, so they do not always agree.
 *
 * @param agreement    whether the fields have a common value
 * @param value        the common value, which can be null; always null unless {@link #isAgreed()}. It is not
 *                     masked when the setting is sensitive: never log or report it then.
 * @param sensitive    whether the setting is masked, see {@link MarzRegistry#getSensitiveSources}
 * @param bindingCount the number of fields
 * @param types        the simple names of the different field types, sorted. The first one is the type of the
 *                     field from which {@code value} was taken.
 * @since 0.1.3
 */
public record SettingState(Agreement agreement, Object value, boolean sensitive, int bindingCount,
                           List<String> types) {

    /** Whether the fields of a setting have a common value. Does not depend on the order of the fields. */
    public enum Agreement {
        /** All fields hold the same value. Numbers are compared by value, whatever their types. */
        AGREED,
        /** At least two fields hold different values, for example because one of them rejected an update. */
        MIXED,
        /**
         * The values cannot be compared: they have unrelated types, such as text and a number, or a type
         * without an {@code equals} method of its own, or that method failed.
         */
        UNKNOWN
    }

    public SettingState {
        if (agreement != Agreement.AGREED) value = null;
        types = List.copyOf(types);
    }

    /** @return whether {@link #value()} is the value of all fields */
    public boolean isAgreed() {
        return agreement == Agreement.AGREED;
    }

    /** Does not show a sensitive value. */
    @Override
    public String toString() {
        return "SettingState[agreement=" + agreement + ", value=" + (sensitive ? Redaction.MASK : value)
                + ", sensitive=" + sensitive + ", bindingCount=" + bindingCount + ", types=" + types + "]";
    }
}
