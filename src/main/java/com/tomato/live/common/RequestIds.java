package com.tomato.live.common;

import org.slf4j.MDC;

/** Access to the per-request id kept in the logging MDC. */
public final class RequestIds {

    public static final String MDC_KEY = "request_id";
    public static final String HEADER = "X-Request-Id";

    private RequestIds() {
    }

    public static String current() {
        return MDC.get(MDC_KEY);
    }
}
