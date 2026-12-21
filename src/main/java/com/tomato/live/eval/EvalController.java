package com.tomato.live.eval;

import com.tomato.live.eval.EvalDtos.ActorsRequest;
import com.tomato.live.eval.EvalDtos.ActorsResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Grader test hook. The bean only exists when EVAL_ENABLED=true; otherwise the route
 * is simply not there (404), not merely forbidden.
 */
@RestController
@ConditionalOnProperty(name = "app.eval.enabled", havingValue = "true")
@Tag(name = "Eval", description = "Test hook for automated grading (only when EVAL_ENABLED=true)")
public class EvalController {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(EvalController.class);

    private final EvalService eval;

    public EvalController(EvalService eval) {
        this.eval = eval;
    }

    @PostMapping("/api/eval/actors")
    @Operation(summary = "Create riders (online near the point, given capacity), restaurants and customers with tokens")
    public ActorsResponse actors(@Valid @RequestBody ActorsRequest req) {
        ActorsResponse r = eval.create(req);
        log.info("Eval actors created: {} riders, {} restaurants, {} customers", r.riders().size(),
                r.restaurants().size(), r.customers().size());
        return r;
    }
}
