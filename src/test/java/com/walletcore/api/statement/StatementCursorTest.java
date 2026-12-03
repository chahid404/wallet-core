package com.walletcore.api.statement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class StatementCursorTest {

    @Test
    void roundTrips() {
        assertThat(StatementCursor.parse(new StatementCursor(42).encoded())).isEqualTo(new StatementCursor(42));
    }

    @Test
    void rejectsTextThatIsNotBase64() {
        assertThatThrownBy(() -> StatementCursor.parse("%%%")).isInstanceOf(InvalidCursorException.class);
    }

    @Test
    void rejectsBase64ThatIsNotANumber() {
        String notANumber = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("not-a-number".getBytes(StandardCharsets.UTF_8));

        assertThatThrownBy(() -> StatementCursor.parse(notANumber)).isInstanceOf(InvalidCursorException.class);
    }

    @Test
    void rejectsNegativeIds() {
        String negative = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("-1".getBytes(StandardCharsets.UTF_8));

        assertThatThrownBy(() -> StatementCursor.parse(negative)).isInstanceOf(InvalidCursorException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"NDI=", "NDJ", "KzQy", "MDA0Mg", ""})
    void rejectsNonCanonicalEncodings(String nonCanonical) {
        assertThatThrownBy(() -> StatementCursor.parse(nonCanonical)).isInstanceOf(InvalidCursorException.class);
    }

    @Test
    void rejectsNonAsciiDigits() {
        String arabicIndicFortyTwo = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("\u0664\u0662".getBytes(StandardCharsets.UTF_8));

        assertThatThrownBy(() -> StatementCursor.parse(arabicIndicFortyTwo)).isInstanceOf(InvalidCursorException.class);
    }

    @Test
    void rejectsNumbersBeyondLong() {
        String beyondLong = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("9223372036854775808".getBytes(StandardCharsets.UTF_8));

        assertThatThrownBy(() -> StatementCursor.parse(beyondLong)).isInstanceOf(InvalidCursorException.class);
    }

    @Test
    void encodedHasNoPadding() {
        assertThat(new StatementCursor(1).encoded()).doesNotContain("=");
    }
}
