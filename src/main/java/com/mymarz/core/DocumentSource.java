package com.mymarz.core;

/**
 * A config source that can return all its settings at once, as they were in a single document.
 *
 * @since 0.1.3
 */
public interface DocumentSource {

    /**
     * Returns the last valid document. {@link ConfigSource#resolve} can still return an earlier value of a key that
     * a field has rejected, so its results for several keys do not always come from the same document.
     *
     * @return the document, or null if none has been valid yet
     */
    SourceDocument document();
}
