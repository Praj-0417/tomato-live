package com.tomato.live.location;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;

public final class LocationDtos {

    private LocationDtos() {
    }

    /** A rider ping. speed_mps and heading are optional; server time is authoritative. */
    public record PingRequest(
            @NotNull @DecimalMin("-90") @DecimalMax("90") Double lat,
            @NotNull @DecimalMin("-180") @DecimalMax("180") Double lng,
            @DecimalMin("0") @DecimalMax("60") Double speedMps,
            @DecimalMin("0") @DecimalMax("360") Double heading) {
    }

    public record PingResponse(UUID riderId, boolean online, Double speedMps, int trackedOrders) {
    }
}
