package com.tomatolive.support;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomatolive.auth.AuthPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/support")
@Tag(name = "Support", description = "AI order support with deterministic fallback")
@SecurityRequirement(name = "bearerAuth")
public class SupportController {

    private final SupportService supportService;

    public SupportController(SupportService supportService) {
        this.supportService = supportService;
    }

    public record AskRequest(
            @NotBlank String question,
            @JsonProperty("order_id") UUID orderId) {}

    @PostMapping("/ask")
    @Operation(summary = "Ask AI support about an order (or caller's latest order)")
    public SupportService.SupportAskResponse ask(
            @AuthenticationPrincipal AuthPrincipal caller,
            @Valid @RequestBody AskRequest req) {
        return supportService.ask(caller, req.question(), req.orderId());
    }
}

