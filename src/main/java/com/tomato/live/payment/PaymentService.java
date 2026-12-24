package com.tomato.live.payment;

import com.tomato.live.common.AfterCommit;
import com.tomato.live.common.ApiException;
import com.tomato.live.common.Json;
import com.tomato.live.order.OrderRepository;
import com.tomato.live.order.OrderRow;
import com.tomato.live.tracking.TrackingState;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Value;

/**
 * Processes verified payment webhooks exactly once per event id.
 *
 * <p>The event row and the order update commit together. A replay inserts nothing
 * (primary key conflict) and changes nothing; it is answered 409 DUPLICATE_EVENT
 * (PAYMENT_REJECT_REPLAYS=false switches to Stripe-style 200 duplicate=true), see
 * docs/adr/0004-webhook-replay.md. Unknown order or wrong amount roll the whole thing
 * back, so the event is not recorded and a corrected retry can still succeed.
 */
@Service
public class PaymentService {

    public static final String SUCCEEDED = "payment.succeeded";

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    private final WebhookSignatureVerifier verifier;
    private final PaymentRepository payments;
    private final OrderRepository orders;
    private final TransactionTemplate tx;
    private final Json json;
    private final TrackingState tracking;
    private final boolean rejectDuplicates;

    public PaymentService(WebhookSignatureVerifier verifier, PaymentRepository payments, OrderRepository orders,
                          TransactionTemplate tx, Json json, TrackingState tracking,
                          @Value("${app.payment.reject-replays:true}")
                          boolean rejectDuplicates) {
        this.rejectDuplicates = rejectDuplicates;
        this.verifier = verifier;
        this.payments = payments;
        this.orders = orders;
        this.tx = tx;
        this.json = json;
        this.tracking = tracking;
    }

    /**
     * Verifies, dedupes and applies one webhook. Every rejection is logged at WARN with its
     * code and event id (never the body or the signature) so ops can see forged, stale,
     * replayed or mismatched webhooks.
     */
    public Map<String, Object> handle(String signatureHeader, byte[] rawBody) {
        String[] eventId = {null};
        try {
            return process(signatureHeader, rawBody, eventId);
        } catch (ApiException e) {
            log.warn("Payment webhook rejected: {} {} event_id={}", e.status().value(), e.code(), eventId[0]);
            throw e;
        }
    }

