package com.mymarz.core;

import com.mymarz.type.TypeCoercer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** The field, the event, the reported state and the returned outcome always tell the same story. */
@ExtendWith(OutputCaptureExtension.class)
class ApplyOutcomeTest {

    private static final String SOURCE = "file:///c.yml";
    private static final String SECRET = "hunter2-placeholder";

    static class Holder {
        volatile int count = 1;
        private volatile int unreachable = 1;
    }

    private final List<MarzEvent> events = new CopyOnWriteArrayList<>();
    private final MarzRegistry registry = new MarzRegistry(e -> events.add((MarzEvent) e), new TypeCoercer());
    private final Holder holder = new Holder();

    private void bind(MarzRegistry target, String fieldName, boolean sensitive) throws Exception {
        Field f = Holder.class.getDeclaredField(fieldName);
        target.register("k", new FieldBinding(holder, "Holder", fieldName, f,
                new AtomicReference<>(1), int.class, "k", SOURCE, sensitive));
    }

    @Test
    @DisplayName("success: field, state, event and outcome all show the new value")
    void success() throws Exception {
        bind(registry, "count", false);

        assertThat(registry.onSourceChange(SOURCE, Map.of("k", "5"))).isEmpty();

        assertThat(holder.count).isEqualTo(5);
        assertThat(registry.getStateSnapshot().get("k").value()).isEqualTo(5);
        assertThat(events).singleElement().satisfies(e -> {
            assertThat(e.isFailure()).isFalse();
            assertThat(e.getNewValue()).isEqualTo(5);
        });
    }

    @Test
    @DisplayName("a failed field write is reported as a failure and does not advance the state")
    void failedWrite() throws Exception {
        bind(registry, "unreachable", false); // private and never made accessible

        assertThat(registry.onSourceChange(SOURCE, Map.of("k", "5"))).containsExactly("k");

        assertThat(holder.unreachable).isEqualTo(1);
        assertThat(registry.getStateSnapshot().get("k").value()).isEqualTo(1);
        assertThat(events).singleElement().matches(MarzEvent::isFailure);
        assertThat(registry.onPlatformChange(Map.of("k", "5"), true)).containsEntry("k", ApplyFailure.WRITE_FAILED);
    }

    @Test
    @DisplayName("a listener that throws does not turn an applied change into a failure")
    void listenerFailure() throws Exception {
        MarzRegistry withBadListener = new MarzRegistry(e -> { throw new IllegalStateException(SECRET); }, new TypeCoercer());
        bind(withBadListener, "count", false);

        assertThat(withBadListener.onSourceChange(SOURCE, Map.of("k", "5"))).isEmpty();
        assertThat(holder.count).isEqualTo(5);
        assertThat(withBadListener.onSourceChange(SOURCE, Map.of("k", "bad"))).containsExactly("k");
        assertThat(holder.count).isEqualTo(5);
    }

    @Test
    @DisplayName("a repeated failure is logged as an error once, even next to a field that accepts the value")
    void failureLoggedOnce(CapturedOutput output) throws Exception {
        Field f = Holder.class.getDeclaredField("count");
        registry.register("k", new FieldBinding(holder, "Holder", "text", null,
                new AtomicReference<>(""), String.class, "k", SOURCE, false));
        registry.register("k", new FieldBinding(holder, "Holder", "count", f,
                new AtomicReference<>(1), int.class, "k", SOURCE, false));

        for (int i = 0; i < 3; i++) registry.onSourceChange(SOURCE, Map.of("k", "bad"));

        assertThat(output.getOut().split("could not apply key 'k'", -1)).hasSize(2);
    }

    @Test
    @DisplayName("a rejected sensitive value appears in no log line, event text, getter or exception")
    void rejectedSensitiveValue(CapturedOutput output) throws Exception {
        bind(registry, "count", true);

        registry.onSourceChange(SOURCE, Map.of("k", SECRET));

        MarzEvent event = events.get(0);
        assertThat(event.isFailure()).isTrue();
        assertThat(event.toString()).doesNotContain(SECRET);
        assertThat(String.valueOf(event.getNewValue())).doesNotContain(SECRET);
        for (Throwable t = event.getFailure(); t != null; t = t.getCause()) {
            assertThat(String.valueOf(t.getMessage())).doesNotContain(SECRET);
        }
        assertThat(output.getAll()).contains("could not apply key 'k'").doesNotContain(SECRET);
    }

    @Test
    @DisplayName("an applied sensitive value is masked in the log and in the event")
    void appliedSensitiveValue(CapturedOutput output) throws Exception {
        bind(registry, "count", true);

        registry.onSourceChange(SOURCE, Map.of("k", "918273"));

        assertThat(holder.count).isEqualTo(918273);
        assertThat(events.get(0).getNewValue()).isEqualTo("***");
        assertThat(events.get(0).getUnmaskedNewValue()).isEqualTo(918273);
        assertThat(output.getAll()).contains("changed [k] *** -> ***").doesNotContain("918273");
    }

    @Test
    @DisplayName("credentials in a source URI are removed")
    void uriRedaction() {
        assertThat(Redaction.uri("https://me:pw@host:8443/config?token=abc#x")).isEqualTo("https://host:8443/config?***");
        assertThat(Redaction.uri("wss://host/agent")).isEqualTo("wss://host/agent");
        assertThat(Redaction.uri("file:///etc/a.yml")).isEqualTo("file:///etc/a.yml");
        assertThat(Redaction.uri(null)).isNull();
        assertThat(new MarzEvent(this, "k", 1, 2, "https://me:pw@host/c", false).getConfigSource())
                .isEqualTo("https://host/c");
    }
}
