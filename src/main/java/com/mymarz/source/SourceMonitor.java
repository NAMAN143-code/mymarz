package com.mymarz.source;

import com.mymarz.core.SourceFailure;
import com.mymarz.core.SourceStatus;
import com.mymarz.core.SourceStatus.Totals;
import com.mymarz.core.SourceUpdate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Set;

/**
 * Records what the checks of a source find. Has no influence on the source.
 *
 * <p>Checks of one source do not overlap. The status can be read at any time by any thread.</p>
 */
final class SourceMonitor {

    private final Clock clock;
    private volatile SourceStatus status;

    SourceMonitor(SourceStatus.Transport transport, Clock clock) {
        this.clock = clock;
        this.status = SourceStatus.unchecked(transport);
    }

    SourceStatus status() {
        return status;
    }

    /** Start a check. It counts once its result is known, so one that is interrupted by a stop leaves no trace. */
    Check begin() {
        return new Check();
    }

    /** One attempt to read the source. */
    final class Check {
        private final long started = System.nanoTime();
        private boolean valid;
        private int toApply;

        /** The source was read and is valid. Called before any field is updated. */
        void valid() {
            valid = true;
            Instant now = clock.instant();
            SourceStatus s = status;
            Totals t = s.totals();
            status = new SourceStatus(s.transport(), now, now, s.lastChange(), 0, null, s.pendingSettings(),
                    new Totals(t.validChecks() + 1, t.failedChecks(), t.validCheckTime().plus(elapsed()), t.failedCheckTime(),
                            t.applied(), t.partial(), t.rejected()));
        }

        /** The given number of settings is about to be applied. */
        void applying(int settings) {
            toApply = settings;
        }

        /**
         * The settings have been applied.
         *
         * @param attempted the keys that were passed to the registry
         * @param failed    the keys that it returned
         */
        void applied(Collection<String> attempted, Set<String> failed) {
            toApply = 0;
            Set<String> changed = SourceUpdate.changedKeys(failed, attempted);
            int partial = (int) changed.stream().filter(failed::contains).count();
            SourceStatus s = status;
            Totals t = s.totals();
            status = new SourceStatus(s.transport(), s.lastCheck(), s.lastSuccess(),
                    changed.isEmpty() ? s.lastChange() : clock.instant(), s.consecutiveFailures(), s.failure(), failed.size(),
                    new Totals(t.validChecks(), t.failedChecks(), t.validCheckTime(), t.failedCheckTime(),
                            t.applied() + changed.size() - partial, t.partial() + partial,
                            t.rejected() + failed.size() - partial));
        }

        /**
         * The check failed. If the source had already been found valid, the settings that were being applied stay
         * pending instead.
         */
        void failed(SourceFailure reason) {
            SourceStatus s = status;
            Totals t = s.totals();
            if (valid) {
                status = new SourceStatus(s.transport(), s.lastCheck(), s.lastSuccess(), s.lastChange(),
                        s.consecutiveFailures(), s.failure(), Math.max(s.pendingSettings(), toApply), t);
                return;
            }
            status = new SourceStatus(s.transport(), clock.instant(), s.lastSuccess(), s.lastChange(),
                    s.consecutiveFailures() + 1, reason, s.pendingSettings(),
                    new Totals(t.validChecks(), t.failedChecks() + 1, t.validCheckTime(), t.failedCheckTime().plus(elapsed()),
                            t.applied(), t.partial(), t.rejected()));
        }

        private Duration elapsed() {
            return Duration.ofNanos(System.nanoTime() - started);
        }
    }
}
