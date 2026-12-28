package com.mymarz.platform;

import com.mymarz.autoconfigure.MarzProperties;
import com.mymarz.core.FieldBinding;
import com.mymarz.core.MarzRegistry;
import com.mymarz.core.Redaction;
import com.mymarz.core.SettingState;
import com.mymarz.core.SourceIds;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Array;
import java.net.InetAddress;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;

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
 * @since 1.0.0
 */
public class RegistrationHandler implements PlatformMessageHandler {

    private static final Logger log = LoggerFactory.getLogger(RegistrationHandler.class);
    private static final String MASKED = Redaction.MASK;
    /** What JSON permits as a number. NaN and the infinities are not among them. */
    private static final Pattern JSON_NUMBER = Pattern.compile("-?(0|[1-9]\\d*)(\\.\\d+)?([eE][+-]?\\d+)?");

    private final MarzRegistry registry;
    private final PlatformAgent agent;
    private final MarzProperties.Platform config;
    private final String appName;
    private final String environment;
    private final String instanceId;

    private ScheduledExecutorService heartbeatScheduler;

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
        sendRegister();
        startHeartbeat();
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
        registry.getSettingStates().forEach((id, state) -> {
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
            if (hasReportableValue(state)) fieldInfo.put("currentValue", reportedValue(state));
            fieldInfo.put("sourceUri", Redaction.uri(declaredSource));
            fieldInfo.put("sensitive", state.sensitive());
            fieldInfo.put("bindingCount", state.bindingCount());
            if (!state.isAgreed()) fieldInfo.put("agreement", state.agreement().name());
            fields.add(fieldInfo);
        });
        payload.put("fields", fields);
        payload.put("fieldCount", fields.size());

        String json = toJson(payload);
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
        registry.getSettingStatesByKey().forEach((key, state) -> {
            if (hasReportableValue(state)) values.put(key, reportedValue(state));
            if (!state.isAgreed()) notAgreed.put(key, state.agreement().name());
        });
        payload.put("values", values);
        if (!notAgreed.isEmpty()) payload.put("agreement", notAgreed);

        String json = toJson(payload);
        boolean sent = agent.send(json);

        if (sent) {
            log.trace("HEARTBEAT sent: {} values", values.size());
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // HELPERS
    // ═══════════════════════════════════════════════════════════════════

    /** @return whether a message can show a value; the mask of a sensitive setting stands for any value */
    private static boolean hasReportableValue(SettingState state) {
        return state.sensitive() || state.isAgreed();
    }

    private static Object reportedValue(SettingState state) {
        return state.sensitive() ? MASKED : state.value();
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

    /**
     * Simple JSON serializer for platform messages.
     * Avoids Jackson dependency — the library stays zero-dep.
     *
     * <p>Arrays become JSON arrays. A number that JSON cannot represent becomes a string, such as {@code "NaN"}
     * or {@code "-Infinity"}, because one bad value would make the whole message unreadable. Objects of other types
     * become their text.</p>
     */
    static String toJson(Map<String, Object> map) {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (var entry : map.entrySet()) {
            if (!first) sb.append(",");
            first = false;
            sb.append("\"").append(escapeJson(entry.getKey())).append("\":");
            appendJsonValue(sb, entry.getValue());
        }
        sb.append("}");
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private static void appendJsonValue(StringBuilder sb, Object value) {
        if (value == null) {
            sb.append("null");
        } else if (value instanceof String s) {
            sb.append("\"").append(escapeJson(s)).append("\"");
        } else if (value instanceof Boolean || value instanceof Number && JSON_NUMBER.matcher(value.toString()).matches()) {
            sb.append(value);
        } else if (value instanceof Map<?, ?> map) {
            sb.append(toJson((Map<String, Object>) map));
        } else if (value instanceof List<?> list) {
            sb.append("[");
            boolean first = true;
            for (Object item : list) {
                if (!first) sb.append(",");
                first = false;
                appendJsonValue(sb, item);
            }
            sb.append("]");
        } else if (value.getClass().isArray()) {
            sb.append("[");
            for (int i = 0; i < Array.getLength(value); i++) {
                if (i > 0) sb.append(",");
                appendJsonValue(sb, Array.get(value, i));
            }
            sb.append("]");
        } else {
            sb.append("\"").append(escapeJson(String.valueOf(value))).append("\"");
        }
    }

    private static String escapeJson(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '"' -> sb.append("\\\"");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        return sb.toString();
    }
}
