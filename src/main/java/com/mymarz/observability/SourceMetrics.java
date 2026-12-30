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
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.TimeGauge;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.SmartInitializingSingleton;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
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
 * <p>A registry gets all of these meters or none. If it already has one of them, from the application or from another
 * context, or if it fails, those that were added are removed, and the application starts without them. The meters are
 * removed when the context is closed. A meter that this context has not added is never changed or removed.</p>
 *
 * @since 0.1.3
 */
public class SourceMetrics implements SmartInitializingSingleton, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(SourceMetrics.class);

    private final ConfigSourceResolver sources;
    private final Supplier<List<MeterRegistry>> registries;
    /** The meters that this context has added, by registry. */
    private final Map<MeterRegistry, List<Definition>> added = new IdentityHashMap<>();

    /** @param registries looked up once, when all beans have been created */
    public SourceMetrics(ConfigSourceResolver sources, Supplier<List<MeterRegistry>> registries) {
        this.sources = sources;
        this.registries = registries;
    }

    /** @param register adds the meter to a registry, or returns the one that has the same name and tags */
    private record Definition(Meter.Id id, Function<MeterRegistry, Meter> register) {}

    @Override
    public void afterSingletonsInstantiated() {
        List<Definition> definitions = definitions();
        for (MeterRegistry registry : registries.get()) {
            try {
                if (!register(registry, definitions)) {
                    log.info("The registry already has a meter with the name and tags of a config source meter, from the application "
                            + "or from another application context. The config source metrics of this context are left out.");
                }
            } catch (RuntimeException e) {
                log.warn("Config source metrics are not available: {}", Redaction.cause(e));
            }
        }
    }

    @Override
    public void destroy() {
        added.forEach((registry, definitions) -> definitions.forEach(d -> remove(registry, d.id)));
        added.clear();
    }

    /** @return false, without any change to the registry, if it already has one of the meters */
    private boolean register(MeterRegistry registry, List<Definition> definitions) {
        if (definitions.stream().anyMatch(d -> contains(registry, d.id))) return false;
        // A filter of the registry can give a meter another name, under which there is one already.
        Set<Meter> existing = Set.copyOf(registry.getMeters());
        List<Definition> own = new ArrayList<>();
        boolean complete = false;
        try {
            for (Definition definition : definitions) {
                own.add(definition); // before the call, which can fail after adding the meter to a part of a composite
                if (existing.contains(definition.register.apply(registry))) {
                    own.remove(definition);
                    return false;
                }
            }
            complete = true;
            added.put(registry, own);
            return true;
        } finally {
            if (!complete) own.forEach(d -> remove(registry, d.id));
        }
    }

    /** Also looks into the parts of a composite registry, because it shares its meters with them. */
    private static boolean contains(MeterRegistry registry, Meter.Id id) {
        return registry.find(id.getName()).tags(id.getTags()).meter() != null
                || registry instanceof CompositeMeterRegistry composite
                && composite.getRegistries().stream().anyMatch(part -> contains(part, id));
    }

    /** Never fails. A composite registry stops at the first part that fails, so its parts are asked again one by one. */
    private static void remove(MeterRegistry registry, Meter.Id id) {
        try {
            registry.removeByPreFilterId(id);
        } catch (RuntimeException e) {
            log.warn("The meter {} could not be removed cleanly: {}", id.getName(), Redaction.cause(e));
        }
        if (registry instanceof CompositeMeterRegistry composite) composite.getRegistries().forEach(part -> remove(part, id));
    }

    private List<Definition> definitions() {
        List<Definition> all = new ArrayList<>();
        for (Transport transport : Transport.values()) {
            Tags tag = Tags.of("transport", transport.name().toLowerCase(Locale.ROOT));
            all.add(checks(transport, tag.and("outcome", "valid"), Totals::validChecks, Totals::validCheckTime));
            all.add(checks(transport, tag.and("outcome", "failed"), Totals::failedChecks, Totals::failedCheckTime));
            all.add(updates(transport, tag.and("outcome", "applied"), Totals::applied));
            all.add(updates(transport, tag.and("outcome", "partial"), Totals::partial));
            all.add(updates(transport, tag.and("outcome", "rejected"), Totals::rejected));
            all.add(define("marz.source.failing", tag, Meter.Type.GAUGE, name -> Gauge.builder(name, sources,
                            s -> select(s, transport).filter(SourceStatus::isFailing).count())
                    .description("Config sources whose last check failed").baseUnit("sources").tags(tag)::register));
            all.add(define("marz.source.pending", tag, Meter.Type.GAUGE, name -> Gauge.builder(name, sources,
                            s -> select(s, transport).mapToInt(SourceStatus::pendingSettings).sum())
                    .description("Settings whose last value was rejected by a field").baseUnit("settings").tags(tag)::register));
            all.add(define("marz.source.age", tag, Meter.Type.GAUGE, name -> TimeGauge.builder(name, sources, TimeUnit.SECONDS, oldestSuccess(transport))
                    .description("The longest time since a config source was last found valid").tags(tag)::register));
        }
        return all;
    }

    private Definition checks(Transport transport, Tags tags, ToLongFunction<Totals> count, Function<Totals, Duration> time) {
        return define("marz.source.checks", tags, Meter.Type.TIMER, name -> FunctionTimer.builder(name, sources,
                        s -> select(s, transport).map(SourceStatus::totals).mapToLong(count).sum(),
                        s -> select(s, transport).map(SourceStatus::totals).map(time).mapToLong(Duration::toNanos).sum(),
                        TimeUnit.NANOSECONDS)
                .description("Checks of the config sources, and the time to read the source").tags(tags)::register);
    }

    private Definition updates(Transport transport, Tags tags, ToLongFunction<Totals> count) {
        return define("marz.source.updates", tags, Meter.Type.COUNTER, name -> FunctionCounter.builder(name, sources,
                        s -> select(s, transport).map(SourceStatus::totals).mapToLong(count).sum())
                .description("Settings that a check of a running application tried to change").baseUnit("settings").tags(tags)::register);
    }

    /** Only the name and the tags identify a meter, so the ID that is used to find it needs no unit or description. */
    private static Definition define(String name, Tags tags, Meter.Type type, Function<String, Function<MeterRegistry, Meter>> meter) {
        return new Definition(new Meter.Id(name, tags, null, null, type), meter.apply(name));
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
}
