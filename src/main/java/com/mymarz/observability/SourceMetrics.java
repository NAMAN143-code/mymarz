package com.mymarz.observability;

import com.mymarz.core.ConfigSourceResolver;
import com.mymarz.core.Redaction;
import com.mymarz.core.SourceStatus;
import com.mymarz.core.SourceStatus.Totals;
import com.mymarz.core.SourceStatus.Transport;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.FunctionTimer;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.TimeGauge;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.SmartInitializingSingleton;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.ToDoubleFunction;
import java.util.function.ToLongFunction;
import java.util.stream.Stream;

/**
 * Publishes the {@linkplain SourceStatus status} of the config sources to Micrometer. The README lists the meters.
 *
 * <p>The meters read numbers that the sources record in any case. So a registry is never called while a source is
 * checked or a field is updated, and reading a meter never checks a source. The only tags are the transport and the
 * outcome, so the number of meters does not depend on the number of sources.</p>
 *
 * <p>If a registry fails, the application starts without these meters. They are removed when the context is closed.</p>
 *
 * @since 0.1.3
 */
public class SourceMetrics implements SmartInitializingSingleton, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(SourceMetrics.class);

    private static final String CHECKS = "marz.source.checks";

    private final ConfigSourceResolver sources;
    private final Supplier<List<MeterRegistry>> registries;
    private final List<Runnable> removals = new ArrayList<>();

    /** @param registries looked up once, when all beans have been created */
    public SourceMetrics(ConfigSourceResolver sources, Supplier<List<MeterRegistry>> registries) {
        this.sources = sources;
        this.registries = registries;
    }

    @Override
    public void afterSingletonsInstantiated() {
        for (MeterRegistry registry : registries.get()) {
            try {
                if (registry.find(CHECKS).meter() != null) {
                    log.info("Another application context publishes its config source metrics to the same registry. "
                            + "Those of this context are left out.");
                    continue;
                }
                register(registry);
            } catch (RuntimeException e) {
                log.warn("Config source metrics are not available: {}", Redaction.cause(e));
            }
        }
    }

    @Override
    public void destroy() {
        removals.forEach(Runnable::run);
        removals.clear();
    }

    private void register(MeterRegistry registry) {
        for (Transport transport : Transport.values()) {
            String tag = transport.name().toLowerCase(Locale.ROOT);
            checks(registry, transport, tag, "valid", Totals::validChecks, Totals::validCheckTime);
            checks(registry, transport, tag, "failed", Totals::failedChecks, Totals::failedCheckTime);
            updates(registry, transport, tag, "applied", Totals::applied);
            updates(registry, transport, tag, "partial", Totals::partial);
            updates(registry, transport, tag, "rejected", Totals::rejected);
            keep(registry, Gauge.builder("marz.source.failing", sources,
                            s -> select(s, transport).filter(SourceStatus::isFailing).count())
                    .description("Config sources whose last check failed").baseUnit("sources")
                    .tag("transport", tag).register(registry));
            keep(registry, Gauge.builder("marz.source.pending", sources,
                            s -> select(s, transport).mapToInt(SourceStatus::pendingSettings).sum())
                    .description("Settings whose last value was rejected by a field").baseUnit("settings")
                    .tag("transport", tag).register(registry));
            keep(registry, TimeGauge.builder("marz.source.age", sources, TimeUnit.SECONDS, oldestSuccess(transport))
                    .description("The longest time since a config source was last found valid")
                    .tag("transport", tag).register(registry));
        }
    }

    private void checks(MeterRegistry registry, Transport transport, String tag, String outcome,
                        ToLongFunction<Totals> count, Function<Totals, Duration> time) {
        keep(registry, FunctionTimer.builder(CHECKS, sources,
                        s -> select(s, transport).map(SourceStatus::totals).mapToLong(count).sum(),
                        s -> select(s, transport).map(SourceStatus::totals).map(time).mapToLong(Duration::toNanos).sum(),
                        TimeUnit.NANOSECONDS)
                .description("Checks of the config sources, and the time to read the source")
                .tag("transport", tag).tag("outcome", outcome).register(registry));
    }

    private void updates(MeterRegistry registry, Transport transport, String tag, String outcome, ToLongFunction<Totals> count) {
        keep(registry, FunctionCounter.builder("marz.source.updates", sources,
                        s -> select(s, transport).map(SourceStatus::totals).mapToLong(count).sum())
                .description("Settings that a check of a running application tried to change").baseUnit("settings")
                .tag("transport", tag).tag("outcome", outcome).register(registry));
    }

    /** Not a number if no source has ever been valid. */
    private static ToDoubleFunction<ConfigSourceResolver> oldestSuccess(Transport transport) {
        return s -> {
            Instant now = Instant.now();
            return select(s, transport).flatMap(status -> status.timeSinceSuccess(now).stream())
                    .mapToDouble(age -> age.toMillis() / 1000.0).max().orElse(Double.NaN);
        };
    }

    private static Stream<SourceStatus> select(ConfigSourceResolver sources, Transport transport) {
        return sources.getSourceStatuses().values().stream().filter(s -> s.transport() == transport);
    }

    private void keep(MeterRegistry registry, Meter meter) {
        removals.add(() -> registry.remove(meter));
    }
}
