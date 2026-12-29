package com.mymarz.source;

/**
 * Thrown when a document cannot be read as configuration.
 *
 * <p>The message names the format and, where known, the position of the problem. It never
 * quotes the document, because the parser's own messages do and may contain secrets.</p>
 *
 * @since 0.1.3
 */
public class ConfigParseException extends RuntimeException {

    private final boolean blank;

    public ConfigParseException(String message) {
        this(message, false);
    }

    /** @param blank whether the only problem is that the document is blank */
    ConfigParseException(String message, boolean blank) {
        super(message);
        this.blank = blank;
    }

    boolean isBlank() {
        return blank;
    }
}