    private Map<String, Object> process(String signatureHeader, byte[] rawBody, String[] eventId) {
        verifier.verify(signatureHeader, rawBody); // 401 before we even parse
        Event event = parse(new String(rawBody, StandardCharsets.UTF_8));
        eventId[0] = event.id();
        if (!SUCCEEDED.equals(event.type())) {
            return response(event.id(), false, "ignored", "Event type " + event.type() + " is not handled");
        }
        return tx.execute(s -> {
            OrderRow order = orders.find(event.orderId()).orElseThrow(
                    () -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order in webhook does not exist"));
            boolean inserted = payments.recordEvent(event.id(), event.orderId(), event.type(), event.amount());
            if (!inserted) {
                if (rejectDuplicates) {
                    throw new ApiException(HttpStatus.CONFLICT, "DUPLICATE_EVENT",
                            "Event already processed; replay rejected and nothing changed",
                            Map.of("event_id", event.id(), "duplicate", true));
                }
                return response(event.id(), true, "duplicate", "Event already processed; nothing changed");
            }
            if (order.total().compareTo(event.amount()) != 0) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "AMOUNT_MISMATCH",
                        "Paid amount does not match the order total",
                        Map.of("expected", order.total(), "received", event.amount()));
            }
            String newStatus = payments.markPaidOrRefundRequired(event.orderId()).orElse(null);
            if ("PAID".equals(newStatus)) {
                orders.addEvent(event.orderId(), "PAYMENT_SUCCEEDED", null, null, null, "PAYMENT_PROVIDER",
                        json.write(Map.of("event_id", event.id(), "amount", event.amount())));
                AfterCommit.run(() -> tracking.publish(event.orderId(),
                        Map.of("type", "payment", "order_id", event.orderId(), "payment_status", "PAID")));
                log.info("Payment {} processed for order {} amount {}", event.id(), event.orderId(), event.amount());
                return response(event.id(), false, "processed", "Order marked as paid");
            }
            if ("REFUND_REQUIRED".equals(newStatus)) {
                orders.addEvent(event.orderId(), "PAYMENT_ON_CANCELLED_ORDER", null, null, null, "PAYMENT_PROVIDER",
                        json.write(Map.of("event_id", event.id(), "amount", event.amount())));
                log.warn("Payment {} of {} arrived for CANCELLED order {}; flagged REFUND_REQUIRED",
                        event.id(), event.amount(), event.orderId());
                return response(event.id(), false, "refund_required",
                        "Order was cancelled; payment recorded and flagged for refund");
            }
            // a different event id for an order that is already paid: the customer may have paid
            // twice. Change nothing, but leave a trace ops can find (QA BUG-12).
            orders.addEvent(event.orderId(), "SECOND_PAYMENT_ON_PAID_ORDER", null, null, null, "PAYMENT_PROVIDER",
                    json.write(Map.of("event_id", event.id(), "amount", event.amount())));
            log.warn("Second payment {} of {} for already-paid order {}; check for a refund",
                    event.id(), event.amount(), event.orderId());
            return response(event.id(), false, "already_paid", "Order was already paid");
        });
    }

    static final BigDecimal MAX_AMOUNT = new BigDecimal("9999999999.99");

    private record Event(String id, String type, UUID orderId, BigDecimal amount) {
    }

    private Event parse(String rawBody) {
        JsonNode root;
        try {
            root = json.read(rawBody);
        } catch (RuntimeException e) {
            throw ApiException.badRequest("MALFORMED_JSON", "Webhook body is not valid JSON");
        }
        if (com.tomato.live.common.NoNulStrings.containsNul(root)) {
            throw ApiException.badRequest("MALFORMED_JSON", "Strings must not contain the NUL character");
        }
        String id = text(root, "id");
        String type = text(root, "type");
        if (id == null || id.isBlank() || id.length() > 255 || type == null) {
            throw ApiException.badRequest("VALIDATION_ERROR", "Webhook needs string fields id and type");
        }
        if (!SUCCEEDED.equals(type)) {
            return new Event(id, type, null, null);
        }
        JsonNode data = root.get("data");
        if (data == null || !data.isObject()) {
            throw ApiException.badRequest("VALIDATION_ERROR", "Webhook needs a data object");
        }
        UUID orderId;
        try {
            orderId = UUID.fromString(text(data, "order_id"));
        } catch (RuntimeException e) {
            throw ApiException.badRequest("VALIDATION_ERROR", "data.order_id must be an order id");
        }
        JsonNode amountNode = data.get("amount");
        BigDecimal amount;
        try {
            amount = amountNode.isNumber() ? amountNode.decimalValue() : new BigDecimal(amountNode.asString().trim());
        } catch (RuntimeException e) {
            throw ApiException.badRequest("VALIDATION_ERROR", "data.amount must be a number");
        }
        if (amount.signum() < 0) {
            throw ApiException.badRequest("VALIDATION_ERROR", "data.amount must not be negative");
        }
        if (amount.compareTo(MAX_AMOUNT) > 0) {
            // NUMERIC(12,2): anything larger cannot be an order total and would fail the insert
            throw ApiException.badRequest("VALIDATION_ERROR", "data.amount is too large");
        }
        return new Event(id, type, orderId, amount);
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return v == null || v.isNull() || !v.isValueNode() ? null : v.asString();
    }

    private static Map<String, Object> response(String eventId, boolean duplicate, String result, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("received", true);
        m.put("event_id", eventId);
        m.put("duplicate", duplicate);
        m.put("result", result);
        m.put("message", message);
        return m;
    }
}
