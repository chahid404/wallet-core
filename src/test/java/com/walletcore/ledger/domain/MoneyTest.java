package com.walletcore.ledger.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class MoneyTest {

    @Test
    void plusAddsMinorUnits() {
        assertThat(Money.of(150, "SAR").plus(Money.of(250, "SAR"))).isEqualTo(Money.of(400, "SAR"));
    }

    @Test
    void plusRejectsDifferentCurrencies() {
        assertThatThrownBy(() -> Money.of(150, "SAR").plus(Money.of(250, "USD")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void plusRejectsOverflow() {
        assertThatThrownBy(() -> Money.of(Long.MAX_VALUE, "SAR").plus(Money.of(1, "SAR")))
                .isInstanceOf(ArithmeticException.class);
    }

    @Test
    void negateFlipsSign() {
        assertThat(Money.of(150, "SAR").negate()).isEqualTo(Money.of(-150, "SAR"));
    }

    @Test
    void negateRejectsLongMinValue() {
        assertThatThrownBy(() -> Money.of(Long.MIN_VALUE, "SAR").negate())
                .isInstanceOf(ArithmeticException.class);
    }

    @Test
    void rejectsNullCurrency() {
        assertThatThrownBy(() -> new Money(1, null)).isInstanceOf(NullPointerException.class);
    }
}
