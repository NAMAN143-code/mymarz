package com.mymarz.platform;

import com.mymarz.core.ApplyFailure;
import com.mymarz.core.MarzRegistry;
import com.mymarz.core.MarzRegistry.PlatformChange;
import com.mymarz.core.Redaction;
import com.mymarz.core.WriteTargets;
import com.mymarz.source.ConfigFileWriter;
import com.mymarz.source.FileConfigSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

/**
 * Handles CONFIG_UPDATE and CONFIG_SYNC messages from the MARZ Platform.
 *
 * <p><strong>Hot path</strong> (synchronous, &lt;1ms target): HMAC validate → 
 * {@code registry.onPlatformChange()} → volatile {@code field.set()} →
 * MarzEvent published → CONFIG_ACK sent. The ACK is sent only when every targeted
 * field holds the new value.</p>
 *
 * <p><strong>Replaced beans:</strong> a message changes only fields that were registered when it
 * arrived. If all fields of a setting are removed before its turn, the change is dropped and
 * answered with {@code KEY_NOT_FOUND}, even if a new field uses the same key by then.</p>
 *
 * <p><strong>Scope:</strong> the platform may change fields declared with a platform
 * source. Changing a field that is bound to a file, classpath or HTTP source requires
 * {@code marz.platform.override-local-sources=true}.</p>
 *
 * <p><strong>Cold path</strong> (async, fire-and-forget, only with
 * {@code marz.write-back-enabled=true}): write accepted, non-sensitive values to the
 * local config file for crash resilience, if a field that received them is still registered when
 * the file is replaced.
 * The watcher sees that write and finds nothing to change.</p>
 *
 * <p>Per ADR-003: HMAC validation is <em>mandatory</em>. The agent NEVER applies
 * a CONFIG_UPDATE without a valid signature.</p>
 *
 * @since 1.0.0
 */
public class ConfigUpdateHandler implements PlatformMessageHandler {

    private static final Logger log = LoggerFactory.getLogger(ConfigUpdateHandler.class);
    private static final String HMAC_ALGO = "HmacSHA256";

    private final MarzRegistry registry;
    private final PlatformAgent agent;
    private final String apiKey; // HMAC shared secret derived from API key
    private final String instanceId;
    private final boolean overrideLocalSources;
    private final boolean writeBackEnabled;
    private final ConfigFileWriter writer = new ConfigFileWriter();

