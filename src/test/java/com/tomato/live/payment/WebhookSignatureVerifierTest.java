package com.tomato.live.payment;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tomato.live.common.ApiException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class WebhookSignatureVerifierTest {

    static final long NOW = 1_766_300_000L;
    final WebhookSignatureVerifier v = new WebhookSignatureVerifier("whsec_aiopen_r2_test", 300,
            Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC));
    final String body = "{\"id\":\"evt_1\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"x\",\"amount\":10}}";

    @Test
    void acceptsAValidSignature() {
        assertThatCode(() -> v.verify(v.sign(NOW, body), body)).doesNotThrowAnyException();
    }

    @Test
    void acceptsAnyMatchingV1AmongSeveral() {
        String header = "t=" + NOW + ",v1=00ff," + v.sign(NOW, body).split(",")[1];
        assertThatCode(() -> v.verify(header, body)).doesNotThrowAnyException();
    }

    @Test
    void rejectsTamperedBodyWrongSecretAndGarbage() {
        String sig = v.sign(NOW, body);
        assertCode(() -> v.verify(sig, body.replace("10", "1")), "INVALID_SIGNATURE");
        var other = new WebhookSignatureVerifier("whsec_other", 300, Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC));
        assertCode(() -> v.verify(other.sign(NOW, body), body), "INVALID_SIGNATURE");
        assertCode(() -> v.verify(null, body), "INVALID_SIGNATURE");
        assertCode(() -> v.verify("garbage", body), "INVALID_SIGNATURE");
        assertCode(() -> v.verify("t=abc,v1=00", body), "INVALID_SIGNATURE");
        assertCode(() -> v.verify("t=" + NOW + ",v1=zz", body), "INVALID_SIGNATURE");
    }

    @Test
    void timestampToleranceIsEnforcedBothWays() {
        assertThatCode(() -> v.verify(v.sign(NOW - 300, body), body)).doesNotThrowAnyException();
        assertCode(() -> v.verify(v.sign(NOW - 301, body), body), "STALE_SIGNATURE");
        assertCode(() -> v.verify(v.sign(NOW + 301, body), body), "STALE_SIGNATURE");
    }

    private static void assertCode(org.assertj.core.api.ThrowableAssert.ThrowingCallable c, String code) {
        assertThatThrownBy(c).isInstanceOfSatisfying(ApiException.class, e -> {
            org.assertj.core.api.Assertions.assertThat(e.code()).isEqualTo(code);
            org.assertj.core.api.Assertions.assertThat(e.status().value()).isEqualTo(401);
        });
    }
}
