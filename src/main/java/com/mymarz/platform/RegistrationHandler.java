package com.mymarz.platform;

import com.mymarz.autoconfigure.MarzProperties;
import com.mymarz.core.FieldBinding;
import com.mymarz.core.MarzRegistry;
import com.mymarz.core.Redaction;
import com.mymarz.core.SettingState;
import com.mymarz.core.SourceIds;
import com.mymarz.platform.MessageJson.UnsupportedValueException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetAddress;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

/**
 * Handles REGISTER and HEARTBEAT message flows with the MARZ Platform.
 *
 * <p>On connect/reconnect: sends a REGISTER payload with instance metadata
 * and all {@code @Marz} field bindings. Heartbeat runs on a scheduled
 * interval with current volatile field values.</p>
 *
 * <p>Per ADR-004: sensitive values are masked in both payloads.</p>
 *
 * <p>If the fields of a setting do not hold one common value, no value is reported for it. Instead,
 * {@code agreement} says {@code MIXED} or {@code UNKNOWN}, see {@link SettingState.Agreement}: in the entry of the
 * setting in REGISTER, and in a map by key in HEARTBEAT. Without such fields, {@code agreement} is absent.
 * A sensitive setting always has the mask as its value, so only {@code agreement} tells its state.</p>
 *
 * <p>A value that JSON or UTF-8 cannot represent is left out too, so that it cannot stop the other settings from being
 * reported. {@code unsupported} says so: it is {@code true} in the entry of the setting in REGISTER, and a list of keys in
 * HEARTBEAT. It is absent if there is no such value.</p>
 *
 * <p>A setting whose key contains half of a surrogate pair is in neither message. UTF-8 cannot represent the key, and any
 * replacement could be the key of another setting.</p>
 *
 * @since 1.0.0
 */
public class RegistrationHandler implements PlatformMessageHandler {

    private static final Logger log = LoggerFactory.getLogger(RegistrationHandler.class);
    private static final String MASKED = Redaction.MASK;

    private final MarzRegistry registry;
    private final PlatformAgent agent;
    private final MarzProperties.Platform config;
    private final String appName;
    private final String environment;
    private final String instanceId;

    private ScheduledExecutorService heartbeatScheduler;
    /** The keys that the last message named as unsupported, so that each is logged once and not in every message. */
    private volatile Set<String> unsupportedKeys = Set.of();
    /** The keys that no message can contain. Each is logged once. */
    private final Set<String> unreportedKeys = ConcurrentHashMap.newKeySet();

    public RegistrationHandler(MarzRegistry registry, PlatformAgent agent,
                                MarzProperties.Platform config,
                                String appName, String environment) {
        this.registry = registry;
        this.agent = agent;
        this.config = config;
        this.appName = appName != null ? appName : "unknown";
        this.environment = environment != null ? environment : "default";
        this.instanceId = generateInstanceId();
    }

    @Override
    public void onConnect() {
        try {
            sendRegister();
        } finally {
            startHeartbeat(); // also if registering failed: the connection is open
        }
    }

    @Override
    public void onDisconnect() {
        stopHeartbeat();
    }

    @Override
    public String onMessage(String message) {
        // REGISTER/HEARTBEAT handler doesn't process inbound messages.
        // CONFIG_UPDATE and CONFIG_SYNC are handled by separate handlers (KAN-49, KAN-51).
        return null;
    }

    /**
     * @return the unique instance ID for this application instance
     */
    public String getInstanceId() {
        return instanceId;
    }

    // ═══════════════════════════════════════════════════════════════════
    // REGISTER
    // ═══════════════════════════════════════════════════════════════════

    void sendRegister() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", "REGISTER");
        payload.put("instanceId", instanceId);
        payload.put("appName", appName);
        payload.put("environment", environment);
        payload.put("appVersion", getAppVersion());
        payload.put("hostIp", getHostIp());
        payload.put("startupTimestamp", Instant.now().toString());
        payload.put("marzVersion", "1.0.0");

        // Collect all field bindings
        List<Map<String, Object>> fields = new ArrayList<>();
        Map<String, String> unsupported = new LinkedHashMap<>();
        registry.getSettingStates().forEach((id, state) -> {
            if (!hasReportableKey(id.key())) return;
            // Report the source as declared; the platform groups settings by it. If the fields declare it
            // differently, report the platform source, because it lets the platform change the setting.
            String declaredSource = registry.getBindings(id.key()).stream()
                    .filter(b -> b.sourceId().equals(id.sourceId()))
                    .map(FieldBinding::sourceUri)
                    .min(Comparator.comparing((String uri) -> !SourceIds.isPlatform(uri))
                            .thenComparing(Comparator.naturalOrder()))
                    .orElse(id.sourceId());
            Map<String, Object> fieldInfo = new LinkedHashMap<>();
            fieldInfo.put("key", id.key());
            fieldInfo.put("type", state.types().get(0));
            if (hasReportableValue(state)) {
                try {
                    fieldInfo.put("currentValue", reportedValue(state));
                } catch (UnsupportedValueException e) {
                    fieldInfo.put("unsupported", true);
                    unsupported.put(id.key(), e.getMessage());
                }
            }
            fieldInfo.put("sourceUri", Redaction.uri(declaredSource));
            fieldInfo.put("sensitive", state.sensitive());
            fieldInfo.put("bindingCount", state.bindingCount());
            if (!state.isAgreed()) fieldInfo.put("agreement", state.agreement().name());
            fields.add(fieldInfo);
        });
        payload.put("fields", fields);
        payload.put("fieldCount", fields.size());
        logUnsupported(unsupported);

