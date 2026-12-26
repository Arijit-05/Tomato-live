package com.tomatolive.eval;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomatolive.shared.ApiException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/eval")
@Tag(name = "Eval", description = "Bulk actor creation for simulation and load testing")
public class EvalController {

    private final EvalService evalService;
    private final boolean enabled;

    public EvalController(
            EvalService evalService,
            @Value("${enable-eval-hooks:false}") boolean enabled) {
        this.evalService = evalService;
        this.enabled = enabled;
    }

    public record Near(double lat, double lng) {}

    public record EvalActorsRequest(
            @Min(0) @Max(2000) int riders,
            @Min(0) @Max(2000) int restaurants,
            @Min(0) @Max(5000) int customers,
            @NotNull @Valid Near near,
            @JsonProperty("rider_capacity") @Positive Integer riderCapacity) {}

    @PostMapping("/actors")
    @Operation(summary = "Bulk-create riders, restaurants, and customers (when ENABLE_EVAL_HOOKS=true)")
    public EvalService.EvalActorsResponse createActors(@Valid @RequestBody EvalActorsRequest req) {
        if (!enabled) {
            throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Eval hooks are disabled");
        }
        int capacity = req.riderCapacity() != null ? req.riderCapacity() : 2;
        return evalService.createActors(
                req.riders(),
                req.restaurants(),
                req.customers(),
                req.near().lat(),
                req.near().lng(),
                capacity);
    }
}

