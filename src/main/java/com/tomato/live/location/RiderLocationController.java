package com.tomato.live.location;

import com.tomato.live.auth.CurrentUser;
import com.tomato.live.location.LocationDtos.PingRequest;
import com.tomato.live.location.LocationDtos.PingResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Tag(name = "Riders", description = "Location pings, offers and accept")
@SecurityRequirement(name = "bearer")
public class RiderLocationController {

    private final LocationService locations;

    public RiderLocationController(LocationService locations) {
        this.locations = locations;
    }

    @PostMapping("/api/riders/{id}/location")
    @Operation(summary = "Rider location ping (every ~5 s). Stored in Redis GEO; no Postgres write per ping.")
    public PingResponse ping(@PathVariable UUID id, @Valid @RequestBody PingRequest req) {
        return locations.ping(CurrentUser.get(), id, req);
    }
}
