package dev.tapri.dispatch;

import dev.tapri.dispatch.dispatch.DispatchService;
import dev.tapri.dispatch.riders.LocationStore;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "tapri.workers=false",
                "tapri.enable-eval=true",
                "tapri.rate-limit.enabled=true",
                "tapri.rate-limit.default-limit=5",
                "tapri.rate-limit.window-seconds=60"
        })
class BonusFeaturesTest {
    @LocalServerPort int port;
    @Autowired ObjectMapper om;
    @Autowired JdbcTemplate jdbc;
    @Autowired DispatchService dispatch;
    @Autowired LocationStore locations;

    private final HttpClient http = HttpClient.newHttpClient();

    record Resp(int status, JsonNode body, String correlationId, String retryAfter) {}

    Resp call(String method, String path, String token, Object body, String... headers) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                    .header("Content-Type", "application/json");
            if (token != null) b.header("Authorization", "Bearer " + token);
            for (int i = 0; i < headers.length; i += 2) b.header(headers[i], headers[i + 1]);
            b.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(om.writeValueAsString(body)));
            HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            return new Resp(
                    r.statusCode(),
                    r.body().isBlank() ? null : om.readTree(r.body()),
                    r.headers().firstValue("X-Correlation-Id").orElse(null),
                    r.headers().firstValue("Retry-After").orElse(null));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    void healthAndCorrelationIdWork() {
        Resp r = call("GET", "/health", null, null);
        assertEquals(200, r.status());
        assertTrue(r.body().get("ok").asBoolean());
        assertEquals("up", r.body().get("db").asString());
        assertEquals("up", r.body().get("redis").asString());
        assertNotNull(r.correlationId());
    }

    @Test
    void rateLimiterShedsExcessTrafficWith429AndRetryAfter() {
        JsonNode a = call("POST", "/api/eval/actors", null,
                Map.of("riders", 0, "restaurants", 0, "customers", 1,
                        "near", Map.of("lat", 12.9, "lng", 77.5))).body();
        String tok = a.get("customers").get(0).get("token").asString();

        // Limit is 5 per window for this test context
        for (int i = 0; i < 5; i++) {
            Resp ok = call("GET", "/api/orders/" + UUID.randomUUID(), tok, null);
            assertEquals(404, ok.status());
        }
        Resp limited = call("GET", "/api/orders/" + UUID.randomUUID(), tok, null);
        assertEquals(429, limited.status());
        assertEquals("RATE_LIMITED", limited.body().get("error").get("code").asString());
        assertNotNull(limited.retryAfter());
    }

    @Test
    void routeBatchingPrefersRiderWithColocatedOrder() {
        // Isolated patch of map
        double baseLat = 15.0 + Math.random() * 5;
        double baseLng = 74.0 + Math.random() * 5;
        JsonNode a = call("POST", "/api/eval/actors", null,
                Map.of("riders", 2, "restaurants", 1, "customers", 1,
                        "near", Map.of("lat", baseLat, "lng", baseLng), "rider_capacity", 2)).body();

        UUID restId = UUID.fromString(a.get("restaurants").get(0).get("id").asString());
        String restTok = a.get("restaurants").get(0).get("token").asString();
        String custTok = a.get("customers").get(0).get("token").asString();
        UUID rider0 = UUID.fromString(a.get("riders").get(0).get("id").asString());
        String rider0Tok = a.get("riders").get(0).get("token").asString();
        UUID rider1 = UUID.fromString(a.get("riders").get(1).get("id").asString());

        // Put restaurant at base, rider1 closer (100m), rider0 slightly farther (400m)
        jdbc.update("UPDATE users SET lat=?, lng=? WHERE id=?", baseLat, baseLng, restId);
        locations.recordPing(rider1.toString(), baseLat + 0.001, baseLng, 20.0, 0.0);
        locations.recordPing(rider0.toString(), baseLat + 0.004, baseLng, 20.0, 0.0);

        // Order 1: assign to rider0 directly, drop 1km north
        UUID o1 = createReadyOrder(custTok, restId, restTok, baseLat + 0.009, baseLng);
        UUID offer1 = jdbc.queryForObject(
                "INSERT INTO offers (order_id, rider_id, expires_at) VALUES (?,?, now() + interval '30 seconds') RETURNING id",
                UUID.class, o1, rider0);
        assertEquals(200, call("POST", "/api/riders/" + rider0 + "/offers/" + offer1 + "/accept", rider0Tok, null).status());

        // Order 2: same restaurant, drop 200m from order 1's drop -> should batch onto rider0 even though rider1 is closer!
        UUID o2 = createReadyOrder(custTok, restId, restTok, baseLat + 0.010, baseLng);
        assertTrue(dispatch.dispatchOrder(o2));

        UUID offeredTo = jdbc.queryForObject("SELECT rider_id FROM offers WHERE order_id=? AND status='OFFERED'", UUID.class, o2);
        assertEquals(rider0, offeredTo, "expected route batching to pick rider0 over closer idle rider1");

        String meta = jdbc.queryForObject(
                "SELECT meta::text FROM order_events WHERE order_id=? AND type='offered' ORDER BY at DESC LIMIT 1",
                String.class, o2);
        assertTrue(meta.contains("\"batched\": true") || meta.contains("\"batched\":true"), "expected batched=true in meta: " + meta);
    }

    private UUID createReadyOrder(String custTok, UUID restId, String restTok, double dropLat, double dropLng) {
        Resp c = call("POST", "/api/orders", custTok,
                Map.of("restaurant_id", restId.toString(),
                        "items", List.of(Map.of("name", "vada", "price", 60)),
                        "drop", Map.of("lat", dropLat, "lng", dropLng)),
                "Idempotency-Key", UUID.randomUUID().toString());
        assertEquals(201, c.status());
        UUID id = UUID.fromString(c.body().get("id").asString());
        jdbc.update("UPDATE orders SET payment_status='PAID' WHERE id=?", id);
        jdbc.update("UPDATE orders SET status='READY', updated_at=now() WHERE id=?", id);
        return id;
    }
}
