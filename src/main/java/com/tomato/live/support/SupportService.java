package com.tomato.live.support;

import com.tomato.live.auth.CurrentUser;
import com.tomato.live.auth.Role;
import com.tomato.live.common.ApiException;
import com.tomato.live.common.Json;
import com.tomato.live.rider.RiderPresence;
import com.tomato.live.order.OrderRepository;
import com.tomato.live.order.OrderRow;
import com.tomato.live.order.OrderStatus;
import com.tomato.live.support.SupportDtos.AskRequest;
import com.tomato.live.support.SupportDtos.AskResponse;
import com.tomato.live.support.SupportDtos.DelayView;
import com.tomato.live.support.SupportDtos.DelayedOrder;
import com.tomato.live.support.SupportDtos.ToolUse;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Value;

/**
 * "Where is my order?" / "Why is it late?" answered only from tool results.
 *
 * <p>Two paths, same tools. With an LLM configured (any OpenAI-compatible API, or Azure OpenAI), the model chooses which of
 * the four tools to call and writes the answer; the answer is then checked against
 * the real status (and the statuses the order has actually passed through). If it
 * mentions any other status, or the call fails, the deterministic answer is returned
 * instead. Without one, the deterministic path is used directly. Either way
 * the response lists every tool call and its result, so the answer is auditable.
 */
@Service
public class SupportService {

    private static final Logger log = LoggerFactory.getLogger(SupportService.class);
    private static final int MAX_LLM_ROUNDS = 4;

    /** Words that would assert a status. Used to catch an LLM inventing one. */
    private static final Map<OrderStatus, List<String>> STATUS_WORDS = new EnumMap<>(Map.of(
            OrderStatus.PLACED, List.of("placed"),
            OrderStatus.ACCEPTED, List.of("accepted", "being prepared", "preparing"),
            OrderStatus.READY, List.of("is ready", "ready for pickup", "ready for pick-up"),
            OrderStatus.PICKED_UP, List.of("picked up", "picked_up", "out for delivery", "on the way to you"),
            OrderStatus.DELIVERED, List.of("delivered"),
            OrderStatus.CANCELLED, List.of("cancelled", "canceled")));

    private final SupportTools tools;
    private final DelayClassifier classifier;
    private final LlmClient llm;
    private final OrderRepository orders;
    private final RiderPresence presence;
    private final Json json;
    private final long offlineAfterMillis;

    public SupportService(SupportTools tools, DelayClassifier classifier, LlmClient llm, OrderRepository orders,
                          RiderPresence presence, Json json,
                          @Value("${app.location.offline-after-seconds:60}")
                          long offlineAfterSeconds) {
        this.tools = tools;
        this.classifier = classifier;
        this.llm = llm;
        this.orders = orders;
        this.presence = presence;
        this.json = json;
        this.offlineAfterMillis = offlineAfterSeconds * 1000;
    }

    // ------------------------------------------------------------------ ask

    public AskResponse ask(CurrentUser me, AskRequest req) {
        UUID orderId = resolveOrder(me, req.orderId());
        OrderRow order = tools.load(me, orderId); // ownership check up front: 403/404 before any model call
        String intent = intent(req.question());
        DelayClassifier.Classification delay = classify(order, orders.events(orderId));

        if (llm.enabled()) {
            try {
                AskResponse r = askLlm(me, order, req.question(), intent, delay);
                if (r != null) {
                    return r;
                }
            } catch (RuntimeException e) {
                log.warn("LLM support path failed, using deterministic answer", e);
            }
        }
        return askRules(me, order, intent, delay, "rules");
    }

    private UUID resolveOrder(CurrentUser me, UUID requested) {
        if (requested != null) {
            return requested;
        }
        if (me.is(Role.CUSTOMER)) {
            return orders.findForUser("customer_id", me.id(), 1).stream().findFirst().map(OrderRow::id)
                    .orElseThrow(() -> ApiException.notFound("Order"));
        }
        throw ApiException.badRequest("VALIDATION_ERROR", "order_id is required");
    }

    static String intent(String question) {
        String q = question.toLowerCase(Locale.ROOT);
        if (q.matches(".*\\b(late|delay|delayed|why|slow|taking so long|so long|still not)\\b.*")) {
            return "WHY_LATE";
        }
        if (q.matches(".*\\b(where|track|eta|when|how long|arrive|status)\\b.*")) {
            return "WHERE_IS_MY_ORDER";
        }
        return "GENERAL";
    }

