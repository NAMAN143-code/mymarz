package com.mymarz.type;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class NumericRangeTest {

    private final TypeCoercer coercer = new TypeCoercer();

    private NumericRange range(String min, String max, Class<?> type) {
        return NumericRange.of(min, max, type, coercer);
    }

    private boolean permits(String min, String max, Class<?> type, String raw) {
        return range(min, max, type).contains(coercer.coerce(raw, type));
    }

    @ParameterizedTest(name = "int [{0}, {1}] permits {2}: {3}")
    @CsvSource({
            "1, 10, 0, false", "1, 10, 1, true", "1, 10, 5, true", "1, 10, 10, true", "1, 10, 11, false",
            "-10, -1, -11, false", "-10, -1, -10, true", "-10, -1, -1, true", "-10, -1, 0, false",
            "5, 5, 4, false", "5, 5, 5, true", "5, 5, 6, false",
            "1, '', 2147483647, true", "1, '', 0, false", "'', 10, -2147483648, true", "'', 10, 11, false",
            "' 1 ', 10, 1, true"})
    void intBoundsAreInclusive(String min, String max, String raw, boolean permitted) {
        assertThat(permits(min, max, int.class, raw)).isEqualTo(permitted);
        assertThat(permits(min, max, Integer.class, raw)).isEqualTo(permitted);
    }

    @ParameterizedTest(name = "long [{0}, {1}] permits {2}: {3}")
    @CsvSource({
            // Neighbours of 2^53 and of the limits of long are equal once they are rounded to a double.
            "'', 9007199254740992, 9007199254740992, true", "'', 9007199254740992, 9007199254740993, false",
            "'', 9223372036854775806, 9223372036854775806, true", "'', 9223372036854775806, 9223372036854775807, false",
            "-9223372036854775807, '', -9223372036854775807, true", "-9223372036854775807, '', -9223372036854775808, false"})
    void longIsComparedExactly(String min, String max, String raw, boolean permitted) {
        assertThat(permits(min, max, long.class, raw)).isEqualTo(permitted);
        assertThat(permits(min, max, Long.class, raw)).isEqualTo(permitted);
    }

    @ParameterizedTest(name = "double [{0}, {1}] permits {2}: {3}")
    @CsvSource({
            "0.1, 0.3, 0.1, true", "0.1, 0.3, 0.3, true", "0.1, 0.3, 0.30000000000000004, false",
            "0.1, 0.3, 0.09999999999999999, false", "0, 1, 1e0, true", "0, 1, 1.0000000000000002, false",
            "0, 1, -0.0, true", "-0.0, 1, 0, true", "0, 1, -4.9e-324, false",
            "0, '', 1.7976931348623157e308, true",
            "0, '', NaN, false", "0, '', Infinity, false", "0, '', 1e999, false",
            "'', 1, NaN, false", "'', 1, -Infinity, false"})
    void doubleEdges(String min, String max, String raw, boolean permitted) {
        assertThat(permits(min, max, double.class, raw)).isEqualTo(permitted);
        assertThat(permits(min, max, Double.class, raw)).isEqualTo(permitted);
    }

    @ParameterizedTest
    @ValueSource(classes = {int.class, double.class, String.class, boolean.class, BigDecimal.class})
    @DisplayName("without bounds every type and value is accepted")
    void noBounds(Class<?> type) {
        NumericRange range = range("", "", type);

        assertThat(range).isSameAs(NumericRange.NONE);
        assertThat(range.contains(null)).isTrue();
        assertThat(range.contains(Double.NaN)).isTrue();
        assertThat(range.contains("text")).isTrue();
    }

    @Test
    void nullAndTextAreNotPermittedByABound() {
        assertThat(range("0", "", Integer.class).contains(null)).isFalse();
        assertThat(range("0", "", Integer.class).contains("5")).isFalse();
    }

    @ParameterizedTest(name = "{0} is not a bound of an int")
    @ValueSource(strings = {"abc", "1.5", " ", "2147483648", "-2147483649", "NaN", "1e3"})
    void unusableIntBounds(String bound) {
        assertThatIllegalArgumentException().isThrownBy(() -> range(bound, "", int.class))
                .withMessage("min \"%s\" is not a finite int value", bound);
        assertThatIllegalArgumentException().isThrownBy(() -> range("", bound, int.class))
                .withMessage("max \"%s\" is not a finite int value", bound);
    }

    @ParameterizedTest(name = "{0} is not a bound of a double")
    @ValueSource(strings = {"abc", "NaN", "Infinity", "-Infinity", "1e999"})
    void unusableDoubleBounds(String bound) {
        assertThatIllegalArgumentException().isThrownBy(() -> range("", bound, double.class))
                .withMessageContaining("is not a finite double value");
    }

    @Test
    void contradictoryBounds() {
        assertThatIllegalArgumentException().isThrownBy(() -> range("10", "9", int.class))
                .withMessage("min 10 is greater than max 9");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> range("9007199254740993", "9007199254740992", long.class));
        assertThatIllegalArgumentException().isThrownBy(() -> range("0.2", "0.1", double.class));
    }

    @ParameterizedTest
    @ValueSource(classes = {boolean.class, String.class, float.class, short.class, BigDecimal.class, Object.class})
    void unsupportedTypes(Class<?> type) {
        assertThatIllegalArgumentException().isThrownBy(() -> range("1", "", type))
                .withMessageContaining("not on " + type.getSimpleName());
        assertThatIllegalArgumentException().isThrownBy(() -> range("", "1", type));
    }

    @Test
    @DisplayName("the message names the range and not the value")
    void message() {
        assertThatThrownBy(() -> range("1", "10", int.class).check(4711))
                .isInstanceOf(MarzRangeException.class)
                .hasMessage("Value is outside the permitted range (from 1 to 10)");
        assertThat(range("1", "", int.class)).hasToString("at least 1");
        assertThat(range("", "0.5", double.class)).hasToString("at most 0.5");
        assertThat(NumericRange.NONE).hasToString("any value");
    }
}
