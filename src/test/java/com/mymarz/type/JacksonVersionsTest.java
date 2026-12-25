package com.mymarz.type;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The Spring Boot BOM manages Jackson too. If only one module takes the version declared in the
 * POM, the build uses a combination that Jackson does not support, usually without any error.
 */
class JacksonVersionsTest {

    @Test
    @DisplayName("Core, Annotations and Databind resolve to the version declared in the POM")
    void oneRelease() {
        String declared = System.getProperty("expect.jackson"); // set by Surefire
        assertThat(version(ObjectMapper.class)).as("jackson-databind").isEqualTo(declared);
        assertThat(version(JsonFactory.class)).as("jackson-core").isEqualTo(declared);
        // Since 2.20, Annotations has no patch releases: 2.21.10 goes with Annotations 2.21.
        assertThat(version(JsonProperty.class)).as("jackson-annotations")
                .isIn(declared, declared.substring(0, declared.lastIndexOf('.')));
    }

    private static String version(Class<?> type) {
        return type.getPackage().getImplementationVersion(); // from the manifest of the JAR in use
    }
}
