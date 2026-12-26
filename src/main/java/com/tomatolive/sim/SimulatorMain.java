package com.tomatolive.sim;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Standalone Java load simulator for Tomato Live.
 * Run with:
 *   ./mvnw -q exec:java -Dexec.mainClass=com.tomatolive.sim.SimulatorMain \
 *     -Dexec.args="--url http://localhost:8080 --orders 200 --riders 100"
 */
public class SimulatorMain {

    private static final double CENTER_LAT = 12.9716;
    private static final double CENTER_LNG = 77.5946;

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    private final ObjectMapper mapper = JsonMapper.builder().build();

    private final String baseUrl;
    private final int totalOrders;
    private final int totalRiders;
    private final String webhookSecret;
    private final String adminEmail;
    private final String adminPassword;

    public SimulatorMain(
            String baseUrl,
            int totalOrders,
            int totalRiders,
            String webhookSecret,
            String adminEmail,
            String adminPassword) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.totalOrders = totalOrders;
        this.totalRiders = totalRiders;
        this.webhookSecret = webhookSecret;
        this.adminEmail = adminEmail;
        this.adminPassword = adminPassword;
    }

    public static void main(String[] args) throws Exception {
        String url = "http://localhost:8080";
        int orders = 200;
        int riders = 100;
        String secret = System.getenv().getOrDefault("WEBHOOK_SECRET", "whsec_aiopen_r2_test");
        String adminEmail = System.getenv().getOrDefault("ADMIN_EMAIL", "");
        String adminPass = System.getenv().getOrDefault("ADMIN_PASSWORD", "");

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--url" -> url = args[++i];
                case "--orders" -> orders = Integer.parseInt(args[++i]);
                case "--riders" -> riders = Integer.parseInt(args[++i]);
                case "--webhook-secret" -> secret = args[++i];
                case "--admin-email" -> adminEmail = args[++i];
                case "--admin-password" -> adminPass = args[++i];
                default -> { }
            }
        }

        new SimulatorMain(url, orders, riders, secret, adminEmail, adminPass).run();
    }

    private record Actor(String id, String token) {}

    public void run() throws Exception {
        System.out.printf("Starting simulation: url=%s orders=%d riders=%d%n", baseUrl, totalOrders, totalRiders);
        int restaurantsCount = Math.max(5, totalOrders / 10);
        int customersCount = Math.max(10, totalOrders / 5);

        JsonNode actors = postJson("/api/eval/actors", null, null, Map.of(
                "riders", totalRiders,
                "restaurants", restaurantsCount,
                "customers", customersCount,
                "near", Map.of("lat", CENTER_LAT, "lng", CENTER_LNG),
                "rider_capacity", 2));

        List<Actor> riders = parseActors(actors.get("riders"));
        List<Actor> restaurants = parseActors(actors.get("restaurants"));
        List<Actor> customers = parseActors(actors.get("customers"));
        Map<String, double[]> riderPositions = new ConcurrentHashMap<>();
        for (Actor r : riders) {
            riderPositions.put(r.id(), new double[] {
                    CENTER_LAT + (ThreadLocalRandom.current().nextDouble() - 0.5) * 0.01,
                    CENTER_LNG + (ThreadLocalRandom.current().nextDouble() - 0.5) * 0.01
            });
        }

        // Send initial location pings for all riders
        for (Actor r : riders) {
            double[] pos = riderPositions.get(r.id());
            postJson("/api/riders/" + r.id() + "/location", r.token(), null,
                    Map.of("lat", pos[0], "lng", pos[1]));
        }

        // Schedule 5s location pings
        ScheduledExecutorService pingScheduler = Executors.newScheduledThreadPool(4);
        pingScheduler.scheduleAtFixedRate(() -> {
            for (Actor r : riders) {
                try {
                    double[] pos = riderPositions.get(r.id());
                    pos[0] += (ThreadLocalRandom.current().nextDouble() - 0.5) * 0.001;
                    pos[1] += (ThreadLocalRandom.current().nextDouble() - 0.5) * 0.001;
                    postJson("/api/riders/" + r.id() + "/location", r.token(), null,
                            Map.of("lat", pos[0], "lng", pos[1]));
                } catch (Exception ignored) { }
            }
        }, 5, 5, TimeUnit.SECONDS);

        AtomicInteger deliveredCount = new AtomicInteger();
        var workerPool = Executors.newFixedThreadPool(16);

        try {
            // Create, pay, accept, and mark READY all orders
            for (int i = 0; i < totalOrders; i++) {
                final int idx = i;
                workerPool.submit(() -> {
                    try {
                        Actor cust = customers.get(idx % customers.size());
                        Actor rest = restaurants.get(idx % restaurants.size());
                        JsonNode order = postJson("/api/orders", cust.token(), "sim-" + UUID.randomUUID(), Map.of(
                                "restaurant_id", rest.id(),
                                "total", 199.00));
                        String orderId = order.get("id").asText();

                        String webhookBody = mapper.writeValueAsString(Map.of(
                                "id", "sim_evt_" + UUID.randomUUID(),
                                "type", "payment.succeeded",
                                "data", Map.of("order_id", orderId, "amount", 199.00)));
                        postSignedWebhook(webhookBody);

                        postJson("/api/orders/" + orderId + "/status", rest.token(), null,
                                Map.of("status", "ACCEPTED"));
                        postJson("/api/orders/" + orderId + "/status", rest.token(), null,
                                Map.of("status", "READY"));
                    } catch (Exception e) {
                        System.err.println("Order setup failed: " + e.getMessage());
                    }
                });
            }

            // Poll offers, accept, pick up, and deliver until all orders finish or timeout
            long deadline = System.currentTimeMillis() + 180_000;
            while (deliveredCount.get() < totalOrders && System.currentTimeMillis() < deadline) {
                for (Actor r : riders) {
                    try {
                        JsonNode offersResp = getJson("/api/riders/" + r.id() + "/offers", r.token());
                        for (JsonNode offer : offersResp.path("offers")) {
                            String offerId = offer.get("offer_id").asText();
                            String orderId = offer.get("order_id").asText();
                            JsonNode acc = postJson(
                                    "/api/riders/" + r.id() + "/offers/" + offerId + "/accept",
                                    r.token(), null, Map.of());
                            if (acc.path("ok").asBoolean(false)) {
                                postJson("/api/orders/" + orderId + "/status", r.token(), null,
                                        Map.of("status", "PICKED_UP"));
                                postJson("/api/orders/" + orderId + "/status", r.token(), null,
                                        Map.of("status", "DELIVERED"));
                                int done = deliveredCount.incrementAndGet();
                                if (done % 25 == 0 || done == totalOrders) {
                                    System.out.printf("Delivered %d / %d%n", done, totalOrders);
                                }
                            }
                        }
                    } catch (Exception ignored) { }
                }
                Thread.sleep(300);
            }
        } finally {
            workerPool.shutdown();
            pingScheduler.shutdownNow();
        }

        if (!adminEmail.isBlank() && !adminPassword.isBlank()) {
            JsonNode login = postJson("/api/auth/login", null, null, Map.of(
                    "email", adminEmail,
                    "password", adminPassword));
            String adminToken = login.get("token").asText();
            JsonNode invariants = getJson("/api/admin/invariants", adminToken);
            System.out.println("Invariants: " + mapper.writeValueAsString(invariants));
        } else {
            System.out.println("Set ADMIN_EMAIL and ADMIN_PASSWORD to print /api/admin/invariants automatically.");
        }
    }

    private List<Actor> parseActors(JsonNode arr) {
        List<Actor> list = new ArrayList<>();
        for (JsonNode n : arr) {
            list.add(new Actor(n.get("id").asText(), n.get("token").asText()));
        }
        return list;
    }

    private JsonNode getJson(String path, String token) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path)).GET();
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        HttpResponse<String> resp = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        return mapper.readTree(resp.body());
    }

    private JsonNode postJson(String path, String token, String idempotencyKey, Object body) throws Exception {
        String json = mapper.writeValueAsString(body);
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json));
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        if (idempotencyKey != null) {
            b.header("Idempotency-Key", idempotencyKey);
        }
        HttpResponse<String> resp = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 500) {
            throw new IllegalStateException("HTTP " + resp.statusCode() + " on " + path + ": " + resp.body());
        }
        return mapper.readTree(resp.body());
    }

    private void postSignedWebhook(String rawBody) throws Exception {
        long ts = Instant.now().getEpochSecond();
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(webhookSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update((ts + ".").getBytes(StandardCharsets.UTF_8));
        byte[] sig = mac.doFinal(rawBody.getBytes(StandardCharsets.UTF_8));
        String header = "t=" + ts + ",v1=" + HexFormat.of().formatHex(sig);

        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/api/payments/webhook"))
                .header("Content-Type", "application/json")
                .header("X-Signature", header)
                .POST(HttpRequest.BodyPublishers.ofString(rawBody))
                .build();
        http.send(req, HttpResponse.BodyHandlers.ofString());
    }
}

