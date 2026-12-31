package com.mymarz.observability;

import com.mymarz.core.ConfigSourceResolver;
import com.mymarz.core.Redaction;
import com.mymarz.core.SourceStatus;
import com.mymarz.core.SourceStatus.Totals;
import com.mymarz.core.SourceStatus.Transport;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.FunctionTimer;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Measurement;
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
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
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
 * removed when the context is closed.</p>
 *
 * <p>A meter that this context has not created is never changed or removed. Names and tags do not tell who created a
 * meter, because filters can change them and a meter can be replaced. So the created instances are remembered, and only
 * these are removed.</p>
 *
 * @since 0.1.3
 */
public class SourceMetrics implements SmartInitializingSingleton, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(SourceMetrics.class);

    private final ConfigSourceResolver sources;
    private final Supplier<List<MeterRegistry>> registries;
    private final List<Publication> published = new ArrayList<>();
    /** The thread that finds out whether a meter reads this object, or null. */
    private volatile Thread probing;
    private volatile boolean wasRead;

    /** @param registries looked up once, when all beans have been created */
    public SourceMetrics(ConfigSourceResolver sources, Supplier<List<MeterRegistry>> registries) {
        this.sources = sources;
        this.registries = registries;
    }

    /** @param register creates a meter with the name and tags of an ID, or returns the one that the registry has */
    private record Definition(Meter.Id id, BiFunction<MeterRegistry, Meter.Id, Meter> register) {}

    @Override
    public void afterSingletonsInstantiated() {
        for (MeterRegistry registry : registries.get()) {
            List<Publication> own = new ArrayList<>();
            boolean complete = false;
            try {
                complete = publish(registry, own);
                if (!complete) {
                    log.info("The registry already has a meter with the name of a config source meter, from the application "
                            + "or from another application context. The config source metrics of this context are left out.");
                }
            } catch (RuntimeException e) {
                log.warn("Config source metrics are not available: {}", Redaction.cause(e));
            } finally {
                if (complete) published.addAll(own);
                else own.forEach(Publication::withdraw);
            }
        }
    }

    @Override
    public void destroy() {
        published.forEach(Publication::withdraw);
        published.clear();
    }

    /**
     * @param own receives every meter before anything can fail, so that it can be withdrawn
     * @return false if the registry, or a part of it, already has one of the meters
     */
    private boolean publish(MeterRegistry registry, List<Publication> own) {
        List<Definition> definitions = definitions();
        Set<MeterRegistry> parts = partsOf(registry);
        // Declines also if a filter has added to the name, or if only the tags differ, which some registries do not accept.
        if (Stream.concat(Stream.of(registry), parts.stream()).flatMap(r -> r.getMeters().stream())
                .anyMatch(m -> definitions.stream().anyMatch(d -> m.getId().getName().contains(d.id.getName())))) return false;
        for (Definition definition : definitions) {
            Publication publication = new Publication(definition, registry);
            own.add(publication);
            if (!publication.publish(parts)) return false;
        }
        return true;
    }

    /** One meter in a registry and, if that is a composite one, in the registries to which it forwards. */
    private final class Publication {
        private final Definition definition;
        private final MeterRegistry registry;
        /** Null until it has been created. */
        private Meter meter;
        private final Map<MeterRegistry, Meter> inParts = new IdentityHashMap<>();

        Publication(Definition definition, MeterRegistry registry) {
            this.definition = definition;
            this.registry = registry;
        }

        /**
         * The parts come first. A composite registry does not tell whether a part already had the meter, and
         * removing a meter from the composite removes whatever its parts have under that name.
         */
        boolean publish(Set<MeterRegistry> parts) {
            for (MeterRegistry part : parts) {
                Set<Meter> before = metersOf(part);
                Meter created = definition.register.apply(part, definition.id);
                if (before.contains(created)) return false;
                inParts.put(part, created);
            }
            Map<MeterRegistry, Set<Meter>> before = new IdentityHashMap<>();
            parts.forEach(part -> before.put(part, metersOf(part)));
            Set<Meter> beforeInRegistry = metersOf(registry);
            Meter created;
            try {
                created = definition.register.apply(registry, definition.id);
            } catch (RuntimeException e) {
                // A filter of the composite can have given it another name in the parts.
                before.forEach((part, known) -> metersOf(part).stream()
                        .filter(m -> !known.contains(m) && isOwn(m)).forEach(m -> remove(part, m)));
                throw e;
            }
            if (beforeInRegistry.contains(created)) return false;
            meter = created;
            boolean denied = !metersOf(registry).contains(created);
            for (MeterRegistry part : parts) {
                Meter used = denied ? null : definition.register.apply(part, created.getId());
                if (used == inParts.get(part)) continue;
                remove(part, inParts.remove(part));
                if (before.get(part).contains(used)) return false;
                if (used != null) inParts.put(part, used);
            }
            return true;
        }

        /** Never fails, and removes as much as possible. A composite registry stops at the first part that fails. */
        void withdraw() {
            if (meter != null && metersOf(registry).contains(meter)) {
                boolean safe = true;
                for (MeterRegistry part : partsOf(registry)) safe &= hasNoOtherMeter(part);
                if (safe) {
                    remove(registry, meter);
                } else {
                    log.info("The meter {} stays in the composite registry, because removing it would remove a meter "
                            + "of the application from another registry.", definition.id.getName());
                }
            }
            inParts.forEach(SourceMetrics::remove);
        }

        /** Whether a part has no meter of the application where the composite registry would remove one. */
        private boolean hasNoOtherMeter(MeterRegistry part) {
            Set<Meter> held = metersOf(part);
            if (held.contains(inParts.get(part))) return true;
            // The meter was removed or replaced, or this part was added to the composite registry later.
            try {
                Meter current = definition.register.apply(part, meter.getId());
                if (held.contains(current) && !isOwn(current)) return false;
                inParts.put(part, current);
                return true;
            } catch (RuntimeException e) {
                return false;
            }
        }
    }

    /** The registries to which a composite one forwards, at any depth. */
    private static Set<MeterRegistry> partsOf(MeterRegistry registry) {
        Set<MeterRegistry> parts = Collections.newSetFromMap(new IdentityHashMap<>());
        if (registry instanceof CompositeMeterRegistry composite) {
            for (MeterRegistry part : composite.getRegistries()) {
                if (part instanceof CompositeMeterRegistry) parts.addAll(partsOf(part));
                else parts.add(part);
            }
        }
        return parts;
    }

    /** Compared by identity, because two meters are equal if they have the same name and tags. */
    private static Set<Meter> metersOf(MeterRegistry registry) {
        Set<Meter> meters = Collections.newSetFromMap(new IdentityHashMap<>());
        meters.addAll(registry.getMeters());
        return meters;
    }

    /** Remove this instance, unless the registry does not have it any more. Never fails. */
    private static void remove(MeterRegistry registry, Meter meter) {
        try {
            if (metersOf(registry).contains(meter)) registry.remove(meter);
        } catch (RuntimeException e) {
            log.warn("The meter {} could not be removed cleanly: {}", meter.getId().getName(), Redaction.cause(e));
        }
    }

    /** Whether a meter of unknown origin was created here: then measuring it reads this object. */
    private boolean isOwn(Meter meter) {
        wasRead = false;
        probing = Thread.currentThread();
        try {
            meter.measure().forEach(Measurement::getValue);
        } catch (RuntimeException e) {
            log.debug("A meter could not be read: {}", Redaction.cause(e));
        } finally {
            probing = null;
        }
        return wasRead;
    }

    private Stream<SourceStatus> select(Transport transport) {
        if (Thread.currentThread() == probing) wasRead = true;
        return sources.getSourceStatuses().values().stream().filter(s -> s.transport() == transport);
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
            all.add(define("marz.source.failing", tag, Meter.Type.GAUGE, (registry, id) -> Gauge.builder(id.getName(), this,
                            s -> s.select(transport).filter(SourceStatus::isFailing).count())
                    .description("Config sources whose last check failed").baseUnit("sources")
                    .tags(id.getTagsAsIterable()).register(registry)));
            all.add(define("marz.source.pending", tag, Meter.Type.GAUGE, (registry, id) -> Gauge.builder(id.getName(), this,
                            s -> s.select(transport).mapToInt(SourceStatus::pendingSettings).sum())
                    .description("Settings whose last value was rejected by a field").baseUnit("settings")
                    .tags(id.getTagsAsIterable()).register(registry)));
            all.add(define("marz.source.age", tag, Meter.Type.GAUGE, (registry, id) -> TimeGauge.builder(id.getName(), this,
                            TimeUnit.SECONDS, oldestSuccess(transport))
                    .description("The longest time since a config source was last found valid").tags(id.getTagsAsIterable()).register(registry)));
        }
        return all;
    }

    private Definition checks(Transport transport, Tags tags, ToLongFunction<Totals> count, Function<Totals, Duration> time) {
        return define("marz.source.checks", tags, Meter.Type.TIMER, (registry, id) -> FunctionTimer.builder(id.getName(), this,
                        s -> s.select(transport).map(SourceStatus::totals).mapToLong(count).sum(),
                        s -> s.select(transport).map(SourceStatus::totals).map(time).mapToLong(Duration::toNanos).sum(),
                        TimeUnit.NANOSECONDS)
                .description("Checks of the config sources, and the time to read the source").tags(id.getTagsAsIterable()).register(registry));
    }

    private Definition updates(Transport transport, Tags tags, ToLongFunction<Totals> count) {
        return define("marz.source.updates", tags, Meter.Type.COUNTER, (registry, id) -> FunctionCounter.builder(id.getName(), this,
                        s -> s.select(transport).map(SourceStatus::totals).mapToLong(count).sum())
                .description("Settings that a check of a running application tried to change").baseUnit("settings")
                .tags(id.getTagsAsIterable()).register(registry));
    }

    /** The unit and the description are left out, because only the name and the tags identify a meter. */
    private static Definition define(String name, Tags tags, Meter.Type type, BiFunction<MeterRegistry, Meter.Id, Meter> register) {
        return new Definition(new Meter.Id(name, tags, null, null, type), register);
    }

    /** Not a number if no source has ever been valid. */
    private static ToDoubleFunction<SourceMetrics> oldestSuccess(Transport transport) {
        return s -> {
            Instant now = Instant.now();
            return s.select(transport).flatMap(status -> status.timeSinceSuccess(now).stream())
                    .mapToDouble(age -> age.toMillis() / 1000.0).max().orElse(Double.NaN);
        };
    }
}
