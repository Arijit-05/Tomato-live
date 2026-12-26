package com.tomatolive.riders;

import com.tomatolive.auth.AuthPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import java.util.Map;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/riders")
@Tag(name = "Riders", description = "Rider location pings")
@SecurityRequirement(name = "bearerAuth")
public class RiderController {

    private final RiderLocationService locationService;

    public RiderController(RiderLocationService locationService) {
        this.locationService = locationService;
    }

    public record LocationPingRequest(
            @DecimalMin("-90.0") @DecimalMax("90.0") double lat,
            @DecimalMin("-180.0") @DecimalMax("180.0") double lng) {}

    @PostMapping("/{id}/location")
    @Operation(summary = "Update rider's live GPS location (Redis only)")
    public Map<String, Object> updateLocation(
            @AuthenticationPrincipal AuthPrincipal caller,
            @PathVariable UUID id,
            @Valid @RequestBody LocationPingRequest req) {
        locationService.pingLocation(caller, id, req.lat(), req.lng());
        return Map.of("ok", true);
    }
}

