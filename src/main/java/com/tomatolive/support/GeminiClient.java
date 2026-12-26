package com.tomatolive.support;

import com.tomatolive.auth.AuthPrincipal;
import com.tomatolive.orders.OrderStatus;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
public class GeminiClient {

    private static final Logger log = LoggerFactory.getLogger(GeminiClient.class);

    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final SupportTools tools;
    private final String apiKey;
    private final String model;

    public GeminiClient(
            ObjectMapper objectMapper,
            SupportTools tools,
            @Value("${gemini.api-key:}") String apiKey,
            @Value("${gemini.model:gemini-3.1-flash-lite}") String model) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(4));
        factory.setReadTimeout(Duration.ofSeconds(8));
        this.restClient = RestClient.builder().requestFactory(factory).build();
        this.objectMapper = objectMapper;
        this.tools = tools;
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.model = model;
    }

    public String ask(AuthPrincipal caller, UUID orderId, OrderStatus dbStatus, String question) {
        if (apiKey.isBlank()) {
            return null;
        }

        try {
            List<Map<String, Object>> contents = new ArrayList<>();
            contents.add(Map.of(
                    "role", "user",
                    "parts", List.of(Map.of("text",
                            "You are Tomato Live order support. Always call the read-only tools for order_id="
                                    + orderId + " before answering. Never invent an ETA or contradict tool data. "
                                    + "Customer question: " + question))));

            boolean calledAnyTool = false;
            String url = "https://generativelanguage.googleapis.com/v1beta/models/"
                    + model + ":generateContent?key=" + apiKey;

            for (int turn = 0; turn < 3; turn++) {
                Map<String, Object> reqBody = new LinkedHashMap<>();
                reqBody.put("contents", contents);
                reqBody.put("tools", List.of(Map.of("functionDeclarations", toolDeclarations())));

                String rawResp = restClient.post()
                        .uri(URI.create(url))
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(objectMapper.writeValueAsString(reqBody))
                        .retrieve()
                        .body(String.class);

                JsonNode root = objectMapper.readTree(rawResp);
                JsonNode candidates = root.path("candidates");
                if (!candidates.isArray() || candidates.isEmpty()) {
                    return null;
                }
                JsonNode content = candidates.get(0).path("content");
                JsonNode parts = content.path("parts");
                if (!parts.isArray() || parts.isEmpty()) {
                    return null;
                }

                List<Map<String, Object>> functionResponses = new ArrayList<>();
                StringBuilder textReply = new StringBuilder();
                List<Map<String, Object>> modelParts = new ArrayList<>();

                for (JsonNode part : parts) {
                    if (part.has("functionCall")) {
                        calledAnyTool = true;
                        JsonNode fc = part.get("functionCall");
                        String toolName = fc.get("name").asText();
                        Map<String, Object> args = new LinkedHashMap<>();
                        if (fc.has("args")) {
                            fc.get("args").properties().forEach(e -> args.put(e.getKey(), e.getValue().asText()));
                        }
                        modelParts.add(Map.of("functionCall", Map.of("name", toolName, "args", args)));
                        Map<String, Object> toolResult = tools.executeTool(toolName, caller, orderId);
                        functionResponses.add(Map.of(
                                "functionResponse", Map.of(
                                        "name", toolName,
                                        "response", Map.of("result", toolResult))));
                    } else if (part.has("text")) {
                        String t = part.get("text").asText();
                        textReply.append(t);
                        modelParts.add(Map.of("text", t));
                    }
                }

                if (!functionResponses.isEmpty()) {
                    contents.add(Map.of("role", "model", "parts", modelParts));
                    contents.add(Map.of("role", "user", "parts", functionResponses));
                    continue;
                }

                if (!calledAnyTool) {
                    return null;
                }

                String answer = textReply.toString().trim();
                if (answer.isEmpty() || contradictsDatabaseStatus(answer, dbStatus)) {
                    return null;
                }
                return answer;
            }
            return null;
        } catch (Exception e) {
            log.warn("Gemini call failed, using fallback: {}", e.getMessage());
            return null;
        }
    }

    static boolean contradictsDatabaseStatus(String answer, OrderStatus dbStatus) {
        String upper = answer.toUpperCase(Locale.ROOT);
        for (OrderStatus s : OrderStatus.values()) {
            if (s != dbStatus && upper.contains(s.name())) {
                return true;
            }
        }
        return false;
    }

    private static List<Map<String, Object>> toolDeclarations() {
        Map<String, Object> orderIdSchema = Map.of(
                "type", "OBJECT",
                "properties", Map.of("order_id", Map.of("type", "STRING", "description", "Order UUID")),
                "required", List.of("order_id"));
        return List.of(
                Map.of("name", "get_order", "description", "Get current order status and details", "parameters", orderIdSchema),
                Map.of("name", "get_order_timeline", "description", "Get order status history events", "parameters", orderIdSchema),
                Map.of("name", "get_rider_eta", "description", "Get rider ETA in minutes or null", "parameters", orderIdSchema),
                Map.of("name", "get_delay_reason", "description", "Get deterministic delay reason code", "parameters", orderIdSchema));
    }
}

