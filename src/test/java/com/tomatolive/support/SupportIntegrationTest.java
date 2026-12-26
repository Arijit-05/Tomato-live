package com.tomatolive.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.tomatolive.auth.JwtService;
import com.tomatolive.auth.Role;
import com.tomatolive.eval.EvalService;
import com.tomatolive.orders.OrderStatus;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "enable-eval-hooks=true",
        "gemini.api-key="
})
class SupportIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private EvalService evalService;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private JdbcClient jdbc;

    @Test
    void supportAskDefaultsToLatestOrderEnforcesOwnershipAndFallsBack() throws Exception {
        var actors = evalService.createActors(0, 1, 2, 12.9716, 77.5946, 2);
        UUID restId = actors.restaurants().get(0).id();
        UUID cust1Id = actors.customers().get(0).id();
        String cust1Token = actors.customers().get(0).token();
        UUID cust2Id = actors.customers().get(1).id();
        String cust2Token = actors.customers().get(1).token();
        String adminToken = jwtService.issueToken(UUID.randomUUID(), "admin@test.local", Role.ADMIN);

        List<UUID> orderIds = new ArrayList<>();
        try {
            String resp = mockMvc.perform(post("/api/orders")
                            .header("Authorization", "Bearer " + cust1Token)
                            .header("Idempotency-Key", "sup-" + UUID.randomUUID())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"restaurant_id\":\"%s\",\"total\":150.00}".formatted(restId)))
                    .andExpect(status().isCreated())
                    .andReturn().getResponse().getContentAsString();
            UUID orderId = UUID.fromString(objectMapper.readTree(resp).get("id").asText());
            orderIds.add(orderId);

            // Ask without order_id -> defaults to cust1's latest order, falls back cleanly
            mockMvc.perform(post("/api/support/ask")
                            .header("Authorization", "Bearer " + cust1Token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"question\":\"Where is my order?\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.order_id").value(orderId.toString()))
                    .andExpect(jsonPath("$.status").value("PLACED"))
                    .andExpect(jsonPath("$.delay_reason").value("PAYMENT_PENDING"))
                    .andExpect(jsonPath("$.source").value("fallback"))
                    .andExpect(jsonPath("$.answer").isNotEmpty());

            // Cust2 cannot ask about Cust1's order -> 403
            mockMvc.perform(post("/api/support/ask")
                            .header("Authorization", "Bearer " + cust2Token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"question\":\"Status?\",\"order_id\":\"%s\"}".formatted(orderId)))
                    .andExpect(status().isForbidden());

            // Admin delays endpoint
            mockMvc.perform(get("/api/admin/delays")
                            .header("Authorization", "Bearer " + cust1Token))
                    .andExpect(status().isForbidden());

            mockMvc.perform(get("/api/admin/delays")
                            .header("Authorization", "Bearer " + adminToken))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.total_active").isNumber())
                    .andExpect(jsonPath("$.orders").isArray());
        } finally {
            for (UUID oid : orderIds) {
                jdbc.sql("DELETE FROM order_idempotency WHERE order_id = :id").param("id", oid).update();
                jdbc.sql("DELETE FROM order_events WHERE order_id = :id").param("id", oid).update();
                jdbc.sql("DELETE FROM orders WHERE id = :id").param("id", oid).update();
            }
            for (UUID uid : List.of(restId, cust1Id, cust2Id)) {
                jdbc.sql("DELETE FROM users WHERE id = :id").param("id", uid).update();
            }
        }
    }

    @Test
    void contradictionDetectorCatchesWrongStatusFromModel() {
        assertThat(GeminiClient.contradictsDatabaseStatus("Your order is DELIVERED!", OrderStatus.PLACED))
                .isTrue();
        assertThat(GeminiClient.contradictsDatabaseStatus("Your order is currently PLACED.", OrderStatus.PLACED))
                .isFalse();
    }
}

