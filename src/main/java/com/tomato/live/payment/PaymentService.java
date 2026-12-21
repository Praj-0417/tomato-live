package com.tomato.live.payment;

import com.tomato.live.common.AfterCommit;
import com.tomato.live.common.ApiException;
import com.tomato.live.common.Json;
import com.tomato.live.order.OrderRepository;
import com.tomato.live.order.OrderRow;
import com.tomato.live.tracking.TrackingState;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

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

    private final WebhookSignatureVerifier verifier;
    private final JdbcTemplate jdbc;
    private final OrderRepository orders;
    private final TransactionTemplate tx;
    private final Json json;
    private final TrackingState tracking;
    private final boolean rejectDuplicates;

    public PaymentService(WebhookSignatureVerifier verifier, JdbcTemplate jdbc, OrderRepository orders,
                          TransactionTemplate tx, Json json, TrackingState tracking,
                          @org.springframework.beans.factory.annotation.Value("${app.payment.reject-replays:true}")
                          boolean rejectDuplicates) {
        this.rejectDuplicates = rejectDuplicates;
        this.verifier = verifier;
        this.jdbc = jdbc;
        this.orders = orders;
        this.tx = tx;
        this.json = json;
        this.tracking = tracking;
    }

    public Map<String, Object> handle(String signatureHeader, byte[] rawBody) {
        verifier.verify(signatureHeader, rawBody); // 401 before we even parse
        Event event = parse(new String(rawBody, java.nio.charset.StandardCharsets.UTF_8));
        if (!SUCCEEDED.equals(event.type())) {
            return response(event.id(), false, "ignored", "Event type " + event.type() + " is not handled");
        }
        return tx.execute(s -> {
            OrderRow order = orders.find(event.orderId()).orElseThrow(
                    () -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order in webhook does not exist"));
            int inserted = jdbc.update("""
                    INSERT INTO payment_events (event_id, order_id, type, amount) VALUES (?, ?, ?, ?)
                    ON CONFLICT (event_id) DO NOTHING""", event.id(), event.orderId(), event.type(), event.amount());
            if (inserted == 0) {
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
            int updated = jdbc.update("""
                    UPDATE orders SET payment_status = 'PAID', updated_at = now()
                    WHERE id = ? AND payment_status = 'PENDING'""", event.orderId());
            if (updated == 1) {
                orders.addEvent(event.orderId(), "PAYMENT_SUCCEEDED", null, null, null, "PAYMENT_PROVIDER",
                        json.write(Map.of("event_id", event.id(), "amount", event.amount())));
                AfterCommit.run(() -> tracking.publish(event.orderId(),
                        Map.of("type", "payment", "order_id", event.orderId(), "payment_status", "PAID")));
                return response(event.id(), false, "processed", "Order marked as paid");
            }
            // a different event id for an order that is already paid: record, change nothing
            return response(event.id(), false, "already_paid", "Order was already paid");
        });
    }

    private record Event(String id, String type, UUID orderId, BigDecimal amount) {
    }

    private Event parse(String rawBody) {
        JsonNode root;
        try {
            root = json.read(rawBody);
        } catch (RuntimeException e) {
            throw ApiException.badRequest("MALFORMED_JSON", "Webhook body is not valid JSON");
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
