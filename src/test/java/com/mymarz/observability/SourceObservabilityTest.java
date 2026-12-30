package com.mymarz.observability;

import com.mymarz.annotation.Marz;
import com.mymarz.autoconfigure.MarzAutoConfiguration;
import com.mymarz.core.ConfigSource;
import com.mymarz.core.ConfigSourceResolver;
import com.mymarz.source.FileConfigSource;
import io.micrometer.core.instrument.Clock;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.actuate.health.SimpleStatusAggregator;
import org.springframework.boot.actuate.health.Status;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.LazyInitializationBeanFactoryPostProcessor;
import org.springframework.context.ApplicationContext;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** The health indicator and the meters of the config sources. */
class SourceObservabilityTest {

    /** A value whose comparison would be application code. */
    record Limit(int value) {
        static final AtomicInteger COMPARISONS = new AtomicInteger();
        static volatile Limit failing;
        @Override public boolean equals(Object other) {
            COMPARISONS.incrementAndGet();
            if (this == failing) throw new IllegalStateException("synthetic");
            return other instanceof Limit limit && limit.value == value;
        }
        @Override public int hashCode() { return value; }
    }

    static class Settings {
        @Marz(key = "limit", defaultValue = "3", max = "10")
        volatile int narrow;
        @Marz(key = "limit", defaultValue = "3")
        volatile int wide;
        @Marz(key = "other", defaultValue = "1", max = "10")
        volatile int other;
        @Marz(key = "object-marker", defaultValue = "{\"value\": 1}")
        volatile Limit object;
        @Marz(key = "object-marker", defaultValue = "{\"value\": 1}")
        volatile Limit sameObject;
    }

    @TempDir Path dir;
    private Path file;
    private ApplicationContextRunner runner;

