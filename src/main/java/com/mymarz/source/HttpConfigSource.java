package com.mymarz.source;

import com.mymarz.core.ConfigSource;
import com.mymarz.core.DocumentSource;
import com.mymarz.core.MarzRegistry;
import com.mymarz.core.ObservedSource;
import com.mymarz.core.Redaction;
import com.mymarz.core.SourceDocument;
import com.mymarz.core.SourceFailure;
import com.mymarz.core.SourceStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.*;
import java.util.regex.Pattern;

/**
 * Config source backed by an HTTP(S) endpoint (Mode C).
 *
 * <p>Polls using conditional GET with {@code If-None-Match} (ETag).
 * Circuit breaker with {@code nextRetryTime} timestamp pattern for
 * clean exponential backoff.</p>
 *
 * <p>Every response, also the first one, has a size limit and has to be complete within 10 seconds. One that
 * is not is treated like a failed request: nothing of it is used. Redirects are not followed.</p>
 *
 * @since 1.0.0
 */
public class HttpConfigSource implements ConfigSource, DocumentSource, ObservedSource {

    private static final Logger log = LoggerFactory.getLogger(HttpConfigSource.class);

    public static final long DEFAULT_POLL_INTERVAL_SECONDS = 5;
    static final int MAX_CONSECUTIVE_FAILURES = 5;
    static final long MAX_BACKOFF_MS = 60_000L;
    /** For a whole response, from connecting to the last byte. */
    static final Duration HTTP_TIMEOUT = Duration.ofSeconds(10);

    /**
     * The start of an HTML or XML page: a tag, comment, doctype or XML declaration, after an
     * optional byte order mark. A leading YAML merge key ({@code <<:}) does not match.
     */
    private static final Pattern MARKUP = Pattern.compile("\\uFEFF?\\s*<[A-Za-z!?]");

    private final String uri;
    /** The URI without credentials, for logs. */
    private final String displayUri;
    private final URI endpoint;
    private final ConfigFormatParser parser;
    private final MarzRegistry registry;
    private final long httpPollIntervalSeconds;
    private final BoundedHttpReader reader;
    private final SourceMonitor monitor;

    private volatile Map<String, String> cachedState = Map.of();
    /** Keys that failed to apply in the last batch. Another field may have accepted the same value. */
    private volatile Set<String> pendingKeys = Set.of();
    /** The last valid document, also if some of its settings were rejected; null before the first one. */
    private volatile SourceDocument document;
    /** Whether the registry has not finished with {@link #document}. */
    private volatile boolean unfinished;
    private volatile String lastEtag;
    private volatile int consecutiveFailures = 0;
    private volatile long nextRetryTime = 0;
    private volatile boolean running = false;

    private ScheduledExecutorService scheduler;

    /** Create a source with {@link HttpSourceOptions#DEFAULTS}. */
    public HttpConfigSource(String uri, ConfigFormatParser parser,
                            MarzRegistry registry, long httpPollIntervalSeconds) {
        this(uri, parser, registry, httpPollIntervalSeconds, HttpSourceOptions.DEFAULTS);
    }

    /**
     * Create a source and load it for the first time. If it cannot be loaded, the source has no settings yet.
     *
     * @param options limits for every request, including the first one
     * @throws InsecureSourceException if the options do not permit the URI; no request is sent
     * @since 0.1.3
     */
    public HttpConfigSource(String uri, ConfigFormatParser parser, MarzRegistry registry,
                            long httpPollIntervalSeconds, HttpSourceOptions options) {
        this(uri, parser, registry, httpPollIntervalSeconds, options, HTTP_TIMEOUT, Clock.systemUTC());
    }

    /**
     * @param timeout the time in which a response has to be complete
     * @param clock   the time of the checks in {@link #status()}. The backoff does not use it.
     */
    HttpConfigSource(String uri, ConfigFormatParser parser, MarzRegistry registry,
                     long httpPollIntervalSeconds, HttpSourceOptions options, Duration timeout, Clock clock) {
        this.uri = uri;
        this.displayUri = Redaction.uri(uri);
        this.parser = parser;
        this.registry = registry;
        this.httpPollIntervalSeconds = httpPollIntervalSeconds > 0 ? httpPollIntervalSeconds : DEFAULT_POLL_INTERVAL_SECONDS;
        this.endpoint = URI.create(uri);
        options.check(endpoint);
        this.reader = new BoundedHttpReader(options.maxResponseBytes(), timeout);
        this.monitor = new SourceMonitor(SourceStatus.Transport.HTTP, clock);
        initialLoad();
        log.info("HttpConfigSource created: {} ({} keys, poll every {}s)",
                displayUri, cachedState.size(), this.httpPollIntervalSeconds);
    }

