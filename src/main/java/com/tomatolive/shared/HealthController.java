package com.tomatolive.shared;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Tag(name = "System", description = "System health and metadata")
public class HealthController {

    @GetMapping("/health")
    @Operation(summary = "Health check (does not touch Postgres)")
    public Map<String, String> health() {
        return Map.of("status", "ok");
    }
}

