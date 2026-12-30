# MARZ

[![Build](https://github.com/NAMAN143-code/mymarz/actions/workflows/ci.yml/badge.svg)](https://github.com/NAMAN143-code/mymarz/actions)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](LICENSE)
[![Java](https://img.shields.io/badge/Java-17%2B-orange.svg)](https://openjdk.org/projects/jdk/17/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.x-green.svg)](https://spring.io/projects/spring-boot)

**Runtime configuration management for Java — change config values without restarting your application.**

MARZ is a Spring annotation library that enables true JVM-level hot-swapping of configuration values. Annotate a field with `@Marz`, point it at a config file, and the value updates in memory shortly after the file changes. No restart. No refresh endpoint. No SDK calls. Just an annotation.

## How It's Different

| Approach | Mechanism | Restart Required? | Granularity |
|----------|-----------|-------------------|-------------|
| Spring `@RefreshScope` | Recreates entire bean | Actuator `/refresh` call | Bean-level |
| LaunchDarkly / Unleash | SDK method calls | No | Per-evaluation |
| Spring Cloud Config | Properties reload | Yes (or actuator) | Application-level |
| **MARZ** | **`volatile` field write, triggered by OS file events** | **No** | **Field-level** |

MARZ uses OS-level file change detection (`WatchService` — inotify on Linux, kqueue on macOS) combined with an index from config keys to the fields that use them. When a config file changes, MARZ reads and parses the whole file, compares it with the last accepted version, and writes only the fields bound to keys that changed **in that file**. The same key in another file is a separate setting.

**Read path:** your code reads a plain `volatile` field. No IO, no network call, no lookup.

## Quick Start (5 minutes)

### 1. Add the dependency

```xml
<dependency>
    <groupId>com.mymarz</groupId>
    <artifactId>marz-spring-boot-starter</artifactId>
    <version>0.1.3</version>
</dependency>
```

### 2. Create a config file

```yaml
# config/marz.yml
feature:
  new-checkout:
    enabled: true
rate:
  limit:
    max-requests: 200
```

### 3. Annotate your fields

```java
@Service
public class CheckoutService {

    @Marz(key = "feature.new-checkout.enabled", source = "file://config/marz.yml")
    private volatile boolean newCheckoutEnabled = false;

    @Marz(key = "rate.limit.max-requests", source = "file://config/marz.yml")
    private volatile int maxRequests = 100;

    public void processOrder(Order order) {
        if (newCheckoutEnabled) {
            // new checkout flow — toggle this by editing the YAML
        }
    }
}
```

### 4. Run your app and change the YAML

Edit `config/marz.yml` while your app is running. The field value updates after a 50 ms debounce plus the time the operating system takes to report the change — no restart, no refresh endpoint, no downtime. On Linux that is normally well under a second; Java [leaves the timing to the platform](https://docs.oracle.com/en/java/javase/17/docs/api/java.base/java/nio/file/WatchService.html), and macOS can take several seconds.

## Architecture: Event-Driven Targeted Swap

MARZ reacts to file events, with a periodic checksum as a backup:

```
Config file changes
        │
        ▼
WatchService (OS events: inotify/kqueue)      Backup checksum every 60s
        │                                              │
        └──────────────────────┬───────────────────────┘
                               ▼
Read and parse the whole file ── not valid? ──► keep the last accepted settings, retry
                               │
                               ▼
Compare with the last accepted settings
                               │
                               ▼
For each changed key: fields bound to this file and key
                               │
                               ▼
Convert the value, write the volatile field
                               │
                               ▼
MarzEvent published (Spring ApplicationEvent)
```

If your YAML has 200 keys and you change 1, all 200 are read, parsed and compared, but only the fields bound to that 1 key are written.

### What it costs

| Scenario | Work |
|----------|------|
| Your code reads a `@Marz` field | One `volatile` read |
| File source, nothing changes | A blocked watcher thread, plus one file read and checksum every 60s (30s when the file system cannot be watched) |
| File source, any change | One or two reads and one parse of the whole file, then one field write per binding of each changed key |
| HTTP source | One conditional request per poll (`marz.safety-net-interval-ms`) |

We have not published benchmarks yet. Measure with your own file sizes and platform before relying on a latency figure.

### When a document cannot be used

| The source is… | What happens |
|----------------|--------------|
| Missing, unreadable, or an HTTP error | Every field keeps its value. MARZ keeps retrying. |
| An HTTP response that is [too large or too slow](#http-sources) | The same. The part that arrived is not used. |
| Malformed, followed by extra content, or its root is not a map (an explicit `null` included) | Every field keeps its value. The log names the position of the error, not the content. |
| An HTML or XML page from an HTTP source | Every field keeps its value, even if the status is 200. Proxies and login pages can answer in place of the config server. |
| Blank, after it had settings | Every field keeps its value, because a blank file is usually one that is still being written. |
| Valid, without a key it used to have | That key is removed: see [removed keys](#default-values--removed-keys). |

To remove every setting on purpose, use `{}`, or a file that contains only a comment.

### Tiered Source Resolution

MARZ automatically selects the best change detection strategy for your environment:

| Mode | Detection | When |
|------|-----------|------|
| **A: WatchService** | OS inotify/kqueue | Local files, Docker volumes, K8s ConfigMaps |
| **B: Platform Push** | WebSocket | `source="platform://marz"` (experimental) |
| **C: CRC32 Poll** | Periodic checksum | Every 30s, when the file system cannot be watched |

`SourceStrategyResolver` picks the mode at startup. In a writable directory it creates and deletes a small temp file to test whether events arrive. In a read-only directory or a ConfigMap mount it only registers the watch, and the 60s checksum remains as the backup.

## Annotation Reference

```java
@Marz(
    key = "feature.dark-mode.enabled",      // Required: config key to resolve
    source = "file://config/marz.yml",      // Config source URI (default: platform://marz)
    defaultValue = "false",                 // Fallback when the source or key is missing
    min = "", max = "",                     // Permitted range of a numeric field (default: no limit)
    type = MarzType.INFERRED,               // Auto-detected from field. Only RECORD has an effect, see below
    description = "Enable dark mode",        // Human-readable label for dashboard
    sensitive = false                       // Mask value in logs, events and platform reports
)
private volatile boolean darkModeEnabled;   // Fields MUST be volatile
```

Two more attributes are declared but have **no effect yet**: `safetyNetInterval` does not change how often a source is read, and `requiresApproval` does not block or delay any change.

### Compile-time check (optional)

MARZ always checks at startup that a `@Marz` field is `volatile` and neither `static` nor `final`. An annotation processor can report the same mistakes when you compile:

```text
@Marz field CheckoutSettings.checkoutEnabled must be volatile.
Add 'volatile' before the field type.
```

It is a separate JAR with the classifier `processor`, and runs only if you add it to the annotation processor path. It generates no code, changes no classes, and is not part of your application at runtime.

**Maven**

```xml
<plugin>
    <groupId>org.apache.maven.plugins</groupId>
    <artifactId>maven-compiler-plugin</artifactId>
    <configuration>
        <annotationProcessorPaths>
            <path>
                <groupId>com.mymarz</groupId>
                <artifactId>marz-spring-boot-starter</artifactId>
                <version>0.1.3</version>
                <classifier>processor</classifier>
            </path>
            <!-- your other processors, for example Lombok -->
        </annotationProcessorPaths>
    </configuration>
</plugin>
```

With `annotationProcessorPaths`, Maven no longer finds processors among your dependencies. If you use others, such as Lombok or `spring-boot-configuration-processor`, list them there too.

**Gradle**

```groovy
dependencies {
    implementation 'com.mymarz:marz-spring-boot-starter:0.1.3'
    annotationProcessor 'com.mymarz:marz-spring-boot-starter:0.1.3:processor'
}
```

For `@Marz` fields in test sources, add the same coordinates to `testAnnotationProcessor`. The Maven setup covers both.

The compiler does not show local and anonymous classes to annotation processors, so mistakes there are still found at startup only.

### Supported Types

`boolean`, `String`, `int`, `long`, `double`, JSON objects written as text (deserialized via Jackson), and [records](#records-several-settings-at-once) that take a map of the document.

### Permitted range

Declare `min`, `max` or both to reject numbers that would break your application. Both bounds are inclusive.

```java
@Marz(key = "rate.limit.max-requests", source = "file://config/marz.yml",
      defaultValue = "100", min = "1", max = "10000")
private volatile int maxRequests;

@Marz(key = "sampling.ratio", source = "file://config/marz.yml",
      defaultValue = "0.1", min = "0", max = "1")
private volatile double samplingRatio;

@Marz(key = "cache.ttl-ms", source = "file://config/marz.yml", defaultValue = "5000", min = "0")
private volatile long cacheTtlMs;       // no upper bound
```

- **While the application runs**, a value outside the range is handled like one that cannot be converted: the field keeps its last accepted value, a failure `MarzEvent` is published with a `MarzRangeException`, and the key is retried. Other keys in the same update still apply. The platform receives the reason `OUT_OF_RANGE`.
- **At startup**, a source value outside the range is logged and the field takes its `defaultValue`, else its field initializer. An initializer outside the range is kept with a warning, so declare a `defaultValue`.
- **Mistakes in the annotation stop the startup** with an `IllegalStateException`: a bound that is not a number of the field's type, `min` greater than `max`, a `defaultValue` that is not a number in the range, or a bound on a field that is not `int`, `long`, `double` or one of their wrappers.

Bounds are strings so that every `long` can be written exactly. On a `double` field with a bound, `NaN` and infinite values are rejected as well. A field without `min` and `max` accepts the same values as before.

### Records: several settings at once

Two fields are always updated one after the other. If settings must agree, such as a lower and an upper limit, put them in a record and declare the field with `type = MarzType.RECORD`:

```yaml
bounds:
  min: 1
  max: 5
```

```java
record Bounds(int min, int max) {
    Bounds {
        if (min > max) throw new IllegalArgumentException("min is greater than max");
    }
}

@Marz(key = "bounds", type = MarzType.RECORD, source = "file://config/marz.yml",
      defaultValue = "{\"min\": 1, \"max\": 5}")
private volatile Bounds bounds;

public boolean accepts(int value) {
    Bounds current = bounds;            // read the field once per operation
    return value >= current.min() && value <= current.max();
}
```

A document either replaces the whole record, once, or does not change it. All values come from that one document. The record you have read never changes, so an operation that has started continues with the same values.

| The document has... | What happens |
|---------------------|--------------|
| A valid value for every component | The field gets a new record, unless all values are the same as before. One `MarzEvent` with the key of the field follows. |
| A component that is missing, `null`, a map or a list, has the wrong type, or is there more than once | The record stays as it is. A failure `MarzEvent` is published, the source counts it as one pending setting, and it is tried again. Other settings in the document are updated. |
| Values for which the constructor throws an exception | The same. Use this to check values against each other. |
| Nothing with this key | As for any [removed key](#default-values--removed-keys): the `defaultValue` if there is one, else the record stays. An empty map or `null` is not a removal, but an invalid record. |

- **At startup**, a record that is missing or invalid is replaced by the `defaultValue`, else by the field initializer. Without either, the field is `null` until a document has a valid record, and your code has to expect that. A `defaultValue` or an initializer that is not a complete, valid record stops the startup.
- **Components** can be `String`, `boolean`, `int`, `long` and `double`, or their wrappers. All of them are required. Other entries in the map are ignored.
- **Notation**: a YAML or JSON map, dotted keys such as `bounds.min=1` in a `.properties` file, or JSON text in one value: `bounds: '{"min": 1, "max": 5}'`. If a document has the same component in two of these forms, the record is rejected.
- **Events and logs** name the record but have no values: `getOldValue()` and `getNewValue()` return `null`, or `***` if the record is masked. Read the field instead.
- **Sensitive settings**: if a component is also bound to a `sensitive` field of its own, the record is masked in platform reports. If the record is `sensitive`, so are fields that are bound to its components.
- The default of a record is never written to a file, and the platform cannot change a record.

**From JSON text to a map:** a field with a record type and without `type = MarzType.RECORD` accepts only JSON text, as before. Add the type first: it accepts both forms, so you can change the document at any time afterwards. Jackson annotations on the record are not used any more, and the components are limited to the types above.

#### Settings without a common parent

If the settings are in different places of a document, name the setting of each component. The document stays as it is:

```yaml
quota: {min: 1}
burst: {max: 10}
```

```java
record Limits(@Marz(key = "quota.min", min = "0") int min, @Marz(key = "burst.max") int max) {
    Limits {
        if (min > max) throw new IllegalArgumentException("min is greater than max");
    }
}

@Marz(key = "limits", type = MarzType.RECORD, defaultValue = "{\"min\": 1, \"max\": 10}")
private volatile Limits limits;
```

Everything above applies, with these differences:

- The key of the field, here `limits`, is only the name of the record in events, logs and platform reports. It is not looked up in the document. In a `defaultValue`, use the names of the components.
- **All settings have to be in the document.** If one or all of them are missing, the record stays as it is and counts as pending. The `defaultValue` is used at startup only.
- `key`, `min`, `max` and `sensitive` of a component are used. A value outside the range is rejected like any other invalid value.
- All settings come from the source of the field. A component that declares another `source`, or a `defaultValue` of its own, stops the startup.

**From separate fields to a record:** replace the fields, such as `@Marz(key = "quota.min") volatile int min`, with one field as above, and read it once per operation. Fields that are bound to one of the settings elsewhere can stay, but are updated on their own. **To go back**, restore the separate fields. The document needs no change in either direction.

### Supported Config Sources

| Source | URI Scheme | Example |
|--------|-----------|---------|
| Local file (YAML) | `file://` | `file:///etc/app/config.yml` |
| Local file (JSON) | `file://` | `file://config/flags.json` |
| Local file (Properties) | `file://` | `file://config/app.properties` |
| Classpath | `classpath:` | `classpath:config.properties` |
| HTTP endpoint | `http://` / `https://` | `https://config-server/api/v1/config` |
| MARZ Platform | `platform://marz` | Connects to commercial SaaS dashboard |

### Default values & removed keys

`defaultValue` is the fallback used at startup when the key is missing from the source (or the source is unreachable). It also defines what happens if a key is **later removed** from the source while the app is running:

| Situation | Behavior |
|-----------|----------|
| Key present in source | The source value is applied (and coerced to the field type). |
| Key missing at startup / source unreachable | The field takes `defaultValue` (if declared), else its field initializer. |
| Key **removed** from the source at runtime | If `defaultValue` is declared, the field **reverts to it**; otherwise the field **retains its current value**. A removed key never writes `null` to a primitive field. |
| Value can't be converted (e.g. `"abc"` for an `int`) or is outside the [permitted range](#permitted-range) | The field keeps its value, a failure `MarzEvent` is published, and the key is retried — other keys in the same update still apply. |

MARZ reads your config files and does not change them. To let it add missing keys with their `defaultValue` at startup, set `marz.write-back-enabled: true`. A default is written only if it could be converted and was applied to the field. It goes to the file the field reads, which for a field without its own `source` is `marz.default-source`. A key that is already in the file is never replaced at startup, even if its value cannot be used. A setting is not written if any field bound to it is `sensitive`, or if its fields declare different defaults, because one of them would then change at the next start. A default is not written either once the bean that declared it is gone. If beans are added or removed while a file is being updated, these rules are checked again before anything is written, so a value that has just become sensitive does not reach a temporary file either. Rewriting a YAML file loses its comments.

## Common Pitfalls

| Pitfall | What happens | Fix |
|---------|--------------|-----|
| **Forgetting `volatile`** | App fails fast at startup with `IllegalStateException` | Every `@Marz` field **must** be declared `volatile` (`private volatile` is the convention). This is enforced — the JMM can't guarantee cross-thread visibility of a background write without it. Only `volatile` is required; the field may use any access modifier. The optional [compile-time check](#compile-time-check-optional) finds it earlier. |
| **AOP-proxied beans** (`@Transactional`, `@Cacheable`, `@Async`) | Fully supported | MARZ unwraps the proxy and binds the **target** instance, so initial values apply and swaps are visible through proxied methods. No action needed. |
| **Non-singleton scope** (`prototype`, `request`, `session`) | App fails fast with an actionable message | `@Marz` is supported on **singleton** beans only in this release. Move the field to a singleton, or make the bean a singleton. Support for other scopes (via weak references, so short-lived instances aren't pinned) is planned for a future release. |
| **Copying a value in a constructor or `@PostConstruct`** | The copy holds the field initializer and never changes | MARZ sets the first value *after* initialization callbacks. Read the field where you use it. A component that copied its settings at startup, such as a connection pool, needs its own code to reconfigure itself, for example in a `MarzEvent` listener. |
| **Reading a field twice in one operation** | The value can change between the two reads | Copy it to a local variable at the start of the operation. To limit the value itself, declare a [permitted range](#permitted-range). |
| **Related settings** | Fields are updated one at a time, so a request can see a new value next to an old one | Bind settings that must agree to one [record](#records-several-settings-at-once), and read that field once per operation. |
| **Kubernetes `subPath` ConfigMap mounts** | The file never updates (a Kubernetes limitation, not MARZ) | Mount the ConfigMap as a **directory** (no `subPath`). See [Running on Kubernetes](#running-on-kubernetes). |

## Running on Kubernetes

MARZ detects Kubernetes ConfigMap updates **without a restart**. ConfigMap volumes update by atomically swapping a `..data` directory symlink rather than rewriting the file in place; MARZ watches for that swap and re-reads through the symlink, also on the read-only mount that Kubernetes provides. A 60s checksum is the backup.

This covers detection **inside the pod**. Kubernetes itself takes time to update the mounted files after you change the ConfigMap, [up to the kubelet sync period plus its cache delay](https://kubernetes.io/docs/concepts/configuration/configmap/#mounted-configmaps-are-updated-automatically), which is often a minute or more.

```yaml
# Deployment — mount the ConfigMap as a DIRECTORY (not subPath)
volumeMounts:
  - name: marz-config
    mountPath: /etc/marz        # @Marz(source = "file:///etc/marz/marz.yml")
volumes:
  - name: marz-config
    configMap:
      name: marz-config
```

```java
@Marz(key = "feature.new-checkout.enabled", source = "file:///etc/marz/marz.yml")
private volatile boolean newCheckoutEnabled = false;
```

> **⚠️ `subPath` caveat:** A ConfigMap mounted with `subPath` is copied once at pod start and **never updated** by Kubernetes — no tool can hot-swap it. Mount the ConfigMap as a directory (as above) so live updates propagate. MARZ logs the resolved mount mode (`KUBERNETES_CONFIGMAP` vs `PLAIN_FILE`) at startup.

## Listening for Changes

```java
@EventListener
public void onConfigChange(MarzEvent event) {
    if (event.isFailure()) {
        log.warn("{} from {} was rejected", event.getKey(), event.getConfigSource());
    } else {
        log.info("{} from {} changed", event.getKey(), event.getConfigSource());
    }
}
```

A change event fires **after** the field holds the new value. If the value cannot be converted, is outside the permitted range, or cannot be written, you get a failure event instead and the field keeps its old value. An exception in your listener is logged and does not undo the change.

For `sensitive = true`, `getOldValue()` and `getNewValue()` return `***`. If several fields share a source and key, one sensitive field is enough to mask the setting for all of them, until the last of these fields is gone. A listener that needs the real value calls `getUnmaskedNewValue()`; do not log the result. Masking guards against accidents. Keep secrets in a secrets manager.

Startup logs name each field and its key, never the value. HTTP source URLs are logged without user info, query and fragment, but the path is shown, so do not put a token there.

## Source Health

`isAvailable()` tells whether a source might be usable: whether a file is readable, or an HTTP source has settings or has not failed often. It stays `true` for a malformed file, and for an HTTP source that serves its last settings while every poll fails. To see whether the settings are up to date, inject `ConfigSourceResolver`:

```java
sourceResolver.getSourceStatuses().forEach((name, status) ->
        log.info("{}: last valid {}, failing: {}", name, status.lastSuccess(), status.isFailing()));
```

| `SourceStatus` | Meaning |
|----------------|---------|
| `lastCheck` | When MARZ last read the source, with any result. An HTTP poll that is skipped because the source backs off is not a check. |
| `lastSuccess` | When the source was last found valid: a valid document (which can be empty), an unchanged checksum, or a `304`. `null` if it never was. |
| `lastChange` | When a check last changed a field while the application was running. Values loaded at startup do not count. |
| `consecutiveFailures`, `failure` | How many checks have failed since the last success, startup included, and why the last one did: `NOT_FOUND`, `UNREADABLE`, `BLANK`, `INVALID`, `TOO_LARGE`, `TIMEOUT`, `HTTP_STATUS`, `CONNECTION` or `UNEXPECTED`. |
| `pendingSettings` | How many settings were rejected by a field and will be tried again. The source itself is fine then. |
| `totals` | Counts of checks and of applied, partly applied and rejected settings. |

- **Names** such as `file-1` or `http-2` do not tell the location, which can be confidential. The log at startup does: `Config source http-2 is https://config-server/api/v1/config`. A name can differ at the next start.
- A valid source does not mean that all fields of a setting agree. Use `MarzRegistry.getSettingStates()` for that.
- Reading the status never reads the source, and does not wait for a check.
- A file is checked when it changes and at every backup checksum, so `lastSuccess` of a healthy file can be up to 60s old.

### Actuator and Micrometer (optional)

```yaml
marz:
  health:
    enabled: false      # Add marzSources to /actuator/health (default: false)
  metrics:
    enabled: true       # Publish marz.source.* meters if there is a MeterRegistry (default: true)
```

The starter does not add either library. Without them, these settings have no effect. Reading the health or the meters never checks a source, and does not delay an update.

**Health** shows the status of each source by name. It is `UP`, or `DEGRADED` when the last check of a source failed or a setting is pending. It is never `DOWN`, because the application still has its last accepted settings. By default, Spring Boot leaves `DEGRADED` out of the overall status and answers with HTTP status 200, and the liveness and readiness groups do not contain `marzSources`. If you want a degraded source to count, set `management.endpoint.health.status.order`.

**Metrics** need a `MeterRegistry` bean. Actuator creates one, or you declare your own. A registry gets all of these meters or none: if it, or a registry behind a composite one, already has a meter with one of these names, from your application or from another application context, it stays as it is, and the log says that the metrics are left out. Names that your meter filters produce are recognized too. When the context is closed, only the meters that MARZ created are removed, not one that has replaced them.

| Meter | Unit | Tags |
|-------|------|------|
| `marz.source.checks` (count and time) | One check of one source, the load at startup included. The time is for reading it, not for updating fields. | `transport`, `outcome`: `valid`, `failed` |
| `marz.source.updates` (counter) | One setting that a check tried to change while the application was running | `transport`, `outcome`: see below |
| `marz.source.failing` (gauge) | Sources whose last check failed | `transport` |
| `marz.source.pending` (gauge) | Settings that a field rejected, and that will be tried again | `transport` |
| `marz.source.age` (gauge) | The longest time since a source was last found valid. `NaN` if none was yet: see `marz.source.failing` | `transport` |

`transport` is `file`, `http` or `classpath`. The `outcome` of a setting is `applied` if a field changed and none rejected the value, `partial` if a field changed and another one rejected it, and `rejected` if no field changed and at least one rejected it. A pending setting counts as `rejected` each time it is tried again without effect. These are not counted: unchanged documents, keys that no field uses, values that all fields already have, polls that are skipped, and changes sent by the platform.

A useful alert is `marz.source.failing` above 0 for several minutes. The health shows which source it is.

## Configuration

```yaml
# application.yml
marz:
  enabled: true                    # Master switch (default: true)
  default-source: file:///etc/myapp/config.yml   # Used by fields that do not name a source
  safety-net-interval-ms: 60000    # How often HTTP sources are polled (file sources ignore it)
  write-back-enabled: false        # Let MARZ change your config files (default: false)
```

### HTTP sources

```yaml
marz:
  http:
    max-response-bytes: 1048576      # Largest accepted response (default: 1 MiB)
    https-only: false                # Refuse http:// sources (default: false; recommended in production: true)
    allow-loopback-http: false       # With https-only, still accept http:// to localhost, for development
```

- **Size.** The limit counts the bytes of the body as they arrive, and applies to the first load and to every poll. A response over the limit is handled like a failed request: the transfer is closed, nothing of it is used, and every field keeps its value. At startup, the fields take their defaults. **Before you upgrade, check the size of your documents. If one is larger than 1 MiB, set `max-response-bytes` first:** a running application would keep its last settings, but one that starts would use its defaults. For YAML there is also the parser's own limit of 3,145,728 characters.
- **Time.** A response must be complete within 10 seconds, from connecting to the last byte. This is not configurable.
- **Transport.** By default, `http://` sources work as before. **For production, we recommend `https-only: true` with `allow-loopback-http: false`,** because plain HTTP lets anyone on the network path change your settings. With `https-only: true`, a field or `marz.default-source` with an `http://` URL stops the startup with an `InsecureSourceException`, before any request is sent. An HTTPS source that is only offline does not stop it. `allow-loopback-http` accepts `localhost`, `127.0.0.0/8` and `[::1]`, but no other name that leads to this machine.
- Redirects are not followed, and certificates and host names are checked as usual in Java.

These settings do not apply to the WebSocket connection to the platform.

### Platform connection (experimental)

The agent starts only when `marz.platform.api-key` is set. Do not use it in production yet.

```yaml
marz:
  platform:
    api-key: ${MARZ_API_KEY}
    environment: production
    override-local-sources: false  # Let the platform change fields bound to files or HTTP (default: false)
```

While connected, the agent sends the host name and IP address, the application name, the source locations, and the current values of settings that are not marked `sensitive`. The platform can change only fields declared with a platform source, unless you set `override-local-sources: true`. A platform message changes only beans that existed when it arrived, for all of its keys. A bean created while the message is applied gets the next change.

**The platform server does not support this message format yet.** An application can be shown as online, and its heartbeats can be acknowledged, although none of its settings were stored and `agreement` was ignored. This section describes what the starter sends. Before you rely on it, check that your receiver supports it.

#### How values are written

Every message is standard JSON:

- `NaN` and the infinities, which JSON has no numbers for, are the strings `"NaN"`, `"Infinity"` and `"-Infinity"`. In `REGISTER`, `type` tells them from a text setting.
- Arrays, lists and maps are JSON arrays and objects. The same rules apply to their elements. A map key can be text, an integer or an enum constant.
- A `char[]` is a string.
- An object of another class is a string with the result of its `toString()`.

A few values cannot be written this way: text with half of a surrogate pair, a map with other keys or with two keys that have the same text, more than 500 nested levels, or an object whose `toString()` fails. Such a value is left out, and every other setting is still sent. In `REGISTER`, the entry of the setting has `"unsupported": true` and no `currentValue`. In `HEARTBEAT`, the key is not in `values`, but in the list `"unsupported": ["key"]`. As with `agreement` below, a receiver must drop the last value it has. The field itself is not affected, and the value is sent again as soon as it can be written. The log names the key once, never the value. A `sensitive` setting is always sent as `***`, so this does not happen to it.

A setting whose key contains half of a surrogate pair is in neither message, because the key cannot be sent, and a replacement could be the key of another setting. The log says so once. The setting itself works as usual.

#### Settings whose fields disagree

Fields that share a source and key can hold different values, for example when one of them rejected a value outside its [permitted range](#permitted-range). Such a setting has no single value, so neither message reports one:

| Fields of the setting | `REGISTER`, in the entry of the setting | `HEARTBEAT` |
|-----------------------|-----------------------------------------|-------------|
| Hold the same value (which can be `null`) | `currentValue` | The key is in `values` |
| Hold different values | No `currentValue`, but `"agreement": "MIXED"` | The key is not in `values`, but in `agreement`: `{"rate.limit": "MIXED"}` |
| Cannot be compared, for example text and a number | The same, with `UNKNOWN` | The same, with `UNKNOWN` |
| Any of these, if the setting is `sensitive` | `currentValue` is `***`, and `agreement` as above | `values` contains `***`, and `agreement` as above |
| Read the key from more than one source | One entry for each source | The key is not in the message |

A receiver that keeps the last value of a key must drop it when `agreement` names the key. The next message without the key in `agreement` has the new common value. `agreement` is absent when it has nothing to report, so a message about fields that agree has the same structure as before.

In Java, use `MarzRegistry.getSettingStates()`, which returns the state of every setting. `getSettingStatesByKey()` does the same by key, without the keys that are read from more than one source.

**When you upgrade:** `getSettingSnapshots()` and `getStateSnapshot()` now leave out settings whose fields disagree, where they used to return the value of one field. Check with `containsKey` before you use an entry: a setting whose fields all hold `null` is still included.

## Thread Safety

Your code reads a `volatile` field, without locks. Writes come from background threads: each source processes its changes one at a time, and competing writes to one field are serialized with a lock, so the field, the event and the reported state agree. There is no transaction across fields.

When Spring destroys a bean, MARZ stops writing to its fields before the bean's destroy methods run, also when an update is in progress. The other beans still receive that update.

## Core Components

| Component | Responsibility |
|-----------|---------------|
| `@Marz` | Field-level annotation declaring config binding |
| `MarzRegistry` | Index of settings (source + key) and the fields bound to them |
| `FieldBinding` | Record of one bound field: bean, type, key, source, last written value |
| `FileConfigSource` | WatchService-based file change detection + diff |
| `TypeCoercer` | String → target type conversion with validation |
| `MarzBeanPostProcessor` | Spring lifecycle hook that scans and registers fields |
| `MarzAutoConfiguration` | Spring Boot auto-configuration entry point |
| `ConfigFormatParser` | YAML, JSON, and properties parsing |
| `MarzFieldProcessor` | Optional compile-time check of `@Marz` fields, in a separate JAR |

## Requirements

- Java 17+
- Spring Boot 3.x (Actuator and Micrometer are optional)
- Spring Framework 6.x
- Jackson 2.x, see below

### Jackson version

The starter is built and tested with Jackson 2.21.10. 2.21 is a long-term support line, [open until at least January 2028](https://github.com/FasterXML/jackson/wiki/Jackson-Releases).

**Your application decides which version it uses.** A BOM in your build overrides the version the starter declares, in either direction and without a warning. Spring Boot 3.3.5 manages Jackson 2.17.2, so an application on its BOM gets 2.17.2. The starter works with it, and CI runs the consumer checks with both versions, but the 2.17 line is closed and no longer gets security fixes.

To use a supported version, set it for all Jackson modules together. With `spring-boot-starter-parent` as the parent:

```xml
<properties>
    <jackson-bom.version>2.21.10</jackson-bom.version>
</properties>
```

If you import `spring-boot-dependencies` instead, that property has no effect. Import the Jackson BOM **before** it, because Maven uses the first import that manages an artifact:

```xml
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>com.fasterxml.jackson</groupId>
            <artifactId>jackson-bom</artifactId>
            <version>2.21.10</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
        <!-- spring-boot-dependencies goes here -->
    </dependencies>
</dependencyManagement>
```

Do not set a version on `jackson-databind` alone: Core and Annotations would stay on the version of the other BOM. Databind and Core must have the same version. Annotations has had no patch releases since 2.20, so Annotations 2.21 is the right one for 2.21.10. To see what your application uses:

```bash
mvn dependency:tree -Dincludes="com.fasterxml.jackson*"
```

## Building from Source

```bash
git clone https://github.com/NAMAN143-code/mymarz.git
cd mymarz
mvn clean install
```

Then run the [consumer checks](consumer-checks/README.md), which use the built JAR in a separate application.

## Project Status

The open-source annotation library is implemented and functional. A commercial SaaS platform (web dashboard, RBAC, audit logging, multi-instance management) is in development.

**Architecture documentation:** [Confluence — Software Development space](https://n-solution.atlassian.net/wiki/spaces/SD/overview)

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md) for guidelines.

## License

[Apache License 2.0](LICENSE)

---

Built by [Naman Sharma](https://github.com/NAMAN143-code) for Java teams who are tired of restarting apps to change a config value.
