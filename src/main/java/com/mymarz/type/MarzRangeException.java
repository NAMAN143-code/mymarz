package com.mymarz.type;

/**
 * Thrown when a configuration value has the right type but is outside the range declared with
 * {@code @Marz(min=..., max=...)}. The message names the range, never the value.
 *
 * @since 0.1.3
 */
public class MarzRangeException extends RuntimeException {

    public MarzRangeException(String message) {
        super(message);
    }
}
