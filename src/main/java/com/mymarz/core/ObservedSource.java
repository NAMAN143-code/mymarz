package com.mymarz.core;

/**
 * A {@link ConfigSource} that tells when it was checked and with what result. The built-in sources implement this.
 * It is optional for others.
 *
 * @since 0.1.3
 */
public interface ObservedSource {

    /**
     * @return what is known from the checks so far. Does not check the source, and never waits for a check that is
     *         in progress.
     */
    SourceStatus status();
}
