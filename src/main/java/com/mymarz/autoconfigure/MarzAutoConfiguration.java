package com.mymarz.autoconfigure;

import com.mymarz.core.ConfigSourceResolver;
import com.mymarz.core.MarzBeanPostProcessor;
import com.mymarz.core.MarzRegistry;
import com.mymarz.core.SelfRegistrar;
import com.mymarz.core.SourceStrategyResolver;
import com.mymarz.observability.SourceHealthIndicator;
import com.mymarz.observability.SourceMetrics;
import com.mymarz.platform.PlatformAgent;
import com.mymarz.platform.PlatformHealthIndicator;
import com.mymarz.platform.PlatformMessageHandler;
import com.mymarz.platform.ConfigUpdateHandler;
import com.mymarz.platform.RegistrationHandler;
import com.mymarz.source.ConfigFormatParser;
import com.mymarz.type.TypeCoercer;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.env.Environment;

import java.util.List;

/**
 * Creates the MARZ beans of an application, unless {@code marz.enabled} is {@code false}. An application can
 * replace most of them with a bean of its own.
 */
@AutoConfiguration
@ConditionalOnProperty(prefix = "marz", name = "enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(MarzProperties.class)
public class MarzAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(MarzAutoConfiguration.class);

    @Bean @ConditionalOnMissingBean
    public TypeCoercer typeCoercer() { return new TypeCoercer(); }

    @Bean @ConditionalOnMissingBean
    public MarzRegistry marzRegistry(ApplicationEventPublisher pub, TypeCoercer coercer) {
        return new MarzRegistry(pub, coercer);
    }

    @Bean @ConditionalOnMissingBean
    public ConfigFormatParser configFormatParser() { return new ConfigFormatParser(); }

    @Bean @ConditionalOnMissingBean
    public SourceStrategyResolver sourceStrategyResolver() { return new SourceStrategyResolver(); }

    @Bean @ConditionalOnMissingBean
    public ConfigSourceResolver configSourceResolver(ConfigFormatParser parser, MarzRegistry registry,
                                                      SourceStrategyResolver strategyResolver,
                                                      MarzProperties properties) {
        return new ConfigSourceResolver(parser, registry, strategyResolver,
                properties.getDefaultSource(), properties.getSafetyNetIntervalMs(), properties.getHttp().toOptions());
    }

    @Bean @ConditionalOnMissingBean
    public SelfRegistrar selfRegistrar(MarzProperties properties) {
        return new SelfRegistrar(properties.isWriteBackEnabled());
    }

    @Bean
    public static MarzBeanPostProcessor marzBeanPostProcessor(
            MarzRegistry registry, TypeCoercer coercer,
            ConfigSourceResolver sourceResolver, SelfRegistrar selfRegistrar) {
        return new MarzBeanPostProcessor(registry, coercer, sourceResolver, selfRegistrar);
    }

    @Bean
    public SmartLifecycle marzSourceLifecycle(ConfigSourceResolver sourceResolver,
                                              MarzRegistry registry,
                                              SelfRegistrar selfRegistrar) {
        return new SmartLifecycle() {
            private volatile boolean running = false;
            @Override public void start() {
                sourceResolver.startAll();
                selfRegistrar.writeAll();
                log.info("MARZ started: {} key(s), {} binding(s)",
                        registry.getRegisteredKeyCount(), registry.getTotalBindingCount());
                running = true;
            }
            @Override public void stop() { sourceResolver.stopAll(); running = false; }
            @Override public boolean isRunning() { return running; }
            @Override public int getPhase() { return Integer.MAX_VALUE - 1; }
        };
    }

    // ═══════════════════════════════════════════════════════════════════
    // HEALTH AND METRICS OF THE SOURCES
    // Each in its own class, for the reason given at PlatformHealthConfiguration
    // ═══════════════════════════════════════════════════════════════════

    /** Not enabled by default, because it adds an entry to the health of the application. */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "org.springframework.boot.actuate.health.HealthIndicator")
    @ConditionalOnProperty(prefix = "marz.health", name = "enabled", havingValue = "true")
    static class SourceHealthConfiguration {

        @Bean
        @ConditionalOnMissingBean
        SourceHealthIndicator marzSourcesHealthIndicator(ConfigSourceResolver sourceResolver) {
            return new SourceHealthIndicator(sourceResolver);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "io.micrometer.core.instrument.MeterRegistry")
    @ConditionalOnProperty(prefix = "marz.metrics", name = "enabled", havingValue = "true", matchIfMissing = true)
    static class SourceMetricsConfiguration {

        /**
         * Uses the primary registry, which forwards to the others if Actuator created it. Without a primary one,
         * uses all of them. Nothing refers to this bean, so it must not be lazy.
         */
        @Bean
        @Lazy(false)
        @ConditionalOnMissingBean
        SourceMetrics marzSourceMetrics(ConfigSourceResolver sourceResolver, ObjectProvider<MeterRegistry> registries) {
            return new SourceMetrics(sourceResolver, () -> {
                MeterRegistry registry = registries.getIfUnique();
                return registry != null ? List.of(registry) : registries.orderedStream().toList();
            });
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // PLATFORM AGENT (experimental, conditional on marz.platform.api-key)
    // ═══════════════════════════════════════════════════════════════════

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(prefix = "marz.platform", name = "api-key")
    static class PlatformConfiguration {

        /** The handlers need the agent, so the agent looks them up when it starts. */
        @Bean
        @ConditionalOnMissingBean
        PlatformAgent platformAgent(MarzProperties properties, ObjectProvider<PlatformMessageHandler> handlers) {
            return new PlatformAgent(properties.getPlatform(), () -> handlers.orderedStream().toList());
        }

        @Bean
        @ConditionalOnMissingBean
        RegistrationHandler registrationHandler(MarzRegistry registry, PlatformAgent agent,
                                                MarzProperties properties, Environment env) {
            String appName = env.getProperty("spring.application.name", "unknown");
            String environment = properties.getPlatform().getEnvironment();
            if (environment == null || environment.isEmpty()) {
                String[] profiles = env.getActiveProfiles();
                environment = profiles.length > 0 ? profiles[0] : "default";
            }
            return new RegistrationHandler(registry, agent, properties.getPlatform(), appName, environment);
        }

        @Bean
        @ConditionalOnMissingBean
        ConfigUpdateHandler configUpdateHandler(MarzRegistry registry, PlatformAgent agent,
                                                MarzProperties properties,
                                                RegistrationHandler registrationHandler) {
            return new ConfigUpdateHandler(registry, agent,
                    properties.getPlatform().getApiKey(), registrationHandler.getInstanceId(),
                    properties.getPlatform().isOverrideLocalSources(), properties.isWriteBackEnabled());
        }

        @Bean
        SmartLifecycle marzPlatformLifecycle(PlatformAgent agent) {
            return new SmartLifecycle() {
                private volatile boolean running = false;
                @Override public void start() { agent.start(); running = true; }
                @Override public void stop() { agent.stop(); running = false; }
                @Override public boolean isRunning() { return running; }
                @Override public int getPhase() { return Integer.MAX_VALUE; }
            };
        }
    }

    /**
     * Kept in its own class because {@link PlatformHealthIndicator} implements an Actuator
     * interface. Spring inspects every method signature of a configuration class it loads, so
     * naming that type anywhere else breaks startup for applications without Actuator.
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "org.springframework.boot.actuate.health.HealthIndicator")
    @ConditionalOnProperty(prefix = "marz.platform", name = "api-key")
    static class PlatformHealthConfiguration {

        @Bean
        @ConditionalOnMissingBean
        PlatformHealthIndicator platformHealthIndicator(PlatformAgent agent, MarzProperties properties) {
            return new PlatformHealthIndicator(agent, properties.getPlatform().getEndpoint());
        }
    }
}
