package com.mymarz.autoconfigure;

import com.mymarz.source.HttpSourceOptions;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for the MARZ Spring Boot auto-configuration.
 *
 * <p>All properties are under the {@code marz} prefix:</p>
 * <pre>
 * marz:
 *   enabled: true
 *   safety-net-interval-ms: 60000
 *   default-source: file:///etc/myapp/config.yml
 *   write-back-enabled: false
 *   http:
 *     max-response-bytes: 1048576
 *     https-only: false
 *     allow-loopback-http: false
 *   health:
 *     enabled: false
 *   metrics:
 *     enabled: true
 *   platform:
 *     api-key: marz_sk_xxxxx
 *     endpoint: wss://api.mymarz.com/agent
 *     environment: production
 *     heartbeat-interval-ms: 30000
 *     reconnect-max-delay-ms: 60000
 *     override-local-sources: false
 * </pre>
 *
 * @since 1.0.0
 */
@ConfigurationProperties(prefix = "marz")
public class MarzProperties {

    /** Master switch — set to {@code false} to disable all MARZ processing. */
    private boolean enabled = true;

    /**
     * How often HTTP sources are polled, in milliseconds. Default: 60000ms (60s). Minimum:
     * 500ms; the poll runs on whole seconds, at least 1s. File sources use a fixed backup
     * check and ignore this setting: 60s when watching, 30s when watching is unavailable.
     */
    private long safetyNetIntervalMs = 60_000L;

    /**
     * Default source URI used when a {@code @Marz} annotation does not specify a source.
     * Set this to a file or HTTP URI to enable source-based initial value resolution
     * before the platform agent connects.
     */
    private String defaultSource;

    /**
     * Whether MARZ may change local config files: add missing keys with their declared
     * default at startup, and save values accepted from the platform. Sensitive settings are
     * never written. Off by default, so config files are read-only inputs.
     */
    private boolean writeBackEnabled = false;

    /** Limits for HTTP(S) config sources. */
    private Http http = new Http();

    /** The health indicator for config sources. */
    private Health health = new Health();

    /** The metrics for config sources. */
    private Metrics metrics = new Metrics();

    /** Platform connection configuration. */
    private Platform platform = new Platform();

    // ─── Getters / Setters ──────────────────────────────────────────

    /** @return whether MARZ processing is enabled */
    public boolean isEnabled() { return enabled; }

    /** @param enabled {@code false} to disable all MARZ processing */
    public void setEnabled(boolean enabled) { this.enabled = enabled; }

    /** @return HTTP poll interval in milliseconds */
    public long getSafetyNetIntervalMs() { return safetyNetIntervalMs; }

    /**
     * Set the safety-net interval. Values below 500ms are clamped to 500ms.
     * @param safetyNetIntervalMs interval in milliseconds
     */
    public void setSafetyNetIntervalMs(long safetyNetIntervalMs) {
        this.safetyNetIntervalMs = Math.max(500L, safetyNetIntervalMs);
    }

    /** @return default source URI, or {@code null} if not configured */
    public String getDefaultSource() { return defaultSource; }

    /** @param defaultSource fallback source URI for fields using platform://marz */
    public void setDefaultSource(String defaultSource) { this.defaultSource = defaultSource; }

    /** @return whether MARZ may change local config files */
    public boolean isWriteBackEnabled() { return writeBackEnabled; }

    /** @param writeBackEnabled {@code true} to let MARZ change local config files */
    public void setWriteBackEnabled(boolean writeBackEnabled) { this.writeBackEnabled = writeBackEnabled; }

    /** @return limits for HTTP(S) config sources */
    public Http getHttp() { return http; }

    /** @param http limits for HTTP(S) config sources */
    public void setHttp(Http http) { this.http = http; }

    /** @return the settings of the health indicator for config sources */
    public Health getHealth() { return health; }

    /** @param health the settings of the health indicator for config sources */
    public void setHealth(Health health) { this.health = health; }

    /** @return the settings of the metrics for config sources */
    public Metrics getMetrics() { return metrics; }

    /** @param metrics the settings of the metrics for config sources */
    public void setMetrics(Metrics metrics) { this.metrics = metrics; }

    /** @return platform connection configuration */
    public Platform getPlatform() { return platform; }

    /** @param platform platform connection configuration */
    public void setPlatform(Platform platform) { this.platform = platform; }

    // ═══════════════════════════════════════════════════════════════════
    // HTTP SOURCES
    // ═══════════════════════════════════════════════════════════════════

    /** Limits for HTTP(S) config sources. They do not apply to the platform connection. */
    public static class Http {

        /**
         * The size of the largest response that is accepted, in bytes. A larger one is
         * handled like a failed request. Default: 1048576 (1 MiB).
         */
        private int maxResponseBytes = HttpSourceOptions.DEFAULT_MAX_RESPONSE_BYTES;

        /**
         * Whether to refuse plain HTTP. A field or default source with an {@code http://}
         * URL then stops the startup, before any request is sent.
         */
        private boolean httpsOnly = false;

        /**
         * Whether to accept plain HTTP to {@code localhost} and loopback addresses although
         * {@code https-only} is set. Meant for development.
         */
        private boolean allowLoopbackHttp = false;

        /** @return the size of the largest accepted response, in bytes */
        public int getMaxResponseBytes() { return maxResponseBytes; }

