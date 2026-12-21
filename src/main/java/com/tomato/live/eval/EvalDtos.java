package com.tomato.live.eval;

import com.tomato.live.common.LatLng;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.UUID;

/** Exact shapes from the brief's test hook. Do not rename. */
public final class EvalDtos {

    private EvalDtos() {
    }

    public record ActorsRequest(
            @Min(0) @Max(1000) Integer riders,
            @Min(0) @Max(1000) Integer restaurants,
            @Min(0) @Max(1000) Integer customers,
            @NotNull @Valid LatLng near,
            @Min(1) @Max(10) Integer riderCapacity) {
    }

    public record RiderActor(UUID id, String token, int capacity) {
    }

    public record Actor(UUID id, String token) {
    }

    public record ActorsResponse(List<RiderActor> riders, List<Actor> restaurants, List<Actor> customers) {
    }
}