        String json = MessageJson.write(payload);
        boolean sent = agent.send(json);

        if (sent) {
            log.info("REGISTER sent: instanceId={}, appName={}, environment={}, fields={}",
                    instanceId, appName, environment, fields.size());
        } else {
            log.warn("Failed to send REGISTER — agent not connected");
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // HEARTBEAT
    // ═══════════════════════════════════════════════════════════════════

    void startHeartbeat() {
        stopHeartbeat(); // Stop any existing scheduler

        long intervalMs = config.getHeartbeatIntervalMs();
        heartbeatScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "marz-heartbeat");
            t.setDaemon(true);
            return t;
        });

        heartbeatScheduler.scheduleAtFixedRate(
                this::tryHeartbeat,
                intervalMs,
                intervalMs,
                TimeUnit.MILLISECONDS
        );

        log.debug("Heartbeat started: every {}ms", intervalMs);
    }

    void stopHeartbeat() {
        if (heartbeatScheduler != null && !heartbeatScheduler.isShutdown()) {
            heartbeatScheduler.shutdown();
            try {
                if (!heartbeatScheduler.awaitTermination(2, TimeUnit.SECONDS)) {
                    heartbeatScheduler.shutdownNow();
                }
            } catch (InterruptedException e) {
                heartbeatScheduler.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }

    /** An exception would end the schedule. It can come from the application, whose values are turned into text. */
    private void tryHeartbeat() {
        try {
            sendHeartbeat();
        } catch (RuntimeException e) {
            log.warn("Failed to send HEARTBEAT: {}", Redaction.cause(e));
        }
    }

    void sendHeartbeat() {
        if (!agent.isConnected()) return;

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", "HEARTBEAT");
        payload.put("instanceId", instanceId);
        payload.put("timestamp", Instant.now().toString());

        // Current values by key. A key bound to several sources has no single value and
        // is reported per source in REGISTER only.
        Map<String, Object> values = new LinkedHashMap<>();
        Map<String, Object> notAgreed = new LinkedHashMap<>();
        Map<String, String> unsupported = new LinkedHashMap<>();
        registry.getSettingStatesByKey().forEach((key, state) -> {
            if (!hasReportableKey(key)) return;
            if (hasReportableValue(state)) {
                try {
                    values.put(key, reportedValue(state));
                } catch (UnsupportedValueException e) {
                    unsupported.put(key, e.getMessage());
                }
            }
            if (!state.isAgreed()) notAgreed.put(key, state.agreement().name());
        });
        payload.put("values", values);
        if (!notAgreed.isEmpty()) payload.put("agreement", notAgreed);
        if (!unsupported.isEmpty()) payload.put("unsupported", List.copyOf(unsupported.keySet()));
        logUnsupported(unsupported);

        String json = MessageJson.write(payload);
        boolean sent = agent.send(json);

        if (sent) {
            log.trace("HEARTBEAT sent: {} values", values.size());
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // HELPERS
    // ═══════════════════════════════════════════════════════════════════

    private boolean hasReportableKey(String key) {
        if (MessageJson.isWhole(key)) return true;
        if (unreportedKeys.add(key)) {
            log.warn("The setting '{}' is not reported to the platform, because its key contains half of a surrogate pair.", key);
        }
        return false;
    }

    /** @return whether a message can show a value; the mask of a sensitive setting stands for any value */
    private static boolean hasReportableValue(SettingState state) {
        return state.sensitive() || state.isAgreed();
    }

    /** A sensitive value is not even looked at. */
    private static Object reportedValue(SettingState state) throws UnsupportedValueException {
        return state.sensitive() ? MASKED : MessageJson.encode(state.value());
    }

    /** @param unsupported the reason for each key, without any part of the value */
    private void logUnsupported(Map<String, String> unsupported) {
        Set<String> known = unsupportedKeys;
        unsupportedKeys = Set.copyOf(unsupported.keySet());
        unsupported.forEach((key, reason) -> {
            if (known.contains(key)) return;
            log.warn("The value of '{}' cannot be sent to the platform: {}. The other settings are not affected.", key, reason);
        });
    }

    private String generateInstanceId() {
        String hostname;
        try {
            hostname = InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            hostname = "unknown";
        }
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        return hostname + "-" + suffix;
    }

    private String getHostIp() {
        try {
            return InetAddress.getLocalHost().getHostAddress();
        } catch (Exception e) {
            return "unknown";
        }
    }

    private String getAppVersion() {
        // Try to read from manifest
        Package pkg = getClass().getPackage();
        if (pkg != null && pkg.getImplementationVersion() != null) {
            return pkg.getImplementationVersion();
        }
        return "dev";
    }
}
