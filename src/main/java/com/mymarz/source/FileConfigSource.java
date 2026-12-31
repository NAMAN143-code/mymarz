package com.mymarz.source;

import com.mymarz.core.ConfigSource;
import com.mymarz.core.DocumentSource;
import com.mymarz.core.MarzRegistry;
import com.mymarz.core.ObservedSource;
import com.mymarz.core.Redaction;
import com.mymarz.core.SourceDocument;
import com.mymarz.core.SourceFailure;
import com.mymarz.core.SourceIds;
import com.mymarz.core.SourceStatus;
import com.mymarz.core.SourceStrategyResolver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.CRC32;

/**
 * Event-driven config source backed by a local file.
 *
 * <p>Key design decisions from ADR-001 Amendment:</p>
 * <ul>
 *   <li>Mode A: WatchService (OS-level event), zero CPU/IO when idle</li>
 *   <li>Mode D: Degraded CRC32 poll every 30s (NFS, Docker macOS fallback)</li>
 *   <li>50ms debounce window for editor double-writes (vim, IntelliJ)</li>
 *   <li>Safety-net CRC32 poll every 60s in Mode A (insurance)</li>
 *   <li>On change: read file ONCE, diff against cached state, push ONLY
 *       changed keys to {@link MarzRegistry#onSourceChange}</li>
 *   <li>On a missing, unreadable, blank or malformed file: keep the last accepted
 *       settings and try again. Only a valid document can remove a setting</li>
 * </ul>
 *
 * @since 1.0.0
 */
public class FileConfigSource implements ConfigSource, DocumentSource, ObservedSource {

    private static final Logger log = LoggerFactory.getLogger(FileConfigSource.class);

    static final long DEBOUNCE_MS = 50;
    static final long SAFETY_NET_INTERVAL_SECONDS = 60;
    static final long DEGRADED_POLL_INTERVAL_SECONDS = 30;
    /** Backoff before re-arming the watch after a transient IO error (KAN-100). */
    static final long WATCH_REARM_BACKOFF_MS = 1000;

    /** Marker file Kubernetes places in a projected ConfigMap/Secret volume directory. */
    static final String CONFIGMAP_DATA_LINK = "..data";

    static final String BLANK_DOCUMENT =
            "the document is blank (to remove every setting, use {} or a file with only a comment)";

    private final Path filePath;
    private final String uri;
    private final ConfigFormatParser parser;
    private final MarzRegistry registry;
    private final SourceStrategyResolver.Strategy strategy;
    private final boolean configMapMount;
    private final SourceMonitor monitor;

    private volatile Map<String, String> cachedState = Map.of();
    /** Keys that failed to apply in the last batch. Another field may have accepted the same value. */
    private volatile Set<String> pendingKeys = Set.of();
    /** The last valid document, also if some of its settings were rejected; null before the first one. */
    private volatile SourceDocument document;
    /** Whether the registry has not finished with {@link #document}. */
    private volatile boolean unfinished;
    /** Checksum of the current content once it is fully accepted; 0 until then. */
    private volatile long lastKnownChecksum;
    /** The failure already reported at WARN, or null while the file loads cleanly. */
    private volatile String reportedFailure;
    private volatile boolean running = false;

    private Thread watchThread;
    private ScheduledExecutorService safetyNetExecutor;

    public FileConfigSource(String uri,
                            ConfigFormatParser parser,
                            MarzRegistry registry,
                            SourceStrategyResolver.Strategy strategy) {
        this(uri, parser, registry, strategy, Clock.systemUTC());
    }

