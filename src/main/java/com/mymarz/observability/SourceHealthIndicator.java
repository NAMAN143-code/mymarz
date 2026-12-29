package com.mymarz.observability;

import com.mymarz.core.ConfigSourceResolver;
import com.mymarz.core.SourceStatus;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.actuate.health.Status;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Shows the {@linkplain SourceStatus status} of every config source as {@code marzSources} in
 * {@code /actuator/health}. Only with {@code marz.health.enabled=true}.
 *
 * <p>The status is {@code UP}, or {@link #DEGRADED} if the last check of a source failed or a setting is pending. It is
 * never {@code DOWN}: the fields keep their values, so the application can still work. By default, Actuator leaves
 * {@code DEGRADED} out of the overall status and answers with HTTP status 200.</p>
 *
 * <p>A request only reads what is known. It never checks a source.</p>
 *
 * @since 0.1.3
 */
public class SourceHealthIndicator implements HealthIndicator {

    /** At least one source needs attention. The application goes on with the last accepted settings. */
    public static final Status DEGRADED = new Status("DEGRADED");

    private final ConfigSourceResolver sources;

    public SourceHealthIndicator(ConfigSourceResolver sources) {
        this.sources = sources;
    }

    @Override
    public Health health() {
        Map<String, SourceStatus> statuses = sources.getSourceStatuses();
        boolean degraded = statuses.values().stream().anyMatch(s -> s.isFailing() || s.pendingSettings() > 0);
        Instant now = Instant.now();
        Health.Builder health = Health.status(degraded ? DEGRADED : Status.UP);
        statuses.forEach((name, status) -> health.withDetail(name, describe(status, now)));
        return health.build();
    }

    private static Map<String, Object> describe(SourceStatus status, Instant now) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("transport", status.transport().name());
        if (status.lastCheck() != null) details.put("lastCheck", status.lastCheck().toString());
        if (status.lastSuccess() != null) details.put("lastSuccess", status.lastSuccess().toString());
        status.timeSinceSuccess(now).map(Duration::toSeconds).ifPresent(age -> details.put("secondsSinceSuccess", age));
        if (status.lastChange() != null) details.put("lastChange", status.lastChange().toString());
        details.put("consecutiveFailures", status.consecutiveFailures());
        if (status.failure() != null) details.put("failure", status.failure().name());
        details.put("pendingSettings", status.pendingSettings());
        return details;
    }
}
