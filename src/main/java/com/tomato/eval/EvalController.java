package com.tomato.eval;

import com.tomato.common.error.ApiException;
import com.tomato.eval.dto.EvalActorsRequest;
import com.tomato.eval.dto.EvalActorsResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/eval")
@Tag(name = "Eval", description = "Test hook endpoints (disabled unless EVAL_ENABLED=true)")
public class EvalController {

    private final EvalService evalService;
    private final boolean evalEnabled;

    public EvalController(EvalService evalService, @Value("${app.eval.enabled:false}") boolean evalEnabled) {
        this.evalService = evalService;
        this.evalEnabled = evalEnabled;
    }

    @PostMapping("/actors")
    @SecurityRequirements
    @Operation(summary = "Create eval riders, restaurants, and customers and return JWTs (requires EVAL_ENABLED=true)")
    public EvalActorsResponse createActors(@Valid @RequestBody EvalActorsRequest request) {
        if (!evalEnabled) {
            throw ApiException.notFound("Eval endpoint is disabled");
        }
        return evalService.createActors(request);
    }
}
