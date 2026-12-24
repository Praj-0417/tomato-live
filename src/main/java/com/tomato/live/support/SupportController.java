package com.tomato.live.support;

import com.tomato.live.auth.CurrentUser;
import com.tomato.live.support.SupportDtos.AskRequest;
import com.tomato.live.support.SupportDtos.AskResponse;
import com.tomato.live.support.SupportDtos.DelayView;
import com.tomato.live.support.SupportDtos.DelayedOrder;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@EnableConfigurationProperties(SupportProperties.class)
@Tag(name = "Support", description = "AI support grounded in tool calls, and the ops delay classifier")
@SecurityRequirement(name = "bearer")
public class SupportController {

    private final SupportService support;

    public SupportController(SupportService support) {
        this.support = support;
    }

    @PostMapping("/api/support/ask")
    @Operation(summary = "Ask about an order (\"where is my order?\", \"why is it late?\"). The answer is built only "
            + "from the tools get_order, get_order_timeline, get_rider_location, get_eta; every call and result is "
            + "returned in tools_used. Rate limited to 10 requests/minute per user.")
    public AskResponse ask(@Valid @RequestBody AskRequest req) {
        return support.ask(CurrentUser.get(), req);
    }

    @GetMapping("/api/support/orders/{id}/delay")
    @Operation(summary = "Delay classification for one order (anyone who can see the order)")
    public DelayView delay(@PathVariable UUID id) {
        return support.delayFor(CurrentUser.get(), id);
    }

    @GetMapping("/api/support/delays")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Ops view (admin): active orders with their delay reason: NO_RIDER_AVAILABLE, "
            + "RESTAURANT_SLOW, RIDER_OFFLINE, RIDER_DELAYED, PAYMENT_PENDING, HIGH_DEMAND")
    public Map<String, List<DelayedOrder>> delays(@RequestParam(defaultValue = "false") boolean all,
                                                  @RequestParam(defaultValue = "100") @Min(1) @Max(500) int limit) {
        return Map.of("orders", support.delayedOrders(all, limit));
    }
}
