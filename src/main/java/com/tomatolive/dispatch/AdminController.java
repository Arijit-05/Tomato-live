package com.tomatolive.dispatch;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomatolive.auth.AuthPrincipal;
import com.tomatolive.auth.Role;
import com.tomatolive.shared.ApiException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/admin")
@Tag(name = "Admin", description = "Admin diagnostics and invariants")
@SecurityRequirement(name = "bearerAuth")
public class AdminController {

    private final JdbcClient jdbc;

    public AdminController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record InvariantsResponse(
            @JsonProperty("double_assignments") int doubleAssignments,
            @JsonProperty("over_capacity_riders") int overCapacityRiders) {}

    @GetMapping("/invariants")
    @Operation(summary = "Check system invariants (double assignments and over-capacity riders)")
    public InvariantsResponse invariants(@AuthenticationPrincipal AuthPrincipal caller) {
        if (caller.role() != Role.ADMIN) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Admin role required");
        }
        Integer doubleAssignments = jdbc.sql("""
                SELECT COUNT(*) FROM (
                    SELECT order_id FROM dispatch_offers
                    WHERE status = 'ACCEPTED'
                    GROUP BY order_id
                    HAVING COUNT(*) > 1
                ) t
                """)
                .query(Integer.class)
                .single();

        Integer overCapacity = jdbc.sql("""
                SELECT COUNT(*) FROM riders
                WHERE active_count < 0 OR active_count > capacity
                """)
                .query(Integer.class)
                .single();

        return new InvariantsResponse(
                doubleAssignments != null ? doubleAssignments : 0,
                overCapacity != null ? overCapacity : 0);
    }
}

