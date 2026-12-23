package dev.tapri.dispatch;

import dev.tapri.dispatch.common.Auth;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {"tapri.workers=false", "tapri.enable-eval=true"})
class PaymentWebhookTest {
    @LocalServerPort int port;
    @Autowired ObjectMapper om;
    @Autowired JdbcTemplate jdbc;
    @Value("${tapri.webhook-secret}") String secret;

    private final HttpClient http = HttpClient.newHttpClient();

    record Resp(int status, JsonNode body) {}

    Resp call(String method, String path, String token, String rawBody, String... headers) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                    .header("Content-Type", "application/json");
            if (token != null) b.header("Authorization", "Bearer " + token);
            for (int i = 0; i < headers.length; i += 2) b.header(headers[i], headers[i + 1]);
            b.method(method, rawBody == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(rawBody));
            HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            return new Resp(r.statusCode(), r.body().isBlank() ? null : om.readTree(r.body()));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private String sign(String secretKey, long ts, String rawBody) {
        return "t=" + ts + ",v1=" + Auth.hmacHex(secretKey, ts + "." + rawBody);
    }

    private record Setup(UUID orderId, String restaurantToken) {}

    private Setup createOrder(int price) {
        String actorsReq = om.writeValueAsString(Map.of(
                "riders", 0, "restaurants", 1, "customers", 1,
                "near", Map.of("lat", 12.97, "lng", 77.59)));
        JsonNode a = call("POST", "/api/eval/actors", null, actorsReq).body();
        String orderReq = om.writeValueAsString(Map.of(
                "restaurant_id", a.get("restaurants").get(0).get("id").asString(),
                "items", List.of(Map.of("name", "idli", "price", price))));
        Resp created = call("POST", "/api/orders", a.get("customers").get(0).get("token").asString(),
                orderReq, "Idempotency-Key", UUID.randomUUID().toString());
        assertEquals(201, created.status());
        return new Setup(UUID.fromString(created.body().get("id").asString()),
                a.get("restaurants").get(0).get("token").asString());
    }

    @Test
    void validWebhookMarksOrderPaidAndUnlocksAccept() {
        Setup s = createOrder(150);

        // Before payment, restaurant cannot accept
        Resp early = call("POST", "/api/orders/" + s.orderId() + "/status", s.restaurantToken(),
                om.writeValueAsString(Map.of("status", "ACCEPTED")));
        assertEquals(409, early.status());
        assertEquals("PAYMENT_PENDING", early.body().get("error").get("code").asString());

        String payload = om.writeValueAsString(Map.of(
                "id", "evt_" + UUID.randomUUID(),
                "type", "payment.succeeded",
                "data", Map.of("order_id", s.orderId().toString(), "amount", 150)));
        Resp wh = call("POST", "/api/payments/webhook", null, payload,
                "X-Signature", sign(secret, Instant.now().getEpochSecond(), payload));
        assertEquals(200, wh.status());
        assertEquals("PAID", wh.body().get("payment_status").asString());
        assertFalse(wh.body().get("duplicate").asBoolean());

        // Now restaurant can accept
        Resp accepted = call("POST", "/api/orders/" + s.orderId() + "/status", s.restaurantToken(),
                om.writeValueAsString(Map.of("status", "ACCEPTED")));
        assertEquals(200, accepted.status());
        assertEquals("ACCEPTED", accepted.body().get("status").asString());
    }

    @Test
    void replayedWebhookIsNoOp() {
        Setup s = createOrder(200);
        String payload = om.writeValueAsString(Map.of(
                "id", "evt_" + UUID.randomUUID(),
                "type", "payment.succeeded",
                "data", Map.of("order_id", s.orderId().toString(), "amount", 200)));
        String sig = sign(secret, Instant.now().getEpochSecond(), payload);

        assertEquals(200, call("POST", "/api/payments/webhook", null, payload, "X-Signature", sig).status());
        Resp replay = call("POST", "/api/payments/webhook", null, payload, "X-Signature", sig);
        assertEquals(200, replay.status());
        assertTrue(replay.body().get("duplicate").asBoolean());

        Integer events = jdbc.queryForObject(
                "SELECT count(*) FROM order_events WHERE order_id=? AND type='payment_succeeded'",
                Integer.class, s.orderId());
        assertEquals(1, events);
    }

    @Test
    void forgedAndExpiredSignaturesAreRejected() {
        Setup s = createOrder(100);
        String payload = om.writeValueAsString(Map.of(
                "id", "evt_" + UUID.randomUUID(),
                "type", "payment.succeeded",
                "data", Map.of("order_id", s.orderId().toString(), "amount", 100)));

        // Missing header
        assertEquals(401, call("POST", "/api/payments/webhook", null, payload).status());

        // Wrong secret
        Resp forged = call("POST", "/api/payments/webhook", null, payload,
                "X-Signature", sign("wrong_secret", Instant.now().getEpochSecond(), payload));
        assertEquals(401, forged.status());
        assertEquals("INVALID_SIGNATURE", forged.body().get("error").get("code").asString());

        // Stale timestamp (>300s old)
        Resp stale = call("POST", "/api/payments/webhook", null, payload,
                "X-Signature", sign(secret, Instant.now().getEpochSecond() - 600, payload));
        assertEquals(401, stale.status());
        assertEquals("SIGNATURE_EXPIRED", stale.body().get("error").get("code").asString());

        // Order must still be PENDING
        assertEquals("PENDING", jdbc.queryForObject("SELECT payment_status FROM orders WHERE id=?", String.class, s.orderId()));
    }

    @Test
    void wrongAmountIsRejectedAndRolledBack() {
        Setup s = createOrder(250);
        String eventId = "evt_" + UUID.randomUUID();
        String payload = om.writeValueAsString(Map.of(
                "id", eventId,
                "type", "payment.succeeded",
                "data", Map.of("order_id", s.orderId().toString(), "amount", 99)));
        Resp bad = call("POST", "/api/payments/webhook", null, payload,
                "X-Signature", sign(secret, Instant.now().getEpochSecond(), payload));
        assertEquals(400, bad.status());
        assertEquals("AMOUNT_MISMATCH", bad.body().get("error").get("code").asString());
        assertEquals("PENDING", jdbc.queryForObject("SELECT payment_status FROM orders WHERE id=?", String.class, s.orderId()));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM payment_events WHERE id=?", Integer.class, eventId));
    }
}
