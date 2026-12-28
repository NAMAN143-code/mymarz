package com.mymarz.source;

/**
 * Thrown when a config source uses plain HTTP although {@code marz.http.https-only} is set. This is a mistake
 * in the configuration, not an unavailable source, so it stops the startup. The message has no credentials.
 *
 * @since 0.1.3
 */
public class InsecureSourceException extends IllegalStateException {

    /** @param message what is wrong and how to correct it */
    public InsecureSourceException(String message) {
        super(message);
    }
}
