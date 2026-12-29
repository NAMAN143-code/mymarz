package com.mymarz.source;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HttpSourceOptionsTest {

    private static final HttpSourceOptions STRICT = new HttpSourceOptions(1, true, false);
    private static final HttpSourceOptions STRICT_WITH_LOOPBACK = new HttpSourceOptions(1, true, true);

    @ParameterizedTest
    @ValueSource(strings = {"http://localhost/a", "http://LOCALHOST:80/a", "HTTP://127.0.0.1/a", "http://127.255.3.4/a",
            "http://[::1]:8080/a", "http://[0:0:0:0:0:0:0:1]/a"})
    @DisplayName("only the loopback option permits plain HTTP to this machine")
    void loopback(String uri) {
        assertThatCode(() -> STRICT_WITH_LOOPBACK.check(URI.create(uri))).doesNotThrowAnyException();
        assertThatThrownBy(() -> STRICT.check(URI.create(uri))).isInstanceOf(InsecureSourceException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://example.com/a", "http://localhost.example.com/a", "http://127.0.0.1.example.com/a",
            "http://127.1/a", "http://127.0.0.256/a", "http://128.0.0.1/a", "http://0.0.0.0/a", "http://[::]/a",
            "http://[2001:db8::1]/a", "http://localhost@example.com/a", "http://10.0.0.1/a", "http:///a"})
    @DisplayName("no option of https-only permits plain HTTP to another host")
    void remote(String uri) {
        assertThatThrownBy(() -> STRICT_WITH_LOOPBACK.check(URI.create(uri))).isInstanceOf(InsecureSourceException.class);
        assertThatThrownBy(() -> STRICT.check(URI.create(uri))).isInstanceOf(InsecureSourceException.class);
        assertThatCode(() -> HttpSourceOptions.DEFAULTS.check(URI.create(uri))).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://example.com/a", "HTTPS://example.com/a", "https://localhost/a"})
    @DisplayName("HTTPS is always permitted")
    void https(String uri) {
        assertThatCode(() -> STRICT.check(URI.create(uri))).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("the size limit must be positive")
    void size() {
        assertThatIllegalArgumentException().isThrownBy(() -> new HttpSourceOptions(0, false, false));
        assertThatIllegalArgumentException().isThrownBy(() -> new HttpSourceOptions(-1, false, false));
    }
}
