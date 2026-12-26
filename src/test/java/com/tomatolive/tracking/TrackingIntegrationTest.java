package com.tomatolive.tracking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.tomatolive.eval.EvalService;
import com.tomatolive.orders.OrderStatus;
import java.time.Instant;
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
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "enable-eval-hooks=true"
})
class TrackingIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private EvalService evalService;

    @Autowired
    private JdbcClient jdbc;

    @Test
    void etaCalculatorComputesBeforeAndAfterPickupAndReturnsNullWhenUnknown() {
        Instant now = Instant.now();
        // Before pickup (READY): 0km to restaurant, ~1.1km restaurant to customer
        Double before = EtaCalculator.computeFromCoords(
                OrderStatus.READY, now,
                12.9716, 77.5946,
                12.9816, 77.5946,
                12.9716, 77.5946,
                now);
        assertThat(before).isNotNull();
        assertThat(before).isGreaterThan(0.0);

        // After pickup (PICKED_UP): rider at customer -> ~0.0
        Double atDrop = EtaCalculator.computeFromCoords(
                OrderStatus.PICKED_UP, now,
                12.9716, 77.5946,
                12.9816, 77.5946,
                12.9816, 77.5946,
                now);
        assertThat(atDrop).isEqualTo(0.0);

        // Cancelled -> null
        Double cancelled = EtaCalculator.computeFromCoords(
                OrderStatus.CANCELLED, now,
                12.9716, 77.5946,
                12.9816, 77.5946,
                12.9716, 77.5946,
                now);
        assertThat(cancelled).isNull();
    }

    @Test
    void sseTrackAuthAndSnapshotEventWork() throws Exception {
        var actors = evalService.createActors(0, 1, 2, 12.9716, 77.5946, 2);
        UUID restId = actors.restaurants().get(0).id();
        UUID cust1Id = actors.customers().get(0).id();
        String cust1Token = actors.customers().get(0).token();
        UUID cust2Id = actors.customers().get(1).id();
        String cust2Token = actors.customers().get(1).token();

        List<UUID> orderIds = new ArrayList<>();
        try {
            String resp = mockMvc.perform(post("/api/orders")
                            .header("Authorization", "Bearer " + cust1Token)
                            .header("Idempotency-Key", "track-" + UUID.randomUUID())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"restaurant_id\":\"%s\",\"total\":120.00}".formatted(restId)))
                    .andExpect(status().isCreated())
                    .andReturn().getResponse().getContentAsString();
            UUID orderId = UUID.fromString(objectMapper.readTree(resp).get("id").asText());
            orderIds.add(orderId);

            // Other customer -> 403
            mockMvc.perform(get("/api/orders/" + orderId + "/track?token=" + cust2Token))
                    .andExpect(status().isForbidden());

            // Customer connects via ?token= -> receives snapshot event
            MvcResult result = mockMvc.perform(get("/api/orders/" + orderId + "/track?token=" + cust1Token))
                    .andExpect(request().asyncStarted())
                    .andReturn();

            // Complete async dispatch if needed, or inspect already-written SSE snapshot
            String body = result.getResponse().getContentAsString();
            if (body.isEmpty()) {
                result = mockMvc.perform(asyncDispatch(result)).andReturn();
                body = result.getResponse().getContentAsString();
            }
            assertThat(body).contains("event:snapshot");
            assertThat(body).contains(orderId.toString());
            assertThat(body).contains("\"eta_minutes\":null");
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
}

