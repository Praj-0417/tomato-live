package com.tomato.live.payment;

import com.tomato.live.common.ApiException;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.http.HttpStatus;

/**
 * Verifies {@code X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>}.
 *
 * <p>Why each step: the HMAC is computed over the exact raw bytes received (re-serialising
 * JSON would change them); the comparison is constant-time (MessageDigest.isEqual) so
 * response timing leaks nothing; the timestamp must be within the tolerance window so a
 * captured request cannot be replayed later. Duplicate event ids inside the window are
 * handled one layer up by the payment_events primary key.
 */
public class WebhookSignatureVerifier {

    private final byte[] secret;
    private final long toleranceSeconds;
    private final Clock clock;

    public WebhookSignatureVerifier(String secret, long toleranceSeconds, Clock clock) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("PAYMENT_WEBHOOK_SECRET must be set");
        }
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
        this.toleranceSeconds = toleranceSeconds;
        this.clock = clock;
    }

    public void verify(String header, String rawBody) {
        verify(header, rawBody.getBytes(StandardCharsets.UTF_8));
    }

    /** Verifies over the exact bytes received, independent of any declared charset. */
    public void verify(String header, byte[] rawBody) {
        if (header == null || header.isBlank()) {
            throw invalid("Missing X-Signature header");
        }
        Long timestamp = null;
        List<String> signatures = new ArrayList<>();
        for (String part : header.split(",")) {
            String[] kv = part.trim().split("=", 2);
            if (kv.length != 2) {
                continue;
            }
            switch (kv[0].trim()) {
                case "t" -> {
                    try {
                        timestamp = Long.parseLong(kv[1].trim());
                    } catch (NumberFormatException e) {
                        throw invalid("Malformed timestamp in X-Signature");
                    }
                }
                case "v1" -> signatures.add(kv[1].trim());
                default -> {
                    // unknown schemes are ignored, as Stripe does
                }
            }
        }
        if (timestamp == null || signatures.isEmpty()) {
            throw invalid("X-Signature must contain t= and v1=");
        }
        long now = clock.instant().getEpochSecond();
        if (Math.abs(now - timestamp) > toleranceSeconds) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "STALE_SIGNATURE",
                    "Signature timestamp is outside the " + toleranceSeconds + "s tolerance window");
        }
        byte[] expected = hmac(concat((timestamp + ".").getBytes(StandardCharsets.UTF_8), rawBody));
        for (String candidate : signatures) {
            byte[] given;
            try {
                given = HexFormat.of().parseHex(candidate.toLowerCase());
            } catch (IllegalArgumentException e) {
                continue;
            }
            if (MessageDigest.isEqual(expected, given)) {
                return;
            }
        }
        throw invalid("Signature does not match");
    }

    /** Exposed for tests and the simulator, which sign events like the mock provider does. */
    public String sign(long timestamp, String rawBody) {
        return "t=" + timestamp + ",v1=" + HexFormat.of().formatHex(
                hmac((timestamp + "." + rawBody).getBytes(StandardCharsets.UTF_8)));
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    private byte[] hmac(byte[] payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return mac.doFinal(payload);
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException(e);
        }
    }

    private static ApiException invalid(String message) {
        return new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE", message);
    }
}
