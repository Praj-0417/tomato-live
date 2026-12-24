package com.tomato.live.location;

import com.fasterxml.jackson.annotation.JsonAlias;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;

public final class LocationDtos {

    private LocationDtos() {
    }

    /** A rider ping. speed_mps and heading are optional; server time is authoritative. */
    public record PingRequest(
            @NotNull @DecimalMin("-85.05112878") @DecimalMax("85.05112878") @JsonAlias({"latitude"}) Double lat,
            @NotNull @DecimalMin("-180") @DecimalMax("180") @JsonAlias({"lon", "long", "longitude"}) Double lng,
            @DecimalMin("0") @DecimalMax("60") @JsonAlias({"speed"}) Double speedMps,
            @DecimalMin("0") @DecimalMax("360") Double heading) {
    }

    public record PingResponse(UUID riderId, boolean online, Double speedMps, int trackedOrders) {
    }
}