    // ------------------------------------------------------------------ deterministic path

    AskResponse askRules(CurrentUser me, OrderRow o, String intent, DelayClassifier.Classification delay, String source) {
        List<ToolUse> used = new ArrayList<>();
        Map<String, Object> order = record(used, "get_order", tools.getOrder(me, o.id()));
        record(used, "get_order_timeline", tools.getTimeline(me, o.id()));
        Map<String, Object> rider = record(used, "get_rider_location", tools.getRiderLocation(me, o.id()));
        Map<String, Object> eta = record(used, "get_eta", tools.getEta(me, o.id()));

        String status = (String) order.get("status");
        StringBuilder a = new StringBuilder(statusSentence(status, (String) order.get("payment_status"),
                Boolean.TRUE.equals(order.get("rider_assigned"))));
        if (Boolean.TRUE.equals(eta.get("eta_available"))) {
            long mins = Math.max(1, Math.round(((Number) eta.get("eta_seconds")).doubleValue() / 60));
            a.append(" Estimated arrival in about ").append(mins).append(mins == 1 ? " minute." : " minutes.");
        }
        if (Boolean.TRUE.equals(rider.get("location_known")) && !OrderStatus.valueOf(status).isTerminal()) {
            a.append(" The rider's last location update was ").append(rider.get("seconds_since_last_ping"))
                    .append(" seconds ago.");
        }
        if ("WHY_LATE".equals(intent) || delay.delayed()) {
            a.append(delay.delayed()
                    ? " Reason for the delay: " + delay.explanation() + "."
                    : " It does not look delayed right now: " + delay.explanation().toLowerCase(Locale.ROOT) + ".");
        }
        return new AskResponse(a.toString().trim(), intent, source, o.id(), status, view(delay), used);
    }

    static String statusSentence(String status, String payment, boolean riderAssigned) {
        return switch (OrderStatus.valueOf(status)) {
            case PLACED -> "PAID".equals(payment)
                    ? "Your order is placed and paid; the restaurant has not accepted it yet."
                    : "Your order is placed, but the payment has not been confirmed yet.";
            case ACCEPTED -> "The restaurant has accepted your order and is preparing it.";
            case READY -> riderAssigned
                    ? "Your food is ready and a rider is heading to the restaurant to collect it."
                    : "Your food is ready and we are finding a rider for it.";
            case PICKED_UP -> "Your rider has picked up the order and is on the way to you.";
            case DELIVERED -> "Your order has been delivered.";
            case CANCELLED -> "REFUND_REQUIRED".equals(payment)
                    ? "Your order was cancelled. We received your payment and it has been flagged for a refund."
                    : "Your order was cancelled.";
        };
    }

    // ------------------------------------------------------------------ LLM path

