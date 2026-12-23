package com.tomato.live.support;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** The model may only call an order late when the delay classifier says it is. */
class DelayGuardTest {

    @Test
    void notDelayedOrderMustNotBeCalledLate() {
        assertThat(SupportService.consistentWithDelay(
                "Because of this pending payment, your order is delayed.", false)).isFalse();
        assertThat(SupportService.consistentWithDelay("Your order is running late.", false)).isFalse();
    }

    @Test
    void negatedOrNeutralWordingIsFine() {
        assertThat(SupportService.consistentWithDelay("Your order is not delayed; it is waiting for payment.", false))
                .isTrue();
        assertThat(SupportService.consistentWithDelay("Aapka order payment ka wait kar raha hai.", false)).isTrue();
    }

    @Test
    void delayedOrderMayBeCalledLate() {
        assertThat(SupportService.consistentWithDelay("Your order is delayed because the restaurant is slow.", true))
                .isTrue();
    }
}
