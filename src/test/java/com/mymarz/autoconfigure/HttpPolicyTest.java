package com.mymarz.autoconfigure;

import com.mymarz.annotation.Marz;
import com.mymarz.source.InsecureSourceException;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** The {@code marz.http.*} properties, from the configuration to the request. */
@Timeout(60)
@ExtendWith(OutputCaptureExtension.class)
class HttpPolicyTest {

    static class DefaultSource {
        @Marz(key = "limit", defaultValue = "3") volatile int limit;
    }

    /** Port 1 is reserved, so nothing answers there. */
    static class DeclaredHttp {
        @Marz(key = "limit", source = "http://user-marker:pass-marker@127.0.0.1:1/config?token=query-marker", defaultValue = "3")
        volatile int limit;
    }

    static class DeclaredHttps {
        @Marz(key = "limit", source = "https://127.0.0.1:1/config", defaultValue = "3") volatile int limit;
    }

    private final AtomicInteger requests = new AtomicInteger();
    private HttpServer server;
    private String uri;
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(MarzAutoConfiguration.class));

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            byte[] body = "limit: 9\n".getBytes(StandardCharsets.US_ASCII);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        uri = "http://127.0.0.1:" + server.getAddress().getPort() + "/config.yml";
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    @DisplayName("without any marz.http property, plain HTTP works as before")
    void compatibleByDefault() {
        runner.withUserConfiguration(DefaultSource.class).withPropertyValues("marz.default-source=" + uri).run(context -> {
            assertThat(context.getBean(DefaultSource.class).limit).isEqualTo(9);
            MarzProperties.Http http = context.getBean(MarzProperties.class).getHttp();
            assertThat(http.getMaxResponseBytes()).isEqualTo(1_048_576);
            assertThat(http.isHttpsOnly()).isFalse();
            assertThat(http.isAllowLoopbackHttp()).isFalse();
        });
    }

    @Test
    @DisplayName("https-only stops the startup for a default source with plain HTTP, before any request")
    void strictDefaultSource() {
        runner.withUserConfiguration(DefaultSource.class)
                .withPropertyValues("marz.default-source=" + uri, "marz.http.https-only=true").run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).rootCause().isInstanceOf(InsecureSourceException.class)
                            .hasMessageContaining(uri).hasMessageContaining("Use an https:// URL")
                            .hasMessageContaining("marz.http.allow-loopback-http=true");
                });
        assertThat(requests).hasValue(0);
    }

    @Test
    @DisplayName("https-only stops the startup for a source named by a field, without showing its credentials")
    void strictDeclaredSource(CapturedOutput output) {
        runner.withUserConfiguration(DeclaredHttp.class).withPropertyValues("marz.http.https-only=true").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).rootCause().isInstanceOf(InsecureSourceException.class)
                    .hasMessageContaining("http://127.0.0.1:1/config").message().doesNotContain("-marker");
        });
        assertThat(output).doesNotContain("-marker");
    }

    @ParameterizedTest
    @ValueSource(classes = {DeclaredHttps.class, DeclaredHttp.class})
    @DisplayName("a permitted source that is offline does not stop the startup")
    void offline(Class<?> bean) {
        runner.withUserConfiguration(bean)
                .withPropertyValues("marz.http.https-only=" + (bean == DeclaredHttps.class)).run(context ->
                        assertThat(context).hasNotFailed().hasSingleBean(bean));
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "localhost"})
    @DisplayName("a local server can be permitted with https-only")
    void loopback(String host) {
        runner.withUserConfiguration(DefaultSource.class).withPropertyValues(
                "marz.default-source=" + uri.replace("127.0.0.1", host), "marz.http.https-only=true",
                "marz.http.allow-loopback-http=true").run(context ->
                assertThat(context.getBean(DefaultSource.class).limit).isEqualTo(9));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "3000000000", "1MB"})
    @DisplayName("an unusable size limit stops the startup")
    void invalidLimit(String limit) {
        runner.withPropertyValues("marz.http.max-response-bytes=" + limit).run(context -> assertThat(context).hasFailed());
    }

    @Test
    @DisplayName("the configured size limit reaches the source")
    void configuredLimit() {
        for (int limit : new int[] {8, 9}) {
            runner.withUserConfiguration(DefaultSource.class).withPropertyValues(
                    "marz.default-source=" + uri, "marz.http.max-response-bytes=" + limit).run(context ->
                    assertThat(context.getBean(DefaultSource.class).limit).isEqualTo(limit == 9 ? 9 : 3));
        }
    }
}
