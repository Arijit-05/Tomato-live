package com.tomatolive.dispatch;

import com.tomatolive.auth.AuthPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/riders")
@Tag(name = "Riders", description = "Rider offers and acceptance")
@SecurityRequirement(name = "bearerAuth")
public class OfferController {

    private final DispatchService dispatchService;

    public OfferController(DispatchService dispatchService) {
        this.dispatchService = dispatchService;
    }

    @GetMapping("/{id}/offers")
    @Operation(summary = "List unexpired pending offers for a rider")
    public DispatchService.OffersResponse getOffers(
            @AuthenticationPrincipal AuthPrincipal caller,
            @PathVariable UUID id) {
        return dispatchService.listPendingOffers(caller, id);
    }

    @PostMapping("/{id}/offers/{offerId}/accept")
    @Operation(summary = "Accept a pending dispatch offer")
    public DispatchService.AcceptOfferResponse acceptOffer(
            @AuthenticationPrincipal AuthPrincipal caller,
            @PathVariable UUID id,
            @PathVariable UUID offerId) {
        return dispatchService.acceptOffer(caller, id, offerId);
    }
}

