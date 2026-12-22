package dev.tapri.dispatch.payments;

import dev.tapri.dispatch.common.AppException;
import dev.tapri.dispatch.common.Auth;
import dev.tapri.dispatch.common.Db;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

@Service
public class PaymentService {
    private static final long MAX_SKEW_SECONDS = 300;

    private final Db db;
    private final TransactionTemplate tx;
    private final ObjectMapper om;
    private final String secret;

    public PaymentService(Db db, TransactionTemplate tx, ObjectMapper om,
                          @Value("${tapri.webhook-secret}") String secret) {
        this.db = db;
        this.tx = tx;
        this.om = om;
        this.secret = secret;
    }

    public Map<String, Object> handleWebhook(String signatureHeader, String rawBody) {
        verifySignature(signatureHeader, rawBody);

        JsonNode root;
        try {
            root = om.readTree(rawBody);
        } catch (RuntimeException e) {
            throw new AppException(400, "VALIDATION_ERROR", "Malformed JSON body");
        }

        String eventId = text(root, "id");
        String type = text(root, "type");
        JsonNode data = root.get("data");
        if (eventId == null || type == null || data == null || !data.isObject()) {
            throw new AppException(400, "VALIDATION_ERROR", "Webhook requires id, type, and data");
        }
        if (!"payment.succeeded".equals(type)) {
            return Map.of("ok", true, "ignored", true);
        }

        UUID orderId;
        BigDecimal amount;
        try {
            orderId = UUID.fromString(text(data, "order_id"));
            JsonNode amtNode = data.get("amount");
            if (amtNode == null || !amtNode.isNumber()) throw new IllegalArgumentException();
            amount = amtNode.decimalValue();
        } catch (RuntimeException e) {
            throw new AppException(400, "VALIDATION_ERROR", "data.order_id (uuid) and data.amount (number) are required");
        }

        return tx.execute(st -> {
            // Unique primary key on payment_events.id makes replays a safe no-op.
            int inserted = db.run(
                    "INSERT INTO payment_events (id, order_id, amount) VALUES (?,?,?) ON CONFLICT (id) DO NOTHING",
                    eventId, orderId, amount);
            if (inserted == 0) {
                return Map.of("ok", true, "duplicate", true, "order_id", orderId);
            }

            Map<String, Object> order = db.one(
                    "SELECT id, total, payment_status FROM orders WHERE id=? FOR UPDATE", orderId);
            if (order == null) {
                throw new AppException(404, "ORDER_NOT_FOUND", "Unknown order");
            }

            BigDecimal expected = new BigDecimal(order.get("total").toString());
            if (expected.compareTo(amount) != 0) {
                throw new AppException(400, "AMOUNT_MISMATCH", "Payment amount does not match order total");
            }

            if (!"PAID".equals(order.get("payment_status"))) {
                db.run("UPDATE orders SET payment_status='PAID', updated_at=now() WHERE id=?", orderId);
                db.run("INSERT INTO order_events (order_id, type, meta) VALUES (?, 'payment_succeeded', ?::jsonb)",
                        orderId, om.writeValueAsString(Map.of("event_id", eventId, "amount", amount)));
            }
            return Map.of("ok", true, "duplicate", false, "order_id", orderId, "payment_status", "PAID");
        });
    }

    private void verifySignature(String header, String rawBody) {
        if (header == null || header.isBlank() || rawBody == null) {
            throw new AppException(401, "INVALID_SIGNATURE", "Missing X-Signature header");
        }
        String tStr = null;
        String v1 = null;
        for (String part : header.split(",")) {
            String[] kv = part.trim().split("=", 2);
            if (kv.length != 2) continue;
            if ("t".equals(kv[0].trim())) tStr = kv[1].trim();
            else if ("v1".equals(kv[0].trim())) v1 = kv[1].trim();
        }
        if (tStr == null || v1 == null) {
            throw new AppException(401, "INVALID_SIGNATURE", "Malformed X-Signature header");
        }
        long ts;
        try {
            ts = Long.parseLong(tStr);
        } catch (NumberFormatException e) {
            throw new AppException(401, "INVALID_SIGNATURE", "Invalid signature timestamp");
        }
        if (Math.abs(Instant.now().getEpochSecond() - ts) > MAX_SKEW_SECONDS) {
            throw new AppException(401, "SIGNATURE_EXPIRED", "Webhook timestamp outside allowed window");
        }
        String expected = Auth.hmacHex(secret, tStr + "." + rawBody);
        if (!MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                v1.toLowerCase().getBytes(StandardCharsets.UTF_8))) {
            throw new AppException(401, "INVALID_SIGNATURE", "Webhook signature mismatch");
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return (v != null && v.isString() && !v.asString().isBlank()) ? v.asString() : null;
    }
}
