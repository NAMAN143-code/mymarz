package com.mymarz.core;

/**
 * Why a source could not be used. These codes contain nothing of the source, so they are safe to log and export.
 *
 * @since 0.1.3
 */
public enum SourceFailure {
    /** The file does not exist. */
    NOT_FOUND,
    /** The file exists, but reading it failed. */
    UNREADABLE,
    /** The document is blank, although the source had settings before. */
    BLANK,
    /** The document is malformed, or is not a configuration document. */
    INVALID,
    /** The HTTP response is larger than permitted. */
    TOO_LARGE,
    /** The HTTP response was not complete in time. */
    TIMEOUT,
    /** The HTTP server answered with a status that contains no settings. */
    HTTP_STATUS,
    /** The HTTP server could not be reached, or the connection failed. */
    CONNECTION,
    /** Another error, which the log names. */
    UNEXPECTED
}
