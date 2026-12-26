package com.tomatolive.payments;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomatolive.shared.ApiException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

@Service
public class PaymentWebhookService {

    private static final long MAX_TIMESTAMP_DRIFT_SECONDS = 300L;

    private final JdbcClient jdbc;
    private final TransactionTemplate txTemplate;
    private final ObjectMapper objectMapper;
    private final byte[] secretBytes;

    public PaymentWebhookService(
            JdbcClient jdbc,
            PlatformTransactionManager txManager,
            ObjectMapper objectMapper,
            @Value("${webhook.secret}") String secret) {
        this.jdbc = jdbc;
        this.txTemplate = new TransactionTemplate(txManager);
        this.objectMapper = objectMapper;
        this.secretBytes = secret.getBytes(StandardCharsets.UTF_8);
    }

    public record WebhookData(
            @JsonProperty("order_id") UUID orderId,
            BigDecimal amount) {}

    public record WebhookPayload(
            String id,
            String type,
            WebhookData data) {}

    public Map<String, Object> handleWebhook(String signatureHeader, byte[] rawBody) {
        long timestamp = verifySignatureAndParseTimestamp(signatureHeader, rawBody);

        long now = Instant.now().getEpochSecond();
        if (Math.abs(now - timestamp) > MAX_TIMESTAMP_DRIFT_SECONDS) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "STALE_TIMESTAMP",
                    "Webhook timestamp is outside the 300-second window");
        }

        WebhookPayload payload;
        try {
            payload = objectMapper.readValue(rawBody, WebhookPayload.class);
        } catch (Exception e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_BODY", "Invalid webhook JSON");
        }

        if (payload == null || payload.id() == null || payload.id().isBlank() || payload.type() == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_BODY", "Missing id or type");
        }

        if (!"payment.succeeded".equals(payload.type())) {
            return Map.of("ignored", true);
        }

        if (payload.data() == null || payload.data().orderId() == null || payload.data().amount() == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_BODY", "Missing data.order_id or data.amount");
        }

        return txTemplate.execute(status -> {
            BigDecimal orderTotal = jdbc.sql("SELECT total FROM orders WHERE id = :id FOR UPDATE")
                    .param("id", payload.data().orderId())
                    .query(BigDecimal.class)
                    .optional()
                    .orElseThrow(() -> new ApiException(
                            HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));

            if (payload.data().amount().compareTo(orderTotal) != 0) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "AMOUNT_MISMATCH",
                        "Payment amount does not match order total");
            }

            int inserted = jdbc.sql("""
                    INSERT INTO payment_events (id, order_id, amount)
                    VALUES (:id, :orderId, :amount)
                    ON CONFLICT (id) DO NOTHING
                    """)
                    .param("id", payload.id())
                    .param("orderId", payload.data().orderId())
                    .param("amount", payload.data().amount())
                    .update();

            if (inserted == 0) {
                return Map.of("duplicate", true);
            }

            jdbc.sql("""
                    UPDATE orders
                    SET payment_status = 'PAID', updated_at = now()
                    WHERE id = :id
                    """)
                    .param("id", payload.data().orderId())
                    .update();

            return Map.of("ok", true);
        });
    }

    private long verifySignatureAndParseTimestamp(String header, byte[] rawBody) {
        if (header == null || header.isBlank() || rawBody == null) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE", "Missing X-Signature");
        }

        String tVal = null;
        String v1Val = null;
        for (String part : header.split(",")) {
            String trimmed = part.trim();
            if (trimmed.startsWith("t=")) {
                tVal = trimmed.substring(2);
            } else if (trimmed.startsWith("v1=")) {
                v1Val = trimmed.substring(3);
            }
        }

        if (tVal == null || v1Val == null || tVal.isBlank() || v1Val.isBlank()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE", "Malformed X-Signature");
        }

        long timestamp;
        byte[] providedSig;
        try {
            timestamp = Long.parseLong(tVal);
            providedSig = HexFormat.of().parseHex(v1Val);
        } catch (IllegalArgumentException e) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE", "Malformed X-Signature");
        }

        byte[] expectedSig = hmacSha256(secretBytes, (tVal + ".").getBytes(StandardCharsets.UTF_8), rawBody);
        if (!MessageDigest.isEqual(expectedSig, providedSig)) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_SIGNATURE", "Invalid webhook signature");
        }
        return timestamp;
    }

    public static byte[] hmacSha256(byte[] secret, byte[] prefix, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            mac.update(prefix);
            return mac.doFinal(body);
        } catch (Exception e) {
            throw new IllegalStateException("HMAC computation failed", e);
        }
    }
}