        /**
         * @param maxResponseBytes the size of the largest accepted response, in bytes
         * @throws IllegalArgumentException if it is not positive
         */
        public void setMaxResponseBytes(int maxResponseBytes) {
            if (maxResponseBytes <= 0) {
                throw new IllegalArgumentException("marz.http.max-response-bytes must be greater than 0");
            }
            this.maxResponseBytes = maxResponseBytes;
        }

        /** @return whether plain HTTP is refused */
        public boolean isHttpsOnly() { return httpsOnly; }

        /** @param httpsOnly {@code true} to refuse plain HTTP */
        public void setHttpsOnly(boolean httpsOnly) { this.httpsOnly = httpsOnly; }

        /** @return whether plain HTTP to this machine is accepted in any case */
        public boolean isAllowLoopbackHttp() { return allowLoopbackHttp; }

        /** @param allowLoopbackHttp {@code true} to accept plain HTTP to this machine in any case */
        public void setAllowLoopbackHttp(boolean allowLoopbackHttp) { this.allowLoopbackHttp = allowLoopbackHttp; }

        HttpSourceOptions toOptions() {
            return new HttpSourceOptions(maxResponseBytes, httpsOnly, allowLoopbackHttp);
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // HEALTH AND METRICS
    // ═══════════════════════════════════════════════════════════════════

    /** The health indicator for config sources. Needs Actuator. */
    public static class Health {

        /** Whether to add {@code marzSources} to the health of the application. */
        private boolean enabled = false;

        /** @return whether the health indicator is enabled */
        public boolean isEnabled() { return enabled; }

        /** @param enabled {@code true} to add the health indicator */
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
    }

    /** The metrics for config sources. Need a Micrometer {@code MeterRegistry} bean. */
    public static class Metrics {

        /** Whether to publish the {@code marz.source.*} meters if there is a registry. */
        private boolean enabled = true;

        /** @return whether the metrics are enabled */
        public boolean isEnabled() { return enabled; }

        /** @param enabled {@code false} to publish no metrics */
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
    }

    // ═══════════════════════════════════════════════════════════════════
    // PLATFORM NESTED CONFIG (KAN-48)
    // ═══════════════════════════════════════════════════════════════════

    /**
     * MARZ Platform connection properties.
     *
     * <p>The platform agent only activates when {@code marz.platform.api-key}
     * is set. Without it, MARZ operates in standalone mode with file-based
     * and HTTP config sources only.</p>
     */
    public static class Platform {

        /**
         * Platform API key. The agent only activates when this is set.
         * Obtain from the MARZ Platform dashboard → Settings → API Keys.
         */
        private String apiKey;

        /** Platform WebSocket endpoint. */
        private String endpoint = "wss://api.mymarz.com/agent";

        /**
         * Environment label (e.g., "production", "staging", "dev").
         * Falls back to {@code spring.profiles.active} if not set.
         */
        private String environment;

        /**
         * Heartbeat interval in milliseconds. The agent sends a heartbeat
         * with current field values at this interval. Minimum: 5000ms.
         */
        private long heartbeatIntervalMs = 30_000L;

        /**
         * Maximum reconnect backoff delay in milliseconds.
         * Reconnect uses exponential backoff: 5s → 10s → 20s → ... → cap at this value.
         */
        private long reconnectMaxDelayMs = 60_000L;

        /**
         * Whether the platform may change fields bound to a file, classpath or HTTP source.
         * Off by default: the platform changes only fields declared with a platform source.
         */
        private boolean overrideLocalSources = false;

        // ── Getters / Setters ───────────────────────────────────────

        /** @return platform API key, or {@code null} if not configured */
        public String getApiKey() { return apiKey; }

        /** @param apiKey platform API key */
        public void setApiKey(String apiKey) { this.apiKey = apiKey; }

        /** @return platform WebSocket endpoint */
        public String getEndpoint() { return endpoint; }

        /** @param endpoint platform WebSocket endpoint */
        public void setEndpoint(String endpoint) { this.endpoint = endpoint; }

        /** @return environment label, or {@code null} */
        public String getEnvironment() { return environment; }

        /** @param environment environment label */
        public void setEnvironment(String environment) { this.environment = environment; }

        /** @return heartbeat interval in milliseconds */
        public long getHeartbeatIntervalMs() { return heartbeatIntervalMs; }

        /**
         * Set the heartbeat interval. Values below 5000ms are clamped to 5000ms.
         * @param heartbeatIntervalMs heartbeat interval in milliseconds
         */
        public void setHeartbeatIntervalMs(long heartbeatIntervalMs) {
            this.heartbeatIntervalMs = Math.max(5_000L, heartbeatIntervalMs);
        }

        /** @return maximum reconnect backoff delay in milliseconds */
        public long getReconnectMaxDelayMs() { return reconnectMaxDelayMs; }

        /** @param reconnectMaxDelayMs maximum reconnect backoff delay */
        public void setReconnectMaxDelayMs(long reconnectMaxDelayMs) {
            this.reconnectMaxDelayMs = reconnectMaxDelayMs;
        }

        /** @return whether the platform may change fields bound to local sources */
        public boolean isOverrideLocalSources() { return overrideLocalSources; }

        /** @param overrideLocalSources {@code true} to let the platform change fields bound to local sources */
        public void setOverrideLocalSources(boolean overrideLocalSources) {
            this.overrideLocalSources = overrideLocalSources;
        }
    }
}