    /** @param clock the time of the checks in {@link #status()} */
    FileConfigSource(String uri, ConfigFormatParser parser, MarzRegistry registry,
                     SourceStrategyResolver.Strategy strategy, Clock clock) {
        this.uri = uri;
        this.parser = parser;
        this.registry = registry;
        this.strategy = strategy;
        this.filePath = resolveFilePath(uri);
        this.configMapMount = isConfigMapMount(filePath);
        this.monitor = new SourceMonitor(SourceStatus.Transport.FILE, clock);

        // Initial load
        SourceMonitor.Check check = monitor.begin();
        if (Files.exists(filePath)) {
            try {
                Loaded loaded = load();
                this.document = loaded.document();
                this.cachedState = document.settings();
                this.lastKnownChecksum = loaded.checksum();
                check.valid();
            } catch (IOException | ConfigParseException e) {
                reportLoadFailure(e);
                recordFailure(check, e);
            }
        } else {
            check.failed(SourceFailure.NOT_FOUND);
        }

        // KAN-100: surface the resolved detection mode at startup for supportability.
        if (configMapMount) {
            log.info("FileConfigSource created: {} ({} keys, strategy={}, mount=KUBERNETES_CONFIGMAP "
                    + "— watching '..data' symlink swaps)", filePath, cachedState.size(), strategy);
        } else {
            log.info("FileConfigSource created: {} ({} keys, strategy={}, mount=PLAIN_FILE)",
                    filePath, cachedState.size(), strategy);
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // ConfigSource contract
    // ═══════════════════════════════════════════════════════════════════

    @Override
    public String resolve(String key) {
        return cachedState.get(key);
    }

    @Override
    public SourceDocument document() {
        return document;
    }

    @Override
    public boolean isAvailable() {
        return Files.exists(filePath) && Files.isReadable(filePath);
    }

    @Override
    public SourceStatus status() {
        return monitor.status();
    }

    @Override
    public String sourceId() {
        return SourceIds.canonical("file:" + filePath);
    }

    @Override
    public String scheme() {
        return "file";
    }

    // ═══════════════════════════════════════════════════════════════════
    // LIFECYCLE
    // ═══════════════════════════════════════════════════════════════════

    /**
     * Start the change detection mechanism based on the resolved strategy.
     */
    @Override
    public void start() {
        if (running) return;
        running = true;

        switch (strategy) {
            case WATCHSERVICE -> startWatchServiceMode();
            case DEGRADED_POLL -> startDegradedPollMode();
            default -> log.info("FileConfigSource {}: no active watch (strategy={})", filePath, strategy);
        }
    }

    /**
     * Stop all background threads.
     */
    @Override
    public void stop() {
        running = false;

        if (watchThread != null) {
            watchThread.interrupt();
        }

        if (safetyNetExecutor != null && !safetyNetExecutor.isShutdown()) {
            safetyNetExecutor.shutdown();
            try {
                if (!safetyNetExecutor.awaitTermination(2, TimeUnit.SECONDS)) {
                    safetyNetExecutor.shutdownNow();
                }
            } catch (InterruptedException e) {
                safetyNetExecutor.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }

        log.info("FileConfigSource stopped: {}", filePath);
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /** @return how this source notices changes */
    public SourceStrategyResolver.Strategy getStrategy() {
        return strategy;
    }

    // ═══════════════════════════════════════════════════════════════════
    // MODE A: WatchService (event-driven, zero-poll)
    // ═══════════════════════════════════════════════════════════════════

    private void startWatchServiceMode() {
        // Thread 1: WatchService listener
        watchThread = new Thread(this::watchLoop, "marz-watcher-" + filePath.getFileName());
        watchThread.setDaemon(true);
        watchThread.start();

        // Thread 2: Safety-net CRC32 poll every 60s
        safetyNetExecutor = createScheduledExecutor("marz-safety-net-" + filePath.getFileName());
        safetyNetExecutor.scheduleAtFixedRate(
                this::safetyNetPoll,
                SAFETY_NET_INTERVAL_SECONDS,
                SAFETY_NET_INTERVAL_SECONDS,
                TimeUnit.SECONDS
        );

        log.info("FileConfigSource Mode A started: WatchService + 60s safety-net for {}", filePath);
    }

    private void watchLoop() {
        // KAN-100: an outer resilience loop re-arms the watch instead of giving up
        // event-driven detection on a transient IO error. A Kubernetes ConfigMap atomic
        // swap momentarily creates and renames away a '..data_tmp' symlink; on a polling
        // WatchService (macOS, NFS, some containers) a directory snapshot taken mid-swap
        // can throw NoSuchFileException out of register()/take(). Previously that killed
        // the watch thread for the lifetime of the process and silently degraded the
        // source to the 60s safety-net poll — defeating the whole fix. Now we back off
        // briefly, re-register, and reconcile, so the swap is applied via the watch path.
        while (running) {
            try (WatchService watcher = FileSystems.getDefault().newWatchService()) {
                Path dir = filePath.getParent();
                // Also register ENTRY_DELETE: ConfigMap volumes update by atomically
                // swapping the '..data' directory symlink, which surfaces as CREATE/DELETE
                // on '..data' (and the timestamped data dir) — NOT as an ENTRY_MODIFY on
                // the config filename.
                dir.register(watcher,
                        StandardWatchEventKinds.ENTRY_MODIFY,
                        StandardWatchEventKinds.ENTRY_CREATE,
                        StandardWatchEventKinds.ENTRY_DELETE);

                // Reconcile any change that landed before this (re-)arm — e.g. a swap that
                // completed during a re-arm backoff window. Idempotent: a no-op when the
                // diff is empty.
                detectAndPushChanges();

                while (running) {
                    WatchKey key = watcher.take(); // BLOCKS — zero CPU when idle

                    // Debounce: wait 50ms for editors that do multi-step writes
                    Thread.sleep(DEBOUNCE_MS);

                    boolean relevant = false;
                    for (WatchEvent<?> event : key.pollEvents()) {
                        if (event.kind() == StandardWatchEventKinds.OVERFLOW) {
                            relevant = true; // events were dropped — re-read to be safe
                        } else if (isRelevantEvent(event)) {
                            relevant = true;
                        }
                    }

                    if (relevant) {
                        detectAndPushChanges();
                    }

                    if (!key.reset()) {
                        log.warn("WatchKey invalidated for {} — re-arming watch.", filePath);
                        break; // re-register via the outer loop
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.debug("WatchService thread interrupted for {}", filePath);
                return; // stop() requested — exit the thread
            } catch (IOException e) {
                log.warn("WatchService error for {}: {} — re-arming watch (safety-net poll remains active).",
                        filePath, e.getMessage());
                if (!sleepBeforeReArm()) {
                    return; // interrupted while backing off
                }
            }
        }
    }

    /**
     * Decide whether a directory watch event should trigger a re-read.
     *
     * <p>Plain files: only events for the config filename matter. ConfigMap mounts
     * (KAN-100): the config filename is a stable symlink that never itself changes;
     * the update arrives as CREATE/DELETE on Kubernetes' hidden {@code ..}-prefixed
     * entries ({@code ..data}, {@code ..data_tmp}, {@code ..<timestamp>}), so any of
     * those is treated as a change trigger. The subsequent {@code detectAndPushChanges}
     * re-reads through the symlink and diffs, so a false positive is a cheap no-op.</p>
     */
    private boolean isRelevantEvent(WatchEvent<?> event) {
        Object ctx = event.context();
        if (!(ctx instanceof Path changed)) {
            return false;
        }
        String name = changed.getFileName().toString();
        if (filePath.getFileName().toString().equals(name)) {
            return true;
        }
        return configMapMount && name.startsWith("..");
    }

    // ═══════════════════════════════════════════════════════════════════
    // MODE D: Degraded CRC32 poll (last resort)
    // ═══════════════════════════════════════════════════════════════════

    private void startDegradedPollMode() {
        safetyNetExecutor = createScheduledExecutor("marz-degraded-poll-" + filePath.getFileName());
        safetyNetExecutor.scheduleAtFixedRate(
                this::safetyNetPoll,
                DEGRADED_POLL_INTERVAL_SECONDS,
                DEGRADED_POLL_INTERVAL_SECONDS,
                TimeUnit.SECONDS
        );

        log.info("FileConfigSource Mode D started: CRC32 poll every {}s for {}",
                DEGRADED_POLL_INTERVAL_SECONDS, filePath);
    }

    // ═══════════════════════════════════════════════════════════════════
    // SAFETY-NET CRC32 POLL (shared by Mode A and Mode D)
    // ═══════════════════════════════════════════════════════════════════

    /** Synchronized, so that it cannot overlap with a check of the watcher. */
    synchronized void safetyNetPoll() {
        SourceMonitor.Check check = monitor.begin();
        try {
            if (!Files.exists(filePath)) {
                log.trace("Safety-net poll: file does not exist: {}", filePath);
                check.failed(SourceFailure.NOT_FOUND);
                return;
            }

            long currentChecksum;
            try {
                currentChecksum = checksum(Files.readAllBytes(filePath));
            } catch (IOException e) {
                log.trace("CRC32 computation failed for {}: {}", filePath, e.getMessage());
                recordFailure(check, e);
                return;
            }
            if (currentChecksum != lastKnownChecksum) {
                log.debug("Safety-net poll detected change for {} (CRC {} -> {})",
                        filePath, lastKnownChecksum, currentChecksum);
                detectAndPushChanges(check);
            } else if (currentChecksum == 0 && hasSettings()) {
                // Not the accepted content: 0 also stands for "not accepted", and is the checksum of an empty file.
                check.failed(SourceFailure.BLANK);
            } else {
                check.valid();
            }
        } catch (Exception e) {
            check.failed(SourceFailure.UNEXPECTED);
            log.error("Safety-net poll error for {}: {}", filePath, e.getMessage());
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // CHANGE DETECTION + TARGETED PUSH
    // ═══════════════════════════════════════════════════════════════════

    private synchronized void detectAndPushChanges() {
        detectAndPushChanges(monitor.begin());
    }

    /**
     * Read file, diff against cached state, push only changed keys to registry.
     *
     * @param check gets the result, once
     */
    private synchronized void detectAndPushChanges(SourceMonitor.Check check) {
        try {
            if (!Files.isReadable(filePath)) {
                // Retry once after 10ms (file may be mid-write)
                Thread.sleep(10);
            }

            Loaded loaded;
            try {
                loaded = load();
            } catch (IOException | ConfigParseException e) {
                // Keep the accepted settings, and leave lastKnownChecksum alone so
                // that the safety-net poll tries again.
                reportLoadFailure(e);
                recordFailure(check, e);
                return;
            }
            check.valid();
            if (reportedFailure != null) {
                log.info("Config file is valid again: {}", filePath);
                reportedFailure = null;
            }

            Map<String, String> previousState = cachedState;
            Map<String, String> newState = loaded.document().settings();
            Map<String, String> changedKeys = diff(previousState, newState, pendingKeys);
            // The structure can change without any setting, for example if a map is empty now.
            boolean changed = !changedKeys.isEmpty() || unfinished || !loaded.document().equals(document);
            document = loaded.document(); // before the update, so that a bean that is created meanwhile can use it

            Set<String> failed = Set.of();
            check.applying(changedKeys.size());
            if (changed) {
                log.debug("Detected {} changed key(s) in {}", changedKeys.size(), filePath);

                // KAN-98: push FIRST, then advance the cache only for keys that
                // actually applied. The failed keys are retained at their previous
                // cached value so the next detection cycle re-diffs and retries them.
                // Until the registry has returned, any field may have changed: if it throws, all keys are tried again.
                pendingKeys = Set.copyOf(changedKeys.keySet());
                unfinished = true;
                lastKnownChecksum = 0;
                failed = registry.onSourceChange(sourceId(), changedKeys, document);
                unfinished = false;
                cachedState = advanceCache(previousState, newState, failed);
                pendingKeys = failed;
            }
            check.applied(changedKeys.keySet(), failed);

            if (failed.isEmpty()) {
                lastKnownChecksum = loaded.checksum();
            } else {
                // Forget the checksum so the safety-net poll sees a mismatch and
                // re-triggers, retrying the failed keys until they apply cleanly or
                // the operator fixes the source value, also by undoing the change.
                lastKnownChecksum = 0;
                log.warn("{} key(s) failed to apply for {} and will be retried: {}",
                        failed.size(), filePath, failed);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.error("Error processing file change for {}: {}", filePath, Redaction.cause(e));
            check.failed(SourceFailure.UNEXPECTED);
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    // DIFF — static, exhaustively testable
    // ═══════════════════════════════════════════════════════════════════

    /**
     * Compute the diff between old state and new state.
     * Returns ONLY the keys whose values changed (added, modified, or removed).
     *
     * <p>Removed keys have {@code null} as their value in the result map.</p>
     *
     * @param oldState the previously cached state
     * @param newState the newly parsed state
     * @return map of key to new value (only changed keys)
     */
    static Map<String, String> diff(Map<String, String> oldState, Map<String, String> newState) {
        Map<String, String> changes = new LinkedHashMap<>();

        // Check for added or modified keys
        for (Map.Entry<String, String> entry : newState.entrySet()) {
            String key = entry.getKey();
            String newValue = entry.getValue();
            String oldValue = oldState.get(key);

            if (!Objects.equals(oldValue, newValue)) {
                changes.put(key, newValue);
            }
        }

        // Check for removed keys
        for (String key : oldState.keySet()) {
            if (!newState.containsKey(key)) {
                changes.put(key, null);
            }
        }

        return changes;
    }

    /**
     * Compute the diff, and include the keys that failed to apply last time even if they are back
     * at their cached value: a field that accepted the rejected change has to follow.
     */
    static Map<String, String> diff(Map<String, String> oldState, Map<String, String> newState,
                                    Set<String> pendingKeys) {
        Map<String, String> changes = diff(oldState, newState);
        pendingKeys.forEach(key -> changes.put(key, newState.get(key)));
        return changes;
    }

    /**
     * Advance the cached state to {@code newState}, but keep every {@code failedKey}
     * pinned to its <em>previous</em> value (or absent, if it was newly added) so the
     * next diff re-detects and retries it (KAN-98). Shared by the file and HTTP sources.
     *
     * @param previousState the state before this batch
     * @param newState      the freshly parsed source state
     * @param failedKeys    keys that failed to apply to at least one binding
     * @return the next cached state (never contains {@code null} values)
     */
    static Map<String, String> advanceCache(Map<String, String> previousState,
                                            Map<String, String> newState,
                                            Set<String> failedKeys) {
        if (failedKeys == null || failedKeys.isEmpty()) {
            return Map.copyOf(newState);
        }
        Map<String, String> next = new LinkedHashMap<>(newState);
        for (String key : failedKeys) {
            String prev = previousState.get(key);
            if (prev == null) {
                next.remove(key);      // was a newly added key — keep it absent so the add re-detects
            } else {
                next.put(key, prev);   // restore the previous value so the change re-detects
            }
        }
        return Map.copyOf(next);
    }

    // ═══════════════════════════════════════════════════════════════════
    // HELPERS
    // ═══════════════════════════════════════════════════════════════════

    /** A valid document and the checksum of the bytes it was read from. */
    private record Loaded(SourceDocument document, long checksum) {}

    private Loaded load() throws IOException {
        byte[] bytes = Files.readAllBytes(filePath);
        String content = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        if (content.isBlank() && hasSettings()) {
            // Most writers truncate a file before filling it, so a blank file is far more
            // likely to be half written than to mean "remove every setting".
            throw new ConfigParseException(BLANK_DOCUMENT, true);
        }
        return new Loaded(parser.parseDocument(content, uri), checksum(bytes));
    }

    /** A pending key counts as a setting: one of its fields may have accepted the value. */
    private boolean hasSettings() {
        return !(cachedState.isEmpty() && pendingKeys.isEmpty());
    }

    /** Has no effect if the thread was interrupted by {@link #stop()}: that says nothing about the file. */
    private static void recordFailure(SourceMonitor.Check check, Exception e) {
        if (e instanceof ClosedByInterruptException) return;
        if (e instanceof ConfigParseException invalid) {
            check.failed(invalid.isBlank() ? SourceFailure.BLANK : SourceFailure.INVALID);
        } else if (e instanceof CharacterCodingException) {
            check.failed(SourceFailure.INVALID);
        } else {
            check.failed(e instanceof NoSuchFileException ? SourceFailure.NOT_FOUND : SourceFailure.UNREADABLE);
        }
    }

    private void reportLoadFailure(Exception e) {
        String reason = e instanceof ConfigParseException ? e.getMessage() : "cannot read it (" + Redaction.cause(e) + ")";
        if (reason.equals(reportedFailure)) {
            log.debug("Config file {} is still not usable: {}", filePath, reason);
        } else {
            reportedFailure = reason;
            log.warn("Config file {} was not accepted: {}. Keeping the last accepted settings and retrying.",
                    filePath, reason);
        }
    }

    private static long checksum(byte[] bytes) {
        CRC32 crc = new CRC32();
        crc.update(bytes);
        return crc.getValue();
    }

    /** Sleep the re-arm backoff after a transient watch error; false if interrupted (exit thread). */
    private boolean sleepBeforeReArm() {
        try {
            Thread.sleep(WATCH_REARM_BACKOFF_MS);
            return running;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private ScheduledExecutorService createScheduledExecutor(String threadName) {
        return Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, threadName);
            t.setDaemon(true);
            return t;
        });
    }

    /**
     * Detect a Kubernetes-style projected volume (ConfigMap/Secret) by the presence
     * of the {@code ..data} symlink in the config file's directory (KAN-100). These
     * mounts update by atomically swapping that symlink rather than rewriting the file.
     *
     * @param filePath the resolved config file path
     * @return true if the parent directory looks like a ConfigMap/Secret mount
     */
    public static boolean isConfigMapMount(Path filePath) {
        if (filePath == null) return false;
        Path parent = filePath.getParent();
        if (parent == null) return false;
        try {
            Path dataLink = parent.resolve(CONFIGMAP_DATA_LINK);
            // Symlink in projected volumes; tolerate either a symlink or a resolvable entry.
            return Files.isSymbolicLink(dataLink) || Files.exists(dataLink);
        } catch (Exception e) {
            return false;
        }
    }

    // Package-private for testing
    boolean isConfigMapMount() {
        return configMapMount;
    }

    /**
     * Converts a {@code file://} URI string to a {@link Path}.
     */
    public static Path resolveFilePath(String uri) {
        String path = uri;
        if (path.startsWith("file:///")) {
            path = path.substring(7);
        } else if (path.startsWith("file://")) {
            path = path.substring(7);
        } else if (path.startsWith("file:")) {
            path = path.substring(5);
        }
        return Paths.get(path);
    }

    // Package-private for testing
    Map<String, String> getCachedState() {
        return Collections.unmodifiableMap(cachedState);
    }
}
