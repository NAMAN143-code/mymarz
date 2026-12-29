package com.mymarz.core;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * What the checks of one source have found. A check reads the source, or asks an HTTP server whether it has changed.
 * An HTTP poll that is skipped while the source backs off is not a check.
 *
 * <p>This tells the source apart from the fields. A check succeeds when the document could be read and used, also if
 * a field then rejects one of the values. {@link #pendingSettings} counts those. It does not tell whether the fields
 * of a setting agree, for which there is {@link MarzRegistry#getSettingStates()}.</p>
 *
 * <p>Contains no location, key, value or error message, so it is safe to log and export.</p>
 *
 * @param transport           how the source is read
 * @param lastCheck           when the last check ended, or null before the first one has ended
 * @param lastSuccess         when the source was last found valid, changed or not; null if it never was. A valid
 *                            document can be empty.
 * @param lastChange          when a check last changed a field while the application was running, also if other fields
 *                            rejected their values; null if none did. The values that are loaded at startup do not
 *                            count.
 * @param consecutiveFailures the number of failed checks since the last successful one, the load at startup included
 * @param failure             why the last check failed, or null if it succeeded or there was none
 * @param pendingSettings     the number of settings whose last value was rejected by at least one field. They are tried
 *                            again. A failed check does not change this number. A value that was rejected at startup is
 *                            not counted, because it is not tried again until the source changes.
 * @param totals              counts since the source was created
 * @since 0.1.3
 */
public record SourceStatus(Transport transport, Instant lastCheck, Instant lastSuccess, Instant lastChange,
                           int consecutiveFailures, SourceFailure failure, int pendingSettings, Totals totals) {

    /** How a source is read. */
    public enum Transport {
        /** A local file, including a classpath resource that is a file. */
        FILE,
        /** An HTTP or HTTPS endpoint. */
        HTTP,
        /** A classpath resource inside a JAR, which is read once. */
        CLASSPATH
    }

    /**
     * Counts that only increase.
     *
     * @param validChecks     checks that found the source valid, the load at startup included
     * @param failedChecks    checks that failed, the load at startup included
     * @param validCheckTime  the time that the valid checks took to read the source, without updating the fields
     * @param failedCheckTime the time that the failed checks took
     * @param applied         settings that changed at least one field and were rejected by none
     * @param partial         settings that changed at least one field and were rejected by at least one
     * @param rejected        settings that changed no field and were rejected by at least one. A pending setting counts
     *                        again each time it is tried.
     * @since 0.1.3
     */
    public record Totals(long validChecks, long failedChecks, Duration validCheckTime, Duration failedCheckTime,
                         long applied, long partial, long rejected) {

        /** Before the first check. */
        public static final Totals NONE = new Totals(0, 0, Duration.ZERO, Duration.ZERO, 0, 0, 0);
    }

    /** @return the status of a source that has not been checked */
    public static SourceStatus unchecked(Transport transport) {
        return new SourceStatus(transport, null, null, null, 0, null, 0, Totals.NONE);
    }

    /** @return the status of a source that is valid and is never read again */
    static SourceStatus readOnce(Transport transport, Instant now, Duration time) {
        return new SourceStatus(transport, now, now, null, 0, null, 0, new Totals(1, 0, time, Duration.ZERO, 0, 0, 0));
    }

    /** @return whether the last check failed, so that the fields can have outdated values */
    public boolean isFailing() {
        return failure != null;
    }

    /**
     * @param now the current time
     * @return the time since the source was last found valid, or empty if it never was
     */
    public Optional<Duration> timeSinceSuccess(Instant now) {
        if (lastSuccess == null) return Optional.empty();
        Duration age = Duration.between(lastSuccess, now);
        return Optional.of(age.isNegative() ? Duration.ZERO : age); // the system clock can be set back
    }
}
