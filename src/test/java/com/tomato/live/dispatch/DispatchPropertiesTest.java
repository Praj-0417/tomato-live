package com.tomato.live.dispatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import org.junit.jupiter.api.Test;

/** Retry backoff: exponential, capped, with equal jitter (half to all of the curve). */
class DispatchPropertiesTest {

    final DispatchProperties props = new DispatchProperties(null, 0, 0, 0, 0, 0, 2, 15, 0);

    @Test
    void curveDoublesPerAttemptUpToTheCap() {
        assertThat(props.backoffCeilingSeconds(1)).isEqualTo(2);
        assertThat(props.backoffCeilingSeconds(2)).isEqualTo(4);
        assertThat(props.backoffCeilingSeconds(3)).isEqualTo(8);
        assertThat(props.backoffCeilingSeconds(4)).isEqualTo(15);
        assertThat(props.backoffCeilingSeconds(50)).isEqualTo(15);
    }

    @Test
    void jitterKeepsEachWaitBetweenHalfAndAllOfTheCurve() {
        assertThat(props.backoffSeconds(1, 0.0)).isEqualTo(1);
        assertThat(props.backoffSeconds(1, 0.999)).isCloseTo(2, within(0.01));
        assertThat(props.backoffSeconds(3, 0.5)).isEqualTo(6);
        assertThat(props.backoffSeconds(50, 0.0)).isEqualTo(7.5);
        assertThat(props.backoffSeconds(50, 0.999)).isLessThanOrEqualTo(15);
    }
}