    private final ExecutorService coldPathExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "marz-cold-path");
        t.setDaemon(true);
        return t;
    });

    /** Create a handler that changes platform settings only and never writes a file. */
    public ConfigUpdateHandler(MarzRegistry registry, PlatformAgent agent,
                                String apiKey, String instanceId) {
        this(registry, agent, apiKey, instanceId, false, false);
    }

    /**
     * @param overrideLocalSources whether the platform may change fields bound to local sources
     * @param writeBackEnabled     whether accepted values are saved to the local config file
     */
    public ConfigUpdateHandler(MarzRegistry registry, PlatformAgent agent,
                                String apiKey, String instanceId,
                                boolean overrideLocalSources, boolean writeBackEnabled) {
        this.registry = registry;
        this.agent = agent;
        this.apiKey = apiKey;
        this.instanceId = instanceId;
        this.overrideLocalSources = overrideLocalSources;
        this.writeBackEnabled = writeBackEnabled;
    }

    @Override
    public String onMessage(String message) {
        // Simple JSON field extraction (no Jackson dependency)
        String type = extractJsonString(message, "type");

        if ("CONFIG_UPDATE".equals(type)) {
            return handleConfigUpdate(message);
        } else if ("CONFIG_SYNC".equals(type)) {
            return handleConfigSync(message);
        }

        return null; // Not our message type
    }

    @Override public void onConnect() { /* Handled by RegistrationHandler */ }
    @Override public void onDisconnect() { /* No cleanup needed */ }

    // ═══════════════════════════════════════════════════════════════════
    // CONFIG_UPDATE — single key change
    // ═══════════════════════════════════════════════════════════════════

    String handleConfigUpdate(String message) {
        String changeId = extractJsonString(message, "changeId");
        String key = extractJsonString(message, "key");
        String value = extractJsonString(message, "value");
        String hmac = extractJsonString(message, "hmac");

        // ── HMAC VALIDATION (mandatory per ADR-003) ──
        if (!validateHmac(key + ":" + value, hmac)) {
            log.warn("CONFIG_UPDATE rejected: HMAC_INVALID for key '{}'", key);
            return buildNack(changeId, key, "HMAC_INVALID");
        }

        // ── HOT PATH ──
        PlatformChange change = registry.acceptPlatformChange(key, value, overrideLocalSources);
        Optional<String> rejection = applyChange(change);
        if (rejection.isPresent()) return buildNack(changeId, key, rejection.get());

        persist(List.of(change));
        return buildAck(changeId, key);
    }

    // ═══════════════════════════════════════════════════════════════════
    // CONFIG_SYNC — batch reconciliation after reconnect
    // ═══════════════════════════════════════════════════════════════════

    String handleConfigSync(String message) {
        String hmac = extractJsonString(message, "hmac");

        // Extract the changes block
        String changesBlock = extractJsonBlock(message, "changes");
        if (changesBlock == null || changesBlock.isEmpty() || "{}".equals(changesBlock)) {
            log.info("CONFIG_SYNC: agent in sync — no deltas from platform");
            return null;
        }

        // Validate HMAC over the entire changes block
        if (!validateHmac(changesBlock, hmac)) {
            log.warn("CONFIG_SYNC rejected: HMAC_INVALID");
            return buildNack(null, null, "HMAC_INVALID");
        }

        // Settle which fields the whole message is for before the first change is applied, because
        // listeners and other threads can replace beans in between
        List<PlatformChange> changes =
                registry.acceptPlatformChanges(parseSimpleJsonMap(changesBlock), overrideLocalSources);
        List<String> acks = new ArrayList<>();
        List<PlatformChange> accepted = new ArrayList<>();

        for (PlatformChange change : changes) {
            Optional<String> rejection = applyChange(change);
            if (rejection.isPresent()) {
                acks.add(buildNack(null, change.key(), rejection.get()));
            } else {
                acks.add(buildAck(null, change.key()));
                accepted.add(change);
            }
        }

        log.info("CONFIG_SYNC: reconciled {} key(s) after reconnect ({} applied, {} failed)",
                changes.size(), accepted.size(), changes.size() - accepted.size());

        persist(accepted);

        // Return combined response
        return "[" + String.join(",", acks) + "]";
    }

    // ═══════════════════════════════════════════════════════════════════
    // SHARED HOT PATH
    // ═══════════════════════════════════════════════════════════════════

    /**
     * @return the reason the change was rejected, or empty when every targeted field that is still
     *         registered was updated, and there was at least one
     */
    private Optional<String> applyChange(PlatformChange change) {
        String key = change.key();
        String rejection = null;
        if (!change.isBound()) {
            rejection = "KEY_NOT_FOUND";
        } else if (!change.hasTargets()) {
            rejection = "SOURCE_NOT_ALLOWED";
        } else {
            Objects.requireNonNull(change.value(), "a platform change needs a value");
            Optional<ApplyFailure> failure = change.apply();
            if (failure.isPresent()) rejection = failure.get().name();
            else if (!change.isApplied()) rejection = "KEY_NOT_FOUND"; // its fields are gone
        }

        if (rejection != null) {
            log.warn("Platform change rejected: {} for key '{}'", rejection, key);
        } else {
            log.debug("Platform change applied: key='{}'", key);
        }
        return Optional.ofNullable(rejection);
    }

    // ═══════════════════════════════════════════════════════════════════
    // COLD PATH — async file persistence
    // ═══════════════════════════════════════════════════════════════════

    /** Save accepted values to the files that own them, leaving out sensitive settings. */
    private void persist(List<PlatformChange> accepted) {
        if (!writeBackEnabled) return;

        Map<String, List<PlatformChange>> byFile = new LinkedHashMap<>();
        for (PlatformChange change : accepted) {
            if (isSensitiveNow(change.key())) continue;
            change.getSourcesToSave().stream().filter(id -> id.startsWith("file:"))
                    .forEach(id -> byFile.computeIfAbsent(id, i -> new ArrayList<>()).add(change));
        }
        if (!byFile.isEmpty()) coldPathExecutor.submit(() -> byFile.forEach(this::writeToFile));
    }

    /** @return whether the key is sensitive for a field that the platform may change, in any source */
    private boolean isSensitiveNow(String key) {
        Set<String> sensitiveSources = registry.getSensitiveSources(key);
        return registry.getPlatformTargets(key, overrideLocalSources).stream()
                .anyMatch(target -> sensitiveSources.contains(target.sourceId()));
    }

    private void writeToFile(String sourceId, List<PlatformChange> changes) {
        Path file = FileConfigSource.resolveFilePath(sourceId);
        try {
            if (!Files.exists(file) || !Files.isWritable(file)) return;
            Set<String> keys = changes.stream().map(PlatformChange::key).collect(Collectors.toSet());
            int written = WriteTargets.save(registry, keys, () -> writableNow(sourceId, file, changes),
                    values -> writer.prepare(file, values));
            log.debug("Cold path: wrote {} key(s) to {}", written, file);
        } catch (Exception e) {
            log.warn("Cold path write failed for {}: {}", file, Redaction.cause(e));
        }
    }

    private Map<String, String> writableNow(String sourceId, Path file, List<PlatformChange> changes) {
        // A field that the platform may not change can still make the setting sensitive.
        Map<String, String> writable = new LinkedHashMap<>();
        for (PlatformChange change : changes) {
            // Beans can have been replaced since the change was applied. The remaining fields are
            // checked last, because all of them can be replaced after the check for sensitive ones.
            if (WriteTargets.isAnyFile(change.getSensitiveSources(), file)
                    || WriteTargets.isSensitive(registry, change.key(), file)
                    || !change.getSourcesToSave().contains(sourceId)) continue;
            writable.put(change.key(), change.value());
        }
        return writable;
    }

    // ═══════════════════════════════════════════════════════════════════
    // HMAC VALIDATION
    // ═══════════════════════════════════════════════════════════════════

    boolean validateHmac(String payload, String expectedHmac) {
        if (expectedHmac == null || expectedHmac.isEmpty()) {
            log.debug("No HMAC provided — rejecting");
            return false;
        }
        try {
            Mac mac = Mac.getInstance(HMAC_ALGO);
            mac.init(new SecretKeySpec(apiKey.getBytes(StandardCharsets.UTF_8), HMAC_ALGO));
            byte[] hash = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
            String computed = bytesToHex(hash);
            return computed.equalsIgnoreCase(expectedHmac);
        } catch (Exception e) {
            log.error("HMAC computation failed: {}", e.getMessage());
            return false;
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // ACK / NACK BUILDERS
    // ═══════════════════════════════════════════════════════════════════

    private String buildAck(String changeId, String key) {
        Map<String, Object> ack = new LinkedHashMap<>();
        ack.put("type", "CONFIG_ACK");
        ack.put("changeId", changeId);
        ack.put("instanceId", instanceId);
        ack.put("key", key);
        ack.put("applied", true);
        ack.put("timestamp", Instant.now().toString());
        return RegistrationHandler.toJson(ack);
    }

    private String buildNack(String changeId, String key, String reason) {
        Map<String, Object> nack = new LinkedHashMap<>();
        nack.put("type", "CONFIG_NACK");
        nack.put("changeId", changeId);
        nack.put("instanceId", instanceId);
        nack.put("key", key);
        nack.put("reason", reason);
        nack.put("applied", false);
        nack.put("timestamp", Instant.now().toString());
        return RegistrationHandler.toJson(nack);
    }

    // ═══════════════════════════════════════════════════════════════════
    // HELPERS
    // ═══════════════════════════════════════════════════════════════════

    /**
     * Extract a simple string value from JSON by key.
     * Lightweight — avoids Jackson dependency in the library.
     */
    static String extractJsonString(String json, String key) {
        String search = "\"" + key + "\":\"";
        int start = json.indexOf(search);
        if (start < 0) return null;
        start += search.length();
        int end = json.indexOf("\"", start);
        if (end < 0) return null;
        return json.substring(start, end).replace("\\\"", "\"").replace("\\n", "\n");
    }

    /**
     * Extract a JSON object block by key (e.g., "changes":{...}).
     */
    static String extractJsonBlock(String json, String key) {
        String search = "\"" + key + "\":{";
        int start = json.indexOf(search);
        if (start < 0) return null;
        start = json.indexOf("{", start);
        int depth = 0;
        for (int i = start; i < json.length(); i++) {
            if (json.charAt(i) == '{') depth++;
            else if (json.charAt(i) == '}') depth--;
            if (depth == 0) return json.substring(start, i + 1);
        }
        return null;
    }

    /**
     * Parse a simple flat JSON object {"key1":"val1","key2":"val2"}.
     */
    static Map<String, String> parseSimpleJsonMap(String json) {
        Map<String, String> result = new LinkedHashMap<>();
        String inner = json.trim();
        if (inner.startsWith("{")) inner = inner.substring(1);
        if (inner.endsWith("}")) inner = inner.substring(0, inner.length() - 1);

        String[] pairs = inner.split(",(?=(?:[^\"]*\"[^\"]*\")*[^\"]*$)");
        for (String pair : pairs) {
            String[] kv = pair.split(":", 2);
            if (kv.length == 2) {
                String k = kv[0].trim().replaceAll("^\"|\"$", "");
                String v = kv[1].trim().replaceAll("^\"|\"$", "");
                if (!k.isEmpty()) result.put(k, v);
            }
        }
        return result;
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }
}
