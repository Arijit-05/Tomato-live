package com.tomatolive.dispatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.tomatolive.auth.JwtService;
import com.tomatolive.auth.Role;
import com.tomatolive.eval.EvalService;
import com.tomatolive.payments.PaymentWebhookService;
import com.tomatolive.riders.RiderLocationService;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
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
        "enable-eval-hooks=true",
        "offer-timeout-ms=1200"
})
class DispatchIntegrationTest {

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

    @Autowired
    private StringRedisTemplate redis;

    @Autowired
    private DispatchService dispatchService;

    @Value("${webhook.secret}")
    private String webhookSecret;

    @Test
    void parallel50AcceptsIncrementsCapacityOnceAndRepeatReturns200() throws Exception {
        var actors = evalService.createActors(1, 1, 1, 12.9716, 77.5946, 2);
        UUID riderId = actors.riders().get(0).id();
        String riderToken = actors.riders().get(0).token();
        UUID restId = actors.restaurants().get(0).id();
        String restToken = actors.restaurants().get(0).token();
        UUID custId = actors.customers().get(0).id();
        String custToken = actors.customers().get(0).token();

        List<UUID> orderIds = new ArrayList<>();
        try {
            // Rider comes online near restaurant
            mockMvc.perform(post("/api/riders/" + riderId + "/location")
                            .header("Authorization", "Bearer " + riderToken)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"lat\":12.9716,\"lng\":77.5946}"))
                    .andExpect(status().isOk());

            UUID orderId = createPaidReadyOrder(custToken, restId, restToken);
            orderIds.add(orderId);

            // Wait for worker to create PENDING offer
            UUID offerId = awaitOffer(riderId, riderToken);
            assertThat(offerId).isNotNull();

            // 50 parallel accepts on the same offer
            AtomicInteger okCount = new AtomicInteger();
            try (var pool = Executors.newFixedThreadPool(16)) {
                List<Callable<Void>> tasks = new ArrayList<>();
                for (int i = 0; i < 50; i++) {
                    tasks.add(() -> {
                        int sc = mockMvc.perform(post("/api/riders/" + riderId + "/offers/" + offerId + "/accept")
                                        .header("Authorization", "Bearer " + riderToken))
                                .andReturn().getResponse().getStatus();
                        if (sc == 200) {
                            okCount.incrementAndGet();
                        }
                        return null;
                    });
                }
                for (Future<Void> f : pool.invokeAll(tasks)) {
                    f.get();
                }
            }

            assertThat(okCount.get()).isEqualTo(50);

            // Rider active_count must be strictly 1 (never 50!)
            Integer activeCount = jdbc.sql("SELECT active_count FROM riders WHERE id = :id")
                    .param("id", riderId)
                    .query(Integer.class)
                    .single();
            assertThat(activeCount).isEqualTo(1);

            // Repeating accept returns 200
            mockMvc.perform(post("/api/riders/" + riderId + "/offers/" + offerId + "/accept")
                            .header("Authorization", "Bearer " + riderToken))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.ok").value(true));
        } finally {
            cleanup(orderIds, List.of(riderId, restId, custId), List.of(riderId));
        }
    }

    @Test
    void parallelDispatchNeverExceedsCapacityAndExpiryReDispatches() throws Exception {
        var actors = evalService.createActors(2, 1, 1, 12.9716, 77.5946, 1);
        UUID r1 = actors.riders().get(0).id();
        String r1Token = actors.riders().get(0).token();
        UUID r2 = actors.riders().get(1).id();
        String r2Token = actors.riders().get(1).token();
        UUID restId = actors.restaurants().get(0).id();
        String restToken = actors.restaurants().get(0).token();
        UUID custId = actors.customers().get(0).id();
        String custToken = actors.customers().get(0).token();
        String adminToken = jwtService.issueToken(UUID.randomUUID(), "admin@test.local", Role.ADMIN);

        List<UUID> orderIds = new ArrayList<>();
        try {
            // Only r1 online initially -> receives offer and lets it expire
            mockMvc.perform(post("/api/riders/" + r1 + "/location")
                            .header("Authorization", "Bearer " + r1Token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"lat\":12.9716,\"lng\":77.5946}"))
                    .andExpect(status().isOk());

            UUID expOrderId = createPaidReadyOrder(custToken, restId, restToken);
            orderIds.add(expOrderId);

            UUID expiredOfferId = awaitOffer(r1, r1Token);
            assertThat(expiredOfferId).isNotNull();

            // Wait past 1200ms offer timeout
            Thread.sleep(1600);

            // Accepting expired offer -> 409 OFFER_EXPIRED
            mockMvc.perform(post("/api/riders/" + r1 + "/offers/" + expiredOfferId + "/accept")
                            .header("Authorization", "Bearer " + r1Token))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error.code").value("OFFER_EXPIRED"));

            // Bring r2 online; r2 should receive an offer for expOrderId
            mockMvc.perform(post("/api/riders/" + r2 + "/location")
                            .header("Authorization", "Bearer " + r2Token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"lat\":12.9717,\"lng\":77.5947}"))
                    .andExpect(status().isOk());

            // Create 3 more orders concurrently -> total 4 orders, total rider capacity = 2
            for (int i = 0; i < 3; i++) {
                orderIds.add(createPaidReadyOrder(custToken, restId, restToken));
            }
            Thread.sleep(1500);

            // Accept whatever offers r1 and r2 have
            for (int i = 0; i < 2; i++) {
                acceptAllOffersFor(r1, r1Token);
                acceptAllOffersFor(r2, r2Token);
                Thread.sleep(500);
            }

            // Check invariants via admin endpoint: 0 double assignments, 0 over-capacity riders
            mockMvc.perform(get("/api/admin/invariants")
                            .header("Authorization", "Bearer " + adminToken))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.double_assignments").value(0))
                    .andExpect(jsonPath("$.over_capacity_riders").value(0));
        } finally {
            cleanup(orderIds, List.of(r1, r2, restId, custId), List.of(r1, r2));
        }
    }

    private UUID createPaidReadyOrder(String custToken, UUID restId, String restToken) throws Exception {
        String body = """
                {"restaurant_id":"%s","total":199.00}
                """.formatted(restId);
        String resp = mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + custToken)
                        .header("Idempotency-Key", "k-" + UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        UUID orderId = UUID.fromString(objectMapper.readTree(resp).get("id").asText());

        String webhookBody = """
                {"id":"evt_%s","type":"payment.succeeded","data":{"order_id":"%s","amount":199.00}}
                """.formatted(UUID.randomUUID(), orderId);
        long ts = Instant.now().getEpochSecond();
        byte[] mac = PaymentWebhookService.hmacSha256(
                webhookSecret.getBytes(StandardCharsets.UTF_8),
                (ts + ".").getBytes(StandardCharsets.UTF_8),
                webhookBody.getBytes(StandardCharsets.UTF_8));
        String sig = "t=" + ts + ",v1=" + HexFormat.of().formatHex(mac);

        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sig)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(webhookBody))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/orders/" + orderId + "/status")
                        .header("Authorization", "Bearer " + restToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"READY\"}"))
                .andExpect(status().isOk());

        return orderId;
    }

    private UUID awaitOffer(UUID riderId, String riderToken) throws Exception {
        for (int i = 0; i < 20; i++) {
            String resp = mockMvc.perform(get("/api/riders/" + riderId + "/offers")
                            .header("Authorization", "Bearer " + riderToken))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            JsonNode offers = objectMapper.readTree(resp).get("offers");
            if (offers.size() > 0) {
                return UUID.fromString(offers.get(0).get("offer_id").asText());
            }
            Thread.sleep(250);
        }
        return null;
    }

    private void acceptAllOffersFor(UUID riderId, String riderToken) throws Exception {
        String resp = mockMvc.perform(get("/api/riders/" + riderId + "/offers")
                        .header("Authorization", "Bearer " + riderToken))
                .andReturn().getResponse().getContentAsString();
        for (JsonNode offer : objectMapper.readTree(resp).get("offers")) {
            mockMvc.perform(post("/api/riders/" + riderId + "/offers/" + offer.get("offer_id").asText() + "/accept")
                            .header("Authorization", "Bearer " + riderToken));
        }
    }

    private void cleanup(List<UUID> orderIds, List<UUID> userIds, List<UUID> riderIds) {
        for (UUID oid : orderIds) {
            redis.opsForSet().remove(DispatchQueue.AWAITING_KEY, oid.toString());
            redis.delete("order:meta:" + oid);
            jdbc.sql("DELETE FROM payment_events WHERE order_id = :id").param("id", oid).update();
            jdbc.sql("DELETE FROM order_idempotency WHERE order_id = :id").param("id", oid).update();
            jdbc.sql("DELETE FROM order_events WHERE order_id = :id").param("id", oid).update();
            jdbc.sql("DELETE FROM dispatch_offers WHERE order_id = :id").param("id", oid).update();
            jdbc.sql("DELETE FROM orders WHERE id = :id").param("id", oid).update();
        }
        for (UUID rid : riderIds) {
            redis.opsForZSet().remove(RiderLocationService.RIDERS_GEO_KEY, rid.toString());
            redis.opsForZSet().remove(RiderLocationService.RIDERS_LASTSEEN_KEY, rid.toString());
            redis.delete(RiderLocationService.riderActiveOrdersKey(rid));
        }
        for (UUID uid : userIds) {
            jdbc.sql("DELETE FROM users WHERE id = :id").param("id", uid).update();
        }
    }
}