    @Override public String resolve(String key) { return cachedState.get(key); }
    @Override public SourceDocument document() { return document; }
    @Override public boolean isAvailable() { return !cachedState.isEmpty() || consecutiveFailures < MAX_CONSECUTIVE_FAILURES; }
    @Override public SourceStatus status() { return monitor.status(); }
    @Override public String sourceId() { return uri; }
    @Override public String scheme() { return endpoint.getScheme(); }

    @Override
    public void start() {
        if (running) return;
        running = true;
        reader.resume();
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "marz-http-poll-" + endpoint.getHost());
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleAtFixedRate(this::poll, httpPollIntervalSeconds, httpPollIntervalSeconds, TimeUnit.SECONDS);
        log.info("HttpConfigSource started: polling {} every {}s", displayUri, httpPollIntervalSeconds);
    }

    @Override
    public void stop() {
        running = false;
        if (scheduler != null && !scheduler.isShutdown()) {
            scheduler.shutdown();
            reader.stop(); // a response can take longer than the wait below
            try {
                if (!scheduler.awaitTermination(2, TimeUnit.SECONDS)) scheduler.shutdownNow();
            } catch (InterruptedException e) {
                scheduler.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
        log.info("HttpConfigSource stopped: {}", displayUri);
    }

    @Override
    public boolean isRunning() { return running; }

    void poll() {
        // Circuit breaker: skip if we're in backoff period
        if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
            if (System.currentTimeMillis() < nextRetryTime) {
                return; // Still in backoff — skip this tick
            }
            log.debug("Circuit breaker retry for {} (failure #{})", displayUri, consecutiveFailures);
        }

        SourceMonitor.Check check = monitor.begin();
        try {
            HttpRequest.Builder rb = HttpRequest.newBuilder().uri(endpoint).GET();
            String etag = lastEtag;
            if (etag != null) rb.header("If-None-Match", etag);

            HttpResponse<String> response = reader.send(rb);
            int status = response.statusCode();

            if (status == 304) {
                // Without a condition, the server has not compared anything.
                if (etag != null) check.valid();
                else check.failed(SourceFailure.HTTP_STATUS);
                resetFailures();
                return;
            }

            if (status == 200) {
                SourceDocument newDocument = parseBody(response.body());
                Map<String, String> newState = newDocument.settings();
                check.valid();
                Map<String, String> previousState = cachedState;
                Map<String, String> changedKeys = FileConfigSource.diff(previousState, newState, pendingKeys);
                // The structure can change without any setting, for example if a map is empty now.
                boolean changed = !changedKeys.isEmpty() || unfinished || !newDocument.equals(document);
                document = newDocument; // before the update, so that a bean that is created meanwhile can use it
                Set<String> failed = Set.of();
                check.applying(changedKeys.size());
                if (changed) {
                    log.debug("HTTP poll detected {} changed key(s) from {}", changedKeys.size(), displayUri);
                    // KAN-98: per-key isolation; retain failed keys for retry.
                    // Until the registry has returned, any field may have changed: if it throws, all keys are tried again.
                    pendingKeys = Set.copyOf(changedKeys.keySet());
                    unfinished = true;
                    lastEtag = null;
                    failed = registry.onSourceChange(sourceId(), changedKeys, document);
                    unfinished = false;
                    cachedState = FileConfigSource.advanceCache(previousState, newState, failed);
                    pendingKeys = failed;
                }
                check.applied(changedKeys.keySet(), failed);
                if (failed.isEmpty()) {
                    lastEtag = etagOf(response);
                } else {
                    log.warn("HTTP source {}: {} key(s) failed to apply, will retry on next poll: {}",
                            displayUri, failed.size(), failed);
                    // Without an ETag the next tick does a full GET (not a 304) and
                    // re-diffs the retained failed keys instead of stalling on them.
                    lastEtag = null;
                }
                resetFailures();
                return;
            }

            check.failed(SourceFailure.HTTP_STATUS);
            recordFailure();
            log.warn("HTTP {} from {} (failure #{}/{})", status, displayUri, consecutiveFailures, MAX_CONSECUTIVE_FAILURES);
        } catch (ConfigParseException | BoundedHttpReader.ResponseTooLargeException e) {
            // The settings and the ETag both stay at the last accepted response.
            check.failed(reasonOf(e));
            recordFailure();
            log.warn("Response from {} was not accepted: {}. Keeping the last accepted settings (failure #{}/{})",
                    displayUri, e.getMessage(), consecutiveFailures, MAX_CONSECUTIVE_FAILURES);
        } catch (IOException e) {
            check.failed(reasonOf(e));
            recordFailure();
            log.warn("HTTP error polling {}: {} (failure #{}/{})", displayUri, Redaction.cause(e), consecutiveFailures, MAX_CONSECUTIVE_FAILURES);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (CancellationException e) {
            log.debug("Polling of {} was stopped during a request", displayUri);
        } catch (Exception e) {
            check.failed(SourceFailure.UNEXPECTED);
            recordFailure();
            log.error("Unexpected error polling {}: {}", displayUri, Redaction.cause(e));
        }
    }

    private SourceDocument parseBody(String body) {
        // A pending key counts as a setting: one of its fields may have accepted the value.
        if (body.isBlank() && !(cachedState.isEmpty() && pendingKeys.isEmpty())) {
            throw new ConfigParseException("the response is blank (to remove every setting, return {})", true);
        }
        // Proxies and login pages can answer 200 with a page that is, by accident, valid YAML or
        // .properties. The Content-Type is not used, because many servers send text/html by default.
        if (MARKUP.matcher(body).lookingAt()) {
            throw new ConfigParseException("the response is an HTML or XML page");
        }
        return parser.parseDocument(body, uri);
    }

    private static SourceFailure reasonOf(Exception e) {
        if (e instanceof ConfigParseException invalid) return invalid.isBlank() ? SourceFailure.BLANK : SourceFailure.INVALID;
        if (e instanceof BoundedHttpReader.ResponseTooLargeException) return SourceFailure.TOO_LARGE;
        if (e instanceof HttpTimeoutException) return SourceFailure.TIMEOUT;
        return e instanceof IOException ? SourceFailure.CONNECTION : SourceFailure.UNEXPECTED;
    }

    private static String etagOf(HttpResponse<?> response) {
        return response.headers().firstValue("ETag").orElse(null);
    }

    private void resetFailures() {
        consecutiveFailures = 0;
        nextRetryTime = 0;
    }

    private void recordFailure() {
        consecutiveFailures++;
        if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
            long backoff = calculateBackoff(consecutiveFailures);
            nextRetryTime = System.currentTimeMillis() + backoff;
            log.debug("Circuit breaker: next retry for {} at +{}ms", displayUri, backoff);
        }
    }

    /**
     * Exponential backoff: 5s, 10s, 20s, 40s, capped at 60s.
     */
    long calculateBackoff(int failures) {
        int exponent = Math.min(failures - MAX_CONSECUTIVE_FAILURES, 10);
        long backoff = (httpPollIntervalSeconds * 1000) * (1L << exponent);
        return Math.min(backoff, MAX_BACKOFF_MS);
    }

    private void initialLoad() {
        SourceMonitor.Check check = monitor.begin();
        try {
            HttpResponse<String> response = reader.send(HttpRequest.newBuilder().uri(endpoint).GET());
            if (response.statusCode() == 200) {
                document = parseBody(response.body());
                cachedState = document.settings();
                lastEtag = etagOf(response);
                check.valid();
            } else {
                check.failed(SourceFailure.HTTP_STATUS);
            }
        } catch (ConfigParseException | BoundedHttpReader.ResponseTooLargeException e) {
            check.failed(reasonOf(e));
            log.warn("HttpConfigSource initial load of {} was not accepted: {}", displayUri, e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("HttpConfigSource initial load of {} was interrupted", displayUri);
        } catch (Exception e) {
            check.failed(reasonOf(e));
            log.warn("HttpConfigSource initial load failed for {}: {}", displayUri, Redaction.cause(e));
        }
    }

    int getConsecutiveFailures() { return consecutiveFailures; }
    long getNextRetryTime() { return nextRetryTime; }
    Map<String, String> getCachedState() { return cachedState; }
    String getLastEtag() { return lastEtag; }
}
