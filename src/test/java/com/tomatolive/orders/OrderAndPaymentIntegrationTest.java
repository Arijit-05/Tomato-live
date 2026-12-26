package com.tomatolive.orders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.tomatolive.auth.JwtService;
import com.tomatolive.auth.Role;
import com.tomatolive.eval.EvalService;
import com.tomatolive.payments.PaymentWebhookService;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "webhook.secret=whsec_test_secret",
        "enable-eval-hooks=true"
})
class OrderAndPaymentIntegrationTest {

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

    @Value("${webhook.secret}")
    private String webhookSecret;

    @Test
    void orderIdempotencyWebhookAndStateMachineWork() throws Exception {
        var actors = evalService.createActors(1, 1, 2, 12.9716, 77.5946, 2);
        UUID restId = actors.restaurants().get(0).id();
        String restToken = actors.restaurants().get(0).token();
        UUID cust1Id = actors.customers().get(0).id();
        String cust1Token = actors.customers().get(0).token();
        UUID cust2Id = actors.customers().get(1).id();
        String cust2Token = actors.customers().get(1).token();
        UUID riderId = actors.riders().get(0).id();
        String adminToken = jwtService.issueToken(UUID.randomUUID(), "admin@test.local", Role.ADMIN);

        List<UUID> createdOrderIds = new ArrayList<>();
        try {
            String orderBody = """
                    {"restaurant_id":"%s","items":[{"name":"Biryani","qty":2,"price":150.00}]}
                    """.formatted(restId);

            // Missing Idempotency-Key -> 400
            mockMvc.perform(post("/api/orders")
                            .header("Authorization", "Bearer " + cust1Token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(orderBody))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("MISSING_IDEMPOTENCY_KEY"));

            // Create order -> 201, total = 300.00
            String idemKey = "key-" + UUID.randomUUID();
            String createResp = mockMvc.perform(post("/api/orders")
                            .header("Authorization", "Bearer " + cust1Token)
                            .header("Idempotency-Key", idemKey)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(orderBody))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.status").value("PLACED"))
                    .andExpect(jsonPath("$.payment_status").value("PENDING"))
                    .andExpect(jsonPath("$.total").value(300.0))
                    .andReturn().getResponse().getContentAsString();

            UUID orderId = UUID.fromString(objectMapper.readTree(createResp).get("id").asText());
            createdOrderIds.add(orderId);

            // Same key + same body -> 200 with same order id
            mockMvc.perform(post("/api/orders")
                            .header("Authorization", "Bearer " + cust1Token)
                            .header("Idempotency-Key", idemKey)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(orderBody))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.id").value(orderId.toString()));

            // Same key + different body -> 422
            String diffBody = """
                    {"restaurant_id":"%s","items":[{"name":"Biryani","qty":1,"price":150.00}]}
                    """.formatted(restId);
            mockMvc.perform(post("/api/orders")
                            .header("Authorization", "Bearer " + cust1Token)
                            .header("Idempotency-Key", idemKey)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(diffBody))
                    .andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.error.code").value("IDEMPOTENCY_CONFLICT"));

            // Other customer cannot view order -> 403
            mockMvc.perform(get("/api/orders/" + orderId)
                            .header("Authorization", "Bearer " + cust2Token))
                    .andExpect(status().isForbidden());

            // Restaurant cannot ACCEPT before payment -> 409
            mockMvc.perform(post("/api/orders/" + orderId + "/status")
                            .header("Authorization", "Bearer " + restToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"status\":\"ACCEPTED\"}"))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error.code").value("ILLEGAL_TRANSITION"));

            // Webhook: forged signature -> 401
            String webhookBody = """
                    {"id":"evt_%s","type":"payment.succeeded","data":{"order_id":"%s","amount":300.00}}
                    """.formatted(UUID.randomUUID(), orderId);
            mockMvc.perform(post("/api/payments/webhook")
                            .header("X-Signature", "t=" + Instant.now().getEpochSecond() + ",v1=deadbeef")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(webhookBody))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.error.code").value("INVALID_SIGNATURE"));

            // Webhook: stale timestamp -> 400
            long staleTs = Instant.now().getEpochSecond() - 600;
            mockMvc.perform(post("/api/payments/webhook")
                            .header("X-Signature", sign(staleTs, webhookBody))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(webhookBody))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("STALE_TIMESTAMP"));

            // Webhook: amount mismatch -> 422
            String badAmountBody = """
                    {"id":"evt_%s","type":"payment.succeeded","data":{"order_id":"%s","amount":100.00}}
                    """.formatted(UUID.randomUUID(), orderId);
            long nowTs = Instant.now().getEpochSecond();
            mockMvc.perform(post("/api/payments/webhook")
                            .header("X-Signature", sign(nowTs, badAmountBody))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(badAmountBody))
                    .andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.error.code").value("AMOUNT_MISMATCH"));

            // Webhook: valid -> 200 ok
            mockMvc.perform(post("/api/payments/webhook")
                            .header("X-Signature", sign(nowTs, webhookBody))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(webhookBody))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.ok").value(true));

            // Webhook: repeated event id -> 200 duplicate
            mockMvc.perform(post("/api/payments/webhook")
                            .header("X-Signature", sign(nowTs, webhookBody))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(webhookBody))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.duplicate").value(true));

            // Restaurant: PLACED -> ACCEPTED -> READY
            mockMvc.perform(post("/api/orders/" + orderId + "/status")
                            .header("Authorization", "Bearer " + restToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"status\":\"ACCEPTED\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("ACCEPTED"));

            // Customer cannot cancel after ACCEPTED -> 409
            mockMvc.perform(post("/api/orders/" + orderId + "/status")
                            .header("Authorization", "Bearer " + cust1Token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"status\":\"CANCELLED\"}"))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error.code").value("ILLEGAL_TRANSITION"));

            mockMvc.perform(post("/api/orders/" + orderId + "/status")
                            .header("Authorization", "Bearer " + restToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"status\":\"READY\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("READY"));

            // Admin can cancel from READY
            mockMvc.perform(post("/api/orders/" + orderId + "/status")
                            .header("Authorization", "Bearer " + adminToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"status\":\"CANCELLED\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("CANCELLED"));
        } finally {
            cleanup(createdOrderIds, List.of(restId, cust1Id, cust2Id, riderId));
        }
    }

    @Test
    void concurrentDuplicateIdempotencyKeyCreatesOnlyOneOrder() throws Exception {
        var actors = evalService.createActors(0, 1, 1, 12.9716, 77.5946, 2);
        UUID restId = actors.restaurants().get(0).id();
        UUID custId = actors.customers().get(0).id();
        String custToken = actors.customers().get(0).token();

        String idemKey = "concurrent-" + UUID.randomUUID();
        String body = """
                {"restaurant_id":"%s","total":250.00}
                """.formatted(restId);

        Set<UUID> returnedIds = ConcurrentHashMap.newKeySet();
        try (var pool = Executors.newFixedThreadPool(5)) {
            List<Callable<Void>> tasks = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                tasks.add(() -> {
                    String resp = mockMvc.perform(post("/api/orders")
                                    .header("Authorization", "Bearer " + custToken)
                                    .header("Idempotency-Key", idemKey)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(body))
                            .andReturn().getResponse().getContentAsString();
                    JsonNode node = objectMapper.readTree(resp);
                    returnedIds.add(UUID.fromString(node.get("id").asText()));
                    return null;
                });
            }
            List<Future<Void>> futures = pool.invokeAll(tasks);
            for (Future<Void> f : futures) {
                f.get();
            }
            assertThat(returnedIds).hasSize(1);
        } finally {
            cleanup(new ArrayList<>(returnedIds), List.of(restId, custId));
        }
    }

    private String sign(long ts, String body) {
        byte[] mac = PaymentWebhookService.hmacSha256(
                webhookSecret.getBytes(StandardCharsets.UTF_8),
                (ts + ".").getBytes(StandardCharsets.UTF_8),
                body.getBytes(StandardCharsets.UTF_8));
        return "t=" + ts + ",v1=" + HexFormat.of().formatHex(mac);
    }

    private void cleanup(List<UUID> orderIds, List<UUID> userIds) {
        for (UUID oid : orderIds) {
            jdbc.sql("DELETE FROM payment_events WHERE order_id = :id").param("id", oid).update();
            jdbc.sql("DELETE FROM order_idempotency WHERE order_id = :id").param("id", oid).update();
            jdbc.sql("DELETE FROM order_events WHERE order_id = :id").param("id", oid).update();
            jdbc.sql("DELETE FROM dispatch_offers WHERE order_id = :id").param("id", oid).update();
            jdbc.sql("DELETE FROM orders WHERE id = :id").param("id", oid).update();
        }
        for (UUID uid : userIds) {
            jdbc.sql("DELETE FROM users WHERE id = :id").param("id", uid).update();
        }
    }
}

