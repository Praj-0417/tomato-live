package com.tomato.live.dispatch;

import com.tomato.live.auth.CurrentUser;
import com.tomato.live.auth.Role;
import com.tomato.live.common.ApiException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Ops view of the surge signal that drives batching and assignment (bonus). */
@RestController
@Validated
@Tag(name = "Ops", description = "Admin views")
@SecurityRequirement(name = "bearer")
public class SurgeController {

    private final SurgeMonitor surge;

    public SurgeController(SurgeMonitor surge) {
        this.surge = surge;
    }

    @GetMapping("/api/ops/surge")
    @Operation(summary = "Admin: demand (READY orders waiting) vs supply (free online riders) within 3 km, "
            + "and the level (NORMAL, BUSY, SURGE) that tunes batching and assignment")
    public Map<String, Object> surge(@RequestParam @DecimalMin("-90") @DecimalMax("90") double lat,
                                     @RequestParam @DecimalMin("-180") @DecimalMax("180") double lng) {
        if (!CurrentUser.get().is(Role.ADMIN)) {
            throw ApiException.forbidden("Only admins can view surge");
        }
        SurgeMonitor.Snapshot s = surge.fresh(lat, lng);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("level", s.level());
        m.put("waiting_orders", s.demand());
        m.put("free_riders", s.supply());
        m.put("ratio", s.ratio());
        m.put("radius_km", SurgeMonitor.RADIUS_KM);
        m.put("tuning", SurgeAwareStrategy.TUNING.get(s.level()));
        return m;
    }
}
