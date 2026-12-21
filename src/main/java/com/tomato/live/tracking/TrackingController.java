package com.tomato.live.tracking;

import com.tomato.live.auth.CurrentUser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@Tag(name = "Tracking", description = "Live order tracking over Server-Sent Events")
@SecurityRequirement(name = "bearer")
public class TrackingController {

    private final TrackingService tracking;

    public TrackingController(TrackingService tracking) {
        this.tracking = tracking;
    }

    @GetMapping(value = "/api/orders/{id}/track", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "SSE stream. Events: snapshot (on connect), status, rider_assigned, location (lat, lng, "
            + "eta_seconds), payment; ':heartbeat' comments every 15 s. Browsers can pass ?access_token=<jwt> "
            + "because EventSource cannot set headers.")
    public SseEmitter track(@PathVariable UUID id, HttpServletResponse response) {
        response.setHeader("X-Accel-Buffering", "no");
        response.setHeader("Cache-Control", "no-cache");
        return tracking.subscribe(CurrentUser.get(), id);
    }
}
