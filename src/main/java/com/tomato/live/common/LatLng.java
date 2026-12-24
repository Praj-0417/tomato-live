package com.tomato.live.common;

import com.fasterxml.jackson.annotation.JsonAlias;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;

/** A validated WGS84 coordinate. */
public record LatLng(
        @NotNull @DecimalMin("-85.05112878") @DecimalMax("85.05112878") @JsonAlias({"latitude"}) Double lat,
        @NotNull @DecimalMin("-180") @DecimalMax("180") @JsonAlias({"lon", "long", "longitude"}) Double lng) {
}