    private AskResponse askLlm(CurrentUser me, OrderRow o, String question, String intent,
                               DelayClassifier.Classification delay) {
        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content", """
                You are Tomato's delivery support assistant. Answer the customer's question about order %s in at most
                3 short sentences. You know NOTHING about the order except what the tools return. Always call get_order
                first. Never state an order status, rider position or ETA that a tool did not return; if a tool says
                something is unknown, say it is unknown. For "why is it late" questions, use this ops classification
                of the delay, which comes from the same data: reason=%s, delayed=%s, explanation="%s".
                If delayed=false the order is NOT late: say it is on schedule and what happens next (for example,
                that it is waiting for payment), and never call it delayed or late, even if the customer does.
                Reply in the customer's language and style (for example Hindi, or Hinglish in Latin script).
                Do not mention internal ids, tools or JSON."""
                .formatted(o.id(), delay.reason(), delay.delayed(), delay.explanation())));
        messages.add(Map.of("role", "user", "content", question));

        List<ToolUse> used = new ArrayList<>();
        for (int round = 0; round < MAX_LLM_ROUNDS; round++) {
            if (!llm.tryAcquire()) {
                log.info("LLM budget exhausted or provider paused; using deterministic answer for order {}", o.id());
                return null;
            }
            JsonNode msg = llm.chat(messages, toolSchemas());
            JsonNode calls = msg.path("tool_calls");
            if (calls.isArray() && !calls.isEmpty()) {
                // sent back unmodified: Gemini 3 needs the tool call's thought signature in the next request
                messages.add(json.mapper().convertValue(msg, Map.class));
                for (JsonNode call : calls) {
                    String name = call.path("function").path("name").asString("");
                    Object result;
                    Map<String, Object> args = new LinkedHashMap<>();
                    args.put("order_id", o.id());
                    try {
                        // the model may only look at the order this request is about
                        result = SupportTools.NAMES.contains(name) ? tools.call(me, name, o.id())
                                : Map.of("error", "unknown tool");
                    } catch (ApiException e) {
                        result = Map.of("error", e.code());
                    }
                    used.add(new ToolUse(name, args, result));
                    messages.add(Map.of("role", "tool", "tool_call_id", call.path("id").asString(""),
                            "content", json.write(result)));
                }
                continue;
            }
            String answer = msg.path("content").asString("").trim();
            if (answer.isEmpty() || used.stream().noneMatch(u -> "get_order".equals(u.name()))) {
                return null; // ungrounded: fall back
            }
            if (!consistentWithFacts(answer, o)) {
                log.warn("LLM answer for order {} mentioned a status the tools did not return; using deterministic answer",
                        o.id());
                return askRules(me, o, intent, delay, "rules_after_llm_rejected");
            }
            if (!consistentWithDelay(answer, delay.delayed())) {
                log.warn("LLM answer for order {} called it late but the delay classifier says it is not; "
                        + "using deterministic answer", o.id());
                return askRules(me, o, intent, delay, "rules_after_llm_rejected");
            }
            if (!consistentWithEta(answer, used)) {
                log.warn("LLM answer for order {} gave a time the ETA tool did not support; using deterministic answer",
                        o.id());
                return askRules(me, o, intent, delay, "rules_after_llm_rejected");
            }
            return new AskResponse(answer, intent, "llm", o.id(), o.status().name(), view(delay), used);
        }
        return null;
    }

    /** True if every status the answer asserts is the current one or one the order has really been in. */
    boolean consistentWithFacts(String answer, OrderRow o) {
        String a = answer.toLowerCase(Locale.ROOT);
        Set<OrderStatus> allowed = new HashSet<>();
        allowed.add(o.status());
        for (var e : orders.events(o.id())) {
            if (e.toStatus() != null) {
                allowed.add(OrderStatus.valueOf(e.toStatus()));
            }
        }
        for (var entry : STATUS_WORDS.entrySet()) {
            if (allowed.contains(entry.getKey())) {
                continue;
            }
            for (String word : entry.getValue()) {
                if (a.contains(word) && !negated(a, word)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static final java.util.regex.Pattern DURATION = java.util.regex.Pattern.compile(
            "(\\d+)\\s*(?:-\\s*\\d+\\s*)?(min|mins|minute|minutes|hr|hrs|hour|hours)\\b");

    /**
     * An answer may only state a duration if get_eta returned one, and then only a value
     * close to it (half to 1.5× the tool's minutes, plus 2 min of rounding slack). Stops the
     * model from saying "arriving in 5 minutes" when the ETA is unknown.
     */
    static boolean consistentWithEta(String answer, List<ToolUse> used) {
        var m = DURATION.matcher(answer.toLowerCase(Locale.ROOT));
        Double etaMinutes = null;
        for (ToolUse u : used) {
            if ("get_eta".equals(u.name()) && u.result() instanceof Map<?, ?> r
                    && Boolean.TRUE.equals(r.get("eta_available")) && r.get("eta_seconds") instanceof Number n) {
                etaMinutes = n.doubleValue() / 60.0;
            }
        }
        while (m.find()) {
            if (etaMinutes == null) {
                return false;
            }
            double v = Double.parseDouble(m.group(1)) * (m.group(2).startsWith("h") ? 60 : 1);
            if (v < etaMinutes * 0.5 - 2 || v > etaMinutes * 1.5 + 2) {
                return false;
            }
        }
        return true;
    }

    /** "not delivered yet" / "hasn't been picked up" do not assert the status. */
    private static final List<String> DELAY_WORDS = List.of("delayed", "delay", "is late", "running late",
            "behind schedule", "taking longer");

    /** An answer may only say the order is late when the delay classifier says so. */
    static boolean consistentWithDelay(String answer, boolean delayed) {
        if (delayed) {
            return true;
        }
        String a = answer.toLowerCase(Locale.ROOT);
        for (String word : DELAY_WORDS) {
            int from = 0;
            int i;
            while ((i = a.indexOf(word, from)) >= 0) {
                String before = a.substring(Math.max(0, i - 25), i);
                if (!before.matches(".*\\b(not|n't|never|no)\\b.*")) {
                    return false;
                }
                from = i + word.length();
            }
        }
        return true;
    }

    private static boolean negated(String text, String word) {
        int i = text.indexOf(word);
        String before = text.substring(Math.max(0, i - 25), i);
        return before.matches(".*\\b(not|n't|never|yet to be|before)\\b.*");
    }

    private static List<Map<String, Object>> toolSchemas() {
        Map<String, String> descriptions = Map.of(
                "get_order", "Current status, payment status and timestamps of the order.",
                "get_order_timeline", "Chronological events of the order (status changes, payment, rider offers).",
                "get_rider_location", "Assigned rider's last known position and whether the rider is online.",
                "get_eta", "Estimated seconds until delivery, if a rider is assigned and located.");
        List<Map<String, Object>> out = new ArrayList<>();
        for (String name : SupportTools.NAMES) {
            out.add(Map.of("type", "function", "function", Map.of(
                    "name", name,
                    "description", descriptions.get(name),
                    "parameters", Map.of("type", "object",
                            "properties", Map.of("order_id", Map.of("type", "string", "description", "Order id")),
                            "required", List.of("order_id")))));
        }
        return out;
    }

    // ------------------------------------------------------------------ classifier

    public DelayView delayFor(CurrentUser me, UUID orderId) {
        OrderRow o = tools.load(me, orderId);
        return view(classify(o, orders.events(orderId)));
    }

    public List<DelayedOrder> delayedOrders(boolean includeOnTime, int limit) {
        List<OrderRow> active = orders.findActive(limit);
        var events = orders.eventsFor(active.stream().map(OrderRow::id).toList());
        int backlog = orders.readyUnassignedCount();
        OffsetDateTime now = OffsetDateTime.now();
        List<DelayedOrder> out = new ArrayList<>();
        for (OrderRow o : active) {
            var c = classifier.classify(o, context(o, events.getOrDefault(o.id(), List.of()), backlog, now));
            if (includeOnTime || c.delayed()) {
                out.add(new DelayedOrder(o.id(), o.status().name(), Duration.between(o.createdAt(), now).toMinutes(),
                        c.reason().name(), c.delayed(), c.explanation(), c.evidence()));
            }
        }
        return out;
    }

    private DelayClassifier.Classification classify(OrderRow o, List<OrderRepository.EventRow> events) {
        return classifier.classify(o, context(o, events, orders.readyUnassignedCount(), OffsetDateTime.now()));
    }

    private DelayClassifier.Context context(OrderRow o, List<OrderRepository.EventRow> events, int backlog,
                                            OffsetDateTime now) {
        OffsetDateTime paidAt = null;
        OffsetDateTime acceptedAt = null;
        List<String> types = new ArrayList<>();
        for (var e : events) {
            types.add(e.type());
            if ("PAYMENT_SUCCEEDED".equals(e.type())) {
                paidAt = e.createdAt();
            }
            if ("ACCEPTED".equals(e.toStatus())) {
                acceptedAt = e.createdAt();
            }
        }
        Boolean riderOnline = null;
        if (o.riderId() != null) {
            Double seen = presence.lastSeenMillis(o.riderId());
            riderOnline = seen != null && System.currentTimeMillis() - seen.longValue() <= offlineAfterMillis;
        }
        return new DelayClassifier.Context(types, riderOnline, backlog, paidAt, acceptedAt, now);
    }

    private static DelayView view(DelayClassifier.Classification c) {
        return new DelayView(c.reason().name(), c.delayed(), c.explanation(), c.evidence());
    }

    private static Map<String, Object> record(List<ToolUse> used, String name, Map<String, Object> result) {
        used.add(new ToolUse(name, Map.of("order_id", result.get("order_id")), result));
        return result;
    }
}
