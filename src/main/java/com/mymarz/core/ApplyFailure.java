package com.mymarz.core;

/**
 * Why a setting could not be applied. These codes are safe to log and to send to the platform.
 *
 * @since 0.1.3
 */
public enum ApplyFailure {
    /** The value cannot be converted to the type of the field. */
    TYPE_MISMATCH,
    /** The value was converted, but is outside the range declared with {@code min} and {@code max}. */
    OUT_OF_RANGE,
    /** The value was converted, but writing it to the field failed, or comparing it with the current value. */
    WRITE_FAILED
}