    @BeforeEach
    void setUp() throws IOException {
        file = Files.writeString(Files.createDirectory(dir.resolve("path-marker")).resolve("a.yml"), "limit: 3\nother: 1\n");
        runner = new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(MarzAutoConfiguration.class))
                .withBean(Settings.class).withPropertyValues("marz.default-source=file://" + file);
    }

    /** Check every file once, on this thread. The watchers are stopped, so nothing else checks them. */
    private static void check(ApplicationContext context) throws Exception {
        Method poll = FileConfigSource.class.getDeclaredMethod("safetyNetPoll");
        poll.setAccessible(true);
        for (ConfigSource source : context.getBean(ConfigSourceResolver.class).getAllSources()) poll.invoke(source);
    }

    private static void stopWatching(ApplicationContext context) throws Exception {
        for (ConfigSource source : context.getBean(ConfigSourceResolver.class).getAllSources()) source.stop();
        Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().equals("marz-watcher-a.yml")).forEach(t -> {
            try {
                t.join(10_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    private static double updates(MeterRegistry registry, String outcome) {
        return registry.get("marz.source.updates").tags("transport", "file", "outcome", outcome).functionCounter().count();
    }

    private static double checks(MeterRegistry registry, String outcome) {
        return registry.get("marz.source.checks").tags("transport", "file", "outcome", outcome).functionTimer().count();
    }

    private static double gauge(MeterRegistry registry, String name) {
        return registry.get(name).tags("transport", "file").gauge().value();
    }

    private static Set<Meter.Id> marzMeters(MeterRegistry registry) {
        return registry.getMeters().stream().map(Meter::getId).filter(id -> id.getName().startsWith("marz")).collect(Collectors.toSet());
    }

    @Test
    @DisplayName("each check and each setting that it tries to change is counted once, by its outcome")
    void exactCounts() {
        runner.withBean(SimpleMeterRegistry.class).run(context -> {
            MeterRegistry registry = context.getBean(MeterRegistry.class);
            stopWatching(context);
            double loaded = checks(registry, "valid"); // the load at startup, and one more if the watcher had started
            assertThat(loaded).isBetween(1.0, 2.0);
            assertCounts(registry, 0, 0, 0, 0);

            check(context); // unchanged
            assertThat(checks(registry, "valid")).isEqualTo(loaded + 1);
            assertCounts(registry, 0, 0, 0, 0);

            Files.writeString(file, "limit: 50\nother: 2\nunused: 1\n");
            check(context); // "unused" has no field, so its change is not one of the application
            assertCounts(registry, 1, 1, 0, 0);
            assertThat(gauge(registry, "marz.source.pending")).isEqualTo(1);

            check(context); // tries the pending setting again
            assertCounts(registry, 1, 1, 1, 0);

            Files.writeString(file, "[");
            check(context);
            check(context);
            assertCounts(registry, 1, 1, 1, 2);
            assertThat(gauge(registry, "marz.source.failing")).isEqualTo(1);
            assertThat(gauge(registry, "marz.source.pending")).isEqualTo(1);

            Files.writeString(file, "limit: 7\nother: 2\n");
            check(context);
            assertCounts(registry, 2, 1, 1, 2);
            assertThat(gauge(registry, "marz.source.failing")).isZero();
            assertThat(gauge(registry, "marz.source.pending")).isZero();
            assertThat(gauge(registry, "marz.source.age")).isBetween(0.0, 60.0);
            assertThat(checks(registry, "valid")).isEqualTo(loaded + 4);
            for (String outcome : new String[] {"valid", "failed"}) {
                assertThat(registry.get("marz.source.checks").tags("transport", "file", "outcome", outcome).functionTimer()
                        .totalTime(TimeUnit.NANOSECONDS)).isPositive();
            }
        });
    }

    private static void assertCounts(MeterRegistry registry, int applied, int partial, int rejected, int failedChecks) {
        assertThat(updates(registry, "applied")).as("applied").isEqualTo(applied);
        assertThat(updates(registry, "partial")).as("partial").isEqualTo(partial);
        assertThat(updates(registry, "rejected")).as("rejected").isEqualTo(rejected);
        assertThat(checks(registry, "failed")).as("failed checks").isEqualTo(failedChecks);
    }

    @Test
    @DisplayName("the number of meters does not depend on the number of sources, and none names a source or setting")
    void boundedTags() {
        runner.withBean(SimpleMeterRegistry.class).run(context -> {
            MeterRegistry registry = context.getBean(MeterRegistry.class);
            Set<Meter.Id> before = marzMeters(registry);
            ConfigSourceResolver sources = context.getBean(ConfigSourceResolver.class);
            for (int i = 0; i < 100; i++) sources.resolve("file://" + dir.resolve("missing-marker-" + i + ".yml"));

            assertThat(gauge(registry, "marz.source.failing")).isEqualTo(100);
            assertThat(marzMeters(registry)).isEqualTo(before).hasSize(24);
            assertThat(before.stream().flatMap(id -> id.getTags().stream()).collect(Collectors.toSet())).containsExactlyInAnyOrder(
                    Tag.of("transport", "file"), Tag.of("transport", "http"), Tag.of("transport", "classpath"),
                    Tag.of("outcome", "valid"), Tag.of("outcome", "failed"),
                    Tag.of("outcome", "applied"), Tag.of("outcome", "partial"), Tag.of("outcome", "rejected"));
            assertThat(registry.get("marz.source.age").tags("transport", "http").gauge().value()).as("no source").isNaN();
        });
    }

    @Test
    @DisplayName("reading the meters and the health neither checks a source nor compares values")
    void readingHasNoEffect() {
        runner.withBean(SimpleMeterRegistry.class).withPropertyValues("marz.health.enabled=true").run(context -> {
            stopWatching(context);
            ConfigSourceResolver sources = context.getBean(ConfigSourceResolver.class);
            var before = sources.getSourceStatuses();
            Files.delete(file);
            int comparisons = Limit.COMPARISONS.get();

            for (Meter meter : context.getBean(MeterRegistry.class).getMeters()) meter.measure().forEach(m -> m.getValue());
            assertThat(context.getBean(HealthIndicator.class).health().getStatus()).isEqualTo(Status.UP);

            assertThat(sources.getSourceStatuses()).isEqualTo(before);
            assertThat(Limit.COMPARISONS).hasValue(comparisons);
        });
    }

    @Test
    @DisplayName("a context removes its meters when it is closed, so the next one can publish its own")
    void restart() {
        MeterRegistry shared = new SimpleMeterRegistry();
        ApplicationContextRunner sharing = runner.withBean("registry", MeterRegistry.class, () -> shared, d -> d.setDestroyMethodName(""));
        for (int i = 0; i < 2; i++) {
            sharing.run(context -> {
                assertThat(checks(shared, "valid")).isBetween(1.0, 2.0);
                Set<Meter.Id> own = marzMeters(shared);
                sharing.run(second -> assertThat(second).hasNotFailed());
                assertThat(marzMeters(shared)).as("a second context leaves them alone").isEqualTo(own);
            });
            assertThat(marzMeters(shared)).isEmpty();
        }
    }

    private static double pending(MeterRegistry registry, String transport) {
        return registry.get("marz.source.pending").tags("transport", transport).gauge().value();
    }

    /** What an application publishes under one of the names. */
    private static Meter applicationMeter(MeterRegistry registry, String kind) {
        return kind.equals("gauge")
                ? Gauge.builder("marz.source.pending", () -> 42).tag("transport", "http").register(registry)
                : Counter.builder("marz.source.pending").tag("transport", "http").register(registry);
    }

    @ParameterizedTest
    @ValueSource(strings = {"gauge", "counter"})
    @DisplayName("a meter of the application is neither used nor removed, and another registry gets all meters")
    void applicationMeterStays(String kind) {
        SimpleMeterRegistry used = new SimpleMeterRegistry();
        SimpleMeterRegistry free = new SimpleMeterRegistry();
        Meter own = applicationMeter(used, kind);
        for (int i = 0; i < 2; i++) {
            runner.withBean("used", MeterRegistry.class, () -> used, d -> d.setDestroyMethodName(""))
                    .withBean("free", MeterRegistry.class, () -> free, d -> d.setDestroyMethodName("")).run(context -> {
                        assertThat(context).hasNotFailed();
                        assertThat(used.getMeters()).containsExactly(own);
                        assertThat(marzMeters(free)).hasSize(24);
                        assertThat(pending(free, "http")).isZero();
                    });
            assertThat(used.getMeters()).containsExactly(own);
            assertThat(marzMeters(free)).isEmpty();
        }
        used.remove(own);
        runner.withBean("used", MeterRegistry.class, () -> used, d -> d.setDestroyMethodName(""))
                .run(context -> assertThat(marzMeters(used)).hasSize(24));
    }

    @Test
    @DisplayName("a meter of the application is also found in a part of a composite registry, and with other names from a filter")
    void applicationMeterStaysBehindCompositeAndFilter() {
        SimpleMeterRegistry part = new SimpleMeterRegistry();
        part.config().commonTags("region", "a");
        Meter inPart = applicationMeter(part, "gauge");
        CompositeMeterRegistry composite = new CompositeMeterRegistry(Clock.SYSTEM, List.of(part));

        SimpleMeterRegistry renaming = new SimpleMeterRegistry();
        renaming.config().meterFilter(new MeterFilter() {
            @Override public Meter.Id map(Meter.Id id) { return id.withName("app." + id.getName()); }
        });
        Meter renamed = applicationMeter(renaming, "gauge");

        for (MeterRegistry registry : List.of(composite, renaming)) {
            runner.withBean("registry", MeterRegistry.class, () -> registry, d -> d.setDestroyMethodName(""))
                    .run(context -> assertThat(context).hasNotFailed());
        }
        assertThat(composite.getMeters()).isEmpty();
        assertThat(part.getMeters()).containsExactly(inPart);
        assertThat(renaming.getMeters()).containsExactly(renamed);
    }

    /** Another name or other tags for the config source meters. */
    private static MeterFilter filter(String kind) {
        return switch (kind) {
            case "tag" -> MeterFilter.renameTag("marz.source", "transport", "app_transport");
            case "prefix" -> new MeterFilter() {
                @Override public Meter.Id map(Meter.Id id) { return id.getName().startsWith("marz.") ? id.withName("app." + id.getName()) : id; }
            };
            default -> new MeterFilter() {
                @Override public Meter.Id map(Meter.Id id) { return id.getName().equals("marz.source.pending") ? id.withName("settings.waiting") : id; }
            };
        };
    }

    private ApplicationContextRunner sharing(MeterRegistry registry) {
        return runner.withBean("registry", MeterRegistry.class, () -> registry, d -> d.setDestroyMethodName(""));
    }

    @ParameterizedTest
    @CsvSource({"tag,counter", "tag,gauge", "prefix,counter", "prefix,gauge", "name,counter", "name,gauge"})
    @DisplayName("a filter that changes names or tags does not hide a meter of the application, also not in a part of a composite registry")
    void applicationMeterStaysBehindFilter(String filter, String kind) {
        for (boolean composite : new boolean[] {false, true}) {
            SimpleMeterRegistry filtered = new SimpleMeterRegistry();
            filtered.config().meterFilter(filter(filter));
            Meter own = applicationMeter(filtered, kind);
            if (own instanceof Counter counter) counter.increment(42);
            SimpleMeterRegistry first = new SimpleMeterRegistry();
            SimpleMeterRegistry last = new SimpleMeterRegistry();
            MeterRegistry registry = composite ? new CompositeMeterRegistry(Clock.SYSTEM, List.of(first, filtered, last)) : filtered;
            sharing(registry).run(context -> {
                assertThat(context).hasNotFailed().hasSingleBean(SourceMetrics.class);
                assertOnly(filtered, own);
                assertThat(first.getMeters()).isEmpty();
                assertThat(last.getMeters()).isEmpty();
            });
            assertOnly(filtered, own);
            assertThat(own.measure().iterator().next().getValue()).isEqualTo(42);
            if (composite) assertThat(registry.getMeters()).isEmpty();
        }
    }

    /** Meters are equal if their names and tags are, so this compares the instances. */
    private static void assertOnly(MeterRegistry registry, Meter meter) {
        assertThat(registry.getMeters()).singleElement().isSameAs(meter);
    }

    @ParameterizedTest
    @ValueSource(strings = {"tag", "prefix", "name"})
    @DisplayName("with a filter in a composite registry or in its parts, all meters are published and removed")
    void filtersWithoutApplicationMeter(String kind) {
        for (int filtered = 0; filtered < 3; filtered++) {
            SimpleMeterRegistry first = new SimpleMeterRegistry();
            SimpleMeterRegistry second = new SimpleMeterRegistry();
            CompositeMeterRegistry inner = new CompositeMeterRegistry(Clock.SYSTEM, List.of(second));
            CompositeMeterRegistry registry = new CompositeMeterRegistry(Clock.SYSTEM, List.of(first, inner));
            if (filtered != 0) registry.config().meterFilter(filter(kind));
            if (filtered != 1) second.config().meterFilter(filter(kind));
            for (int i = 0; i < 2; i++) {
                sharing(registry).run(context -> {
                    assertThat(registry.getMeters()).hasSize(24);
                    assertThat(first.getMeters()).hasSize(24);
                    assertThat(second.getMeters()).hasSize(24);
                });
                assertThat(registry.getMeters()).isEmpty();
                assertThat(first.getMeters()).isEmpty();
                assertThat(second.getMeters()).isEmpty();
            }
        }
    }

    @Test
    @DisplayName("a registry that denies the meters does not keep the others from getting them")
    void deniedMeters() {
        SimpleMeterRegistry denying = new SimpleMeterRegistry();
        denying.config().meterFilter(MeterFilter.denyNameStartsWith("marz"));
        SimpleMeterRegistry other = new SimpleMeterRegistry();
        sharing(new CompositeMeterRegistry(Clock.SYSTEM, List.of(denying, other))).run(context -> {
            assertThat(denying.getMeters()).isEmpty();
            assertThat(other.getMeters()).hasSize(24);
        });
        assertThat(other.getMeters()).isEmpty();

        CompositeMeterRegistry denyingComposite = new CompositeMeterRegistry(Clock.SYSTEM, List.of(other));
        denyingComposite.config().meterFilter(MeterFilter.denyNameStartsWith("marz"));
        sharing(denyingComposite).run(context -> {
            assertThat(denyingComposite.getMeters()).isEmpty();
            assertThat(other.getMeters()).isEmpty();
        });
    }

    @ParameterizedTest(name = "composite: {0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("a meter with which the application has replaced one of these meters stays when the context is closed")
    void replacementStays(boolean composite) {
        SimpleMeterRegistry part = new SimpleMeterRegistry();
        SimpleMeterRegistry sibling = new SimpleMeterRegistry();
        CompositeMeterRegistry parent = new CompositeMeterRegistry(Clock.SYSTEM, List.of(part, sibling));
        Meter[] replacement = new Meter[1];
        sharing(composite ? parent : part).run(context -> {
            assertThat(part.getMeters()).hasSize(24);
            Gauge original = part.get("marz.source.pending").tag("transport", "http").gauge();
            part.remove(original);
            replacement[0] = applicationMeter(part, "gauge");
            assertThat(replacement[0]).isNotSameAs(original);
        });
        assertOnly(part, replacement[0]);
        assertThat(pending(part, "http")).isEqualTo(42);
        assertThat(sibling.getMeters()).isEmpty();
        // Removing this one would remove the replacement too.
        assertThat(parent.getMeters()).hasSize(composite ? 1 : 0);
    }

    @Test
    @DisplayName("a replacement in the composite registry itself stays, also in its parts")
    void replacementInCompositeStays() {
        SimpleMeterRegistry part = new SimpleMeterRegistry();
        CompositeMeterRegistry parent = new CompositeMeterRegistry(Clock.SYSTEM, List.of(part));
        Meter[] replacement = new Meter[1];
        sharing(parent).run(context -> {
            parent.remove(parent.get("marz.source.pending").tag("transport", "http").gauge());
            replacement[0] = applicationMeter(parent, "gauge");
        });
        assertOnly(parent, replacement[0]);
        assertThat(part.getMeters()).hasSize(1);
        assertThat(pending(part, "http")).isEqualTo(42);
    }

    @Test
    @DisplayName("a registry that joins the composite later, or lost a meter, has none of the meters after the context is closed")
    void partsThatChange() {
        SimpleMeterRegistry part = new SimpleMeterRegistry();
        SimpleMeterRegistry later = new SimpleMeterRegistry();
        CompositeMeterRegistry parent = new CompositeMeterRegistry(Clock.SYSTEM, List.of(part));
        sharing(parent).run(context -> {
            parent.add(later);
            assertThat(later.getMeters()).hasSize(24);
            part.remove(part.get("marz.source.pending").tag("transport", "http").gauge());
        });
        assertThat(parent.getMeters()).isEmpty();
        assertThat(part.getMeters()).isEmpty();
        assertThat(later.getMeters()).isEmpty();

        SimpleMeterRegistry foreign = new SimpleMeterRegistry();
        Meter own = applicationMeter(foreign, "gauge");
        sharing(parent).run(context -> parent.add(foreign));
        assertOnly(foreign, own);
    }

    @Test
    @DisplayName("if a composite registry with a filter fails, its parts keep no meter")
    void failingCompositeWithFilter() {
        SimpleMeterRegistry part = new SimpleMeterRegistry();
        CompositeMeterRegistry parent = new CompositeMeterRegistry(Clock.SYSTEM, List.of(part));
        parent.config().meterFilter(filter("prefix"));
        AtomicInteger added = new AtomicInteger();
        parent.config().onMeterAdded(meter -> { if (added.incrementAndGet() == 4) throw new IllegalStateException("synthetic"); });
        sharing(parent).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(parent.getMeters()).isEmpty();
            assertThat(part.getMeters()).isEmpty();
        });
    }

    @ParameterizedTest(name = "composite: {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("if one meter cannot be added or removed, all others are removed, and the next context publishes its own")
    void failureDuringRegistrationOrRemoval(boolean composite) {
        SimpleMeterRegistry first = new SimpleMeterRegistry();
        SimpleMeterRegistry second = new SimpleMeterRegistry();
        AtomicInteger added = new AtomicInteger();
        AtomicInteger removed = new AtomicInteger();
        (composite ? second : first).config()
                .onMeterAdded(meter -> { if (added.incrementAndGet() == 4) throw new IllegalStateException("synthetic"); })
                .onMeterRemoved(meter -> { if (removed.incrementAndGet() == 5) throw new IllegalStateException("synthetic"); });
        MeterRegistry registry = composite ? new CompositeMeterRegistry(Clock.SYSTEM, List.of(first, second)) : first;
        Counter other = Counter.builder("other").register(first);
        added.set(0);
        ApplicationContextRunner sharing = runner.withBean("registry", MeterRegistry.class, () -> registry, d -> d.setDestroyMethodName(""));

        sharing.run(context -> {
            assertThat(context).as("the fourth meter cannot be added").hasNotFailed();
            assertThat(marzMeters(registry)).isEmpty();
            assertThat(marzMeters(first)).isEmpty();
            assertThat(marzMeters(second)).isEmpty();
        });
        for (int i = 0; i < 2; i++) {
            sharing.run(context -> {
                assertThat(marzMeters(registry)).hasSize(24);
                assertThat(checks(registry, "valid")).as("of this context").isPositive();
            });
            assertThat(removed.get()).as("a removal has failed").isGreaterThanOrEqualTo(5);
            assertThat(marzMeters(registry)).isEmpty();
            assertThat(marzMeters(first)).isEmpty();
            assertThat(marzMeters(second)).isEmpty();
        }
        assertThat(first.getMeters()).containsExactly(other);
    }

    @Test
    @DisplayName("with a running watcher, an undone change reaches the field that had accepted it, and the meters say so")
    void undoneChangeWithWatcher() throws Exception {
        Files.writeString(file, "object-marker: '{\"value\": 4}'\nother: 4\n");
        runner.withBean(SimpleMeterRegistry.class).withPropertyValues("marz.health.enabled=true").run(context -> {
            MeterRegistry registry = context.getBean(MeterRegistry.class);
            HealthIndicator health = context.getBean(HealthIndicator.class);
            Settings settings = context.getBean(Settings.class);
            double loaded = checks(registry, "valid");
            Awaitility.await().atMost(30, TimeUnit.SECONDS).until(() -> checks(registry, "valid") > loaded || loaded > 1);
            Limit.failing = settings.sameObject;
            try {
                replace("object-marker: '{\"value\": 5}'\nother: 5\n");
                Awaitility.await().atMost(30, TimeUnit.SECONDS).until(() -> updates(registry, "partial") == 1);
                assertThat(List.of(settings.object.value, settings.sameObject.value, settings.other)).containsExactly(5, 4, 5);
                assertThat(gauge(registry, "marz.source.pending")).isEqualTo(1);
                assertThat(health.health().getStatus()).isEqualTo(SourceHealthIndicator.DEGRADED);
                assertThat(detail(health.health(), "lastChange")).isNotNull();
            } finally {
                Limit.failing = null;
            }
            replace("object-marker: '{\"value\": 4}'\nother: 4\n");
            Awaitility.await().atMost(30, TimeUnit.SECONDS).until(() -> gauge(registry, "marz.source.pending") == 0);
            assertThat(List.of(settings.object.value, settings.sameObject.value, settings.other)).containsExactly(4, 4, 4);
            assertThat(updates(registry, "partial")).isEqualTo(1);
            assertThat(health.health().getStatus()).isEqualTo(Status.UP);
        });
    }

    /** Replace the file at once, so that the watcher never sees a part of it. */
    private void replace(String content) throws IOException {
        Files.move(Files.writeString(dir.resolve("next.yml"), content), file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    @Test
    @DisplayName("a registry that fails neither stops the startup nor the updates")
    void failingRegistry() {
        MeterRegistry failing = new SimpleMeterRegistry();
        failing.config().onMeterAdded(meter -> { throw new IllegalStateException("synthetic"); });
        runner.withBean("registry", MeterRegistry.class, () -> failing).run(context -> {
            assertThat(context).hasNotFailed();
            stopWatching(context);
            Files.writeString(file, "limit: 9\nother: 1\n");
            check(context);
            assertThat(context.getBean(Settings.class).narrow).isEqualTo(9);
        });
    }

    @Test
    @DisplayName("several registries: the primary one is used, or all of them if there is none")
    void severalRegistries() {
        SimpleMeterRegistry first = new SimpleMeterRegistry();
        SimpleMeterRegistry second = new SimpleMeterRegistry();
        ApplicationContextRunner both = runner.withBean("first", MeterRegistry.class, () -> first, d -> d.setDestroyMethodName(""))
                .withBean("second", MeterRegistry.class, () -> second, d -> d.setDestroyMethodName(""));
        both.run(context -> {
            assertThat(marzMeters(first)).hasSize(24);
            assertThat(marzMeters(second)).hasSize(24);
        });
        both.withBean("all", CompositeMeterRegistry.class, CompositeMeterRegistry::new, d -> d.setPrimary(true)).run(context -> {
            assertThat(marzMeters(context.getBean("all", MeterRegistry.class))).hasSize(24);
            assertThat(marzMeters(first)).isEmpty();
        });
    }

    @Test
    @DisplayName("health is off by default; metrics are on, also with lazy beans, and can be switched off")
    void conditions() {
        ApplicationContextRunner withRegistry = runner.withBean(SimpleMeterRegistry.class);
        withRegistry.withInitializer(c -> c.addBeanFactoryPostProcessor(new LazyInitializationBeanFactoryPostProcessor())).run(context -> {
            assertThat(context).doesNotHaveBean(SourceHealthIndicator.class);
            assertThat(marzMeters(context.getBean(MeterRegistry.class))).isNotEmpty();
        });
        withRegistry.withPropertyValues("marz.metrics.enabled=false").run(context -> {
            assertThat(context).hasNotFailed().doesNotHaveBean(SourceMetrics.class);
            assertThat(marzMeters(context.getBean(MeterRegistry.class))).isEmpty();
        });
        withRegistry.withPropertyValues("marz.enabled=false", "marz.health.enabled=true").run(context ->
                assertThat(context).hasNotFailed().doesNotHaveBean(SourceMetrics.class).doesNotHaveBean(SourceHealthIndicator.class));
        runner.run(context -> assertThat(context).as("no registry").hasNotFailed());
        runner.withPropertyValues("marz.health.enabled=true")
                .withClassLoader(new FilteredClassLoader("io.micrometer", "org.springframework.boot.actuate"))
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean("marzSourceMetrics")
                        .doesNotHaveBean("marzSourcesHealthIndicator"));
    }

    private static Object detail(Health health, String name) {
        return ((Map<?, ?>) health.getDetails().get("file-1")).get(name);
    }

    @Test
    @DisplayName("health tells a failing source and a pending setting, without affecting the overall status")
    void health() {
        runner.withPropertyValues("marz.health.enabled=true").run(context -> {
            stopWatching(context);
            HealthIndicator indicator = context.getBean("marzSourcesHealthIndicator", HealthIndicator.class);
            Health healthy = indicator.health();
            assertThat(healthy.getStatus()).isEqualTo(Status.UP);
            assertThat(detail(healthy, "lastSuccess")).isNotNull();
            assertThat(detail(healthy, "lastChange")).isNull();

            Files.writeString(file, "value-marker: [");
            check(context);
            Health failing = indicator.health();
            assertThat(failing.getStatus()).isEqualTo(SourceHealthIndicator.DEGRADED);
            assertThat(detail(failing, "failure")).isEqualTo("INVALID");
            assertThat(detail(failing, "consecutiveFailures")).isEqualTo(1);
            assertThat(failing.toString()).doesNotContain("marker", "a.yml", dir.toString());

            Files.writeString(file, "limit: 50\nother: 1\n");
            check(context);
            Health pending = indicator.health();
            assertThat(pending.getStatus()).isEqualTo(SourceHealthIndicator.DEGRADED);
            assertThat(detail(pending, "failure")).isNull();
            assertThat(detail(pending, "pendingSettings")).isEqualTo(1);
            assertThat(detail(pending, "lastChange")).isNotNull();

            assertThat(new SimpleStatusAggregator().getAggregateStatus(Set.of(Status.UP, pending.getStatus()))).isEqualTo(Status.UP);
        });
    }
}
