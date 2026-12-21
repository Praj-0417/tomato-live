package com.tomato.live.common;

import java.util.Map;

/** Wire shape of every error: {"error":{"code","message","details","request_id"}}. */
public record ErrorResponse(Body error) {

    public record Body(String code, String message, Map<String, Object> details, String requestId) {
    }

    public static ErrorResponse of(String code, String message, Map<String, Object> details) {
        return new ErrorResponse(new Body(code, message, details == null ? Map.of() : details, RequestIds.current()));
    }
}
