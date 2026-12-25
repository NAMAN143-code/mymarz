package com.example.consumer;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import com.mymarz.annotation.Marz;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/** What an application writes to its log at startup, with DEBUG enabled for MARZ. */
@ExtendWith(OutputCaptureExtension.class)
class StartupLogTest {

    static class Ordinary {
        @Marz(key = "shared.setting")
        volatile String value;
    }

    static class Careful {
        @Marz(key = "shared.setting", sensitive = true)
        volatile String value;
    }

    @EnableAutoConfiguration
    static class App {}

    @ParameterizedTest(name = "sensitive field first: {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("neither a shared sensitive value nor the credentials of the default source are logged")
    void startup(boolean sensitiveFirst, CapturedOutput output) throws IOException {
        List<String> queries = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/config.json", exchange -> {
            queries.add(exchange.getRequestURI().getRawQuery());
            byte[] body = "{\"shared\": {\"setting\": \"value-marker\"}}".getBytes();
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        String host = "127.0.0.1:" + server.getAddress().getPort();
        Logger logger = (Logger) LoggerFactory.getLogger("com.mymarz");
        Level previous = logger.getLevel();
        Class<?>[] sources = sensitiveFirst
                ? new Class<?>[] {App.class, Careful.class, Ordinary.class}
                : new Class<?>[] {App.class, Ordinary.class, Careful.class};
        try (var context = new SpringApplicationBuilder(sources).run(
                "--logging.level.com.mymarz=DEBUG",
                "--marz.default-source=http://user-marker:pass-marker@" + host
                        + "/config.json?token=query-marker#fragment-marker")) {
            assertThat(context.getBean(Ordinary.class).value).isEqualTo("value-marker");
            assertThat(context.getBean(Careful.class).value).isEqualTo("value-marker");
        } finally {
            logger.setLevel(previous);
            server.stop(0);
        }

        assertThat(queries).contains("token=query-marker").allMatch("token=query-marker"::equals);
        String log = output.getAll();
        String ordinary = "Registered @Marz field: " + Ordinary.class.getName() + ".value key='shared.setting'";
        String careful = "Registered @Marz field: " + Careful.class.getName() + ".value key='shared.setting'";
        assertThat(log).contains(ordinary, careful, "via defaultSource 'http://" + host + "/config.json?***'");
        assertThat(log.indexOf(careful) < log.indexOf(ordinary)).as("the sensitive field registers first")
                .isEqualTo(sensitiveFirst);
        assertThat(log).doesNotContain("value-marker", "user-marker", "pass-marker", "query-marker", "fragment-marker");
    }
}
