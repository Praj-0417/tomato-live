package com.tomato.live.dispatch;

import com.tomato.live.auth.CurrentUser;
import com.tomato.live.auth.Role;
import com.tomato.live.location.LocationService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Tag(name = "Riders", description = "Location pings, offers and accept")
@SecurityRequirement(name = "bearer")
public class OfferController {

    private final OfferService offers;
    private final LocationService locations;

    public OfferController(OfferService offers, LocationService locations) {
        this.offers = offers;
        this.locations = locations;
    }

    private void heartbeat(CurrentUser me, UUID riderId) {
        if (me.is(Role.RIDER) && me.id().equals(riderId)) {
            locations.heartbeat(riderId);
        }
    }

    @GetMapping("/api/riders/{id}/offers")
    @Operation(summary = "Live (pending, unexpired) offers for this rider: {\"offers\":[{\"offer_id\",\"order_id\"}]}")
    public Map<String, List<OfferService.OfferSummary>> offers(@PathVariable UUID id) {
        CurrentUser me = CurrentUser.get();
        heartbeat(me, id);
        return Map.of("offers", offers.pending(me, id));
    }

    @PostMapping("/api/riders/{id}/offers/{offerId}/accept")
    @Operation(summary = "Accept an offer within 30 s. 409 OFFER_EXPIRED / ORDER_ALREADY_ASSIGNED / RIDER_AT_CAPACITY")
    public Map<String, Object> accept(@PathVariable UUID id, @PathVariable UUID offerId) {
        CurrentUser me = CurrentUser.get();
        heartbeat(me, id);
        return offers.accept(me, id, offerId);
    }

    @PostMapping("/api/riders/{id}/offers/{offerId}/reject")
    @Operation(summary = "Decline an offer so dispatch moves to the next rider immediately")
    public Map<String, Object> reject(@PathVariable UUID id, @PathVariable UUID offerId) {
        return offers.reject(CurrentUser.get(), id, offerId);
    }
}
