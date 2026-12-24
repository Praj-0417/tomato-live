package com.tomato.live.support;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class SupportDtos {

    private SupportDtos() {
    }

    /** order_id is optional for customers: their most recent order is used. */
    public record AskRequest(@com.fasterxml.jackson.annotation.JsonAlias({"orderId", "order"}) UUID orderId, @NotBlank @Size(max = 500) String question) {
    }

    public record ToolUse(String name, Map<String, Object> arguments, Object result) {
    }

    public record DelayView(String reason, boolean delayed, String explanation, Map<String, Object> evidence) {
    }

    public record AskResponse(String answer, String intent, String source, UUID orderId, String orderStatus,
                              DelayView delay, List<ToolUse> toolsUsed) {
    }

    public record DelayedOrder(UUID orderId, String status, long ageMinutes, String reason, boolean delayed,
                               String explanation, Map<String, Object> evidence) {
    }
}
