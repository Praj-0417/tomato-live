package com.tomato.live.payment;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.Map;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/payments")
@Tag(name = "Payments", description = "Mock payment provider webhook (HMAC-signed, no JWT)")
public class PaymentWebhookController {

    private final PaymentService payments;

    public PaymentWebhookController(PaymentService payments) {
        this.payments = payments;
    }

    /** The body is taken as raw bytes so the HMAC is checked over exactly what was sent. */
    @PostMapping(value = "/webhook")
    @Operation(summary = "Payment webhook. Body {id, type: payment.succeeded, data: {order_id, amount}}. "
            + "Forged or stale signature → 401, replayed event id → 409 DUPLICATE_EVENT and no change, "
            + "amount ≠ order total → 422.")
    public Map<String, Object> webhook(
            @Parameter(description = "t=<unix seconds>,v1=<hex HMAC-SHA256(secret, \"<t>.<raw body>\")>")
            @RequestHeader(value = "X-Signature", required = false) String signature,
            @RequestBody(required = false) byte[] rawBody) {
        return payments.handle(signature, rawBody == null ? new byte[0] : rawBody);
    }
}
