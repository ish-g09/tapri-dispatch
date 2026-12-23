package dev.tapri.dispatch;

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

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"tapri.workers=false", "tapri.enable-eval=true", "tapri.gemini-api-key="})
class SupportTest {
    @LocalServerPort int port;
    @Autowired ObjectMapper om;
    @Autowired JdbcTemplate jdbc;

    private final HttpClient http = HttpClient.newHttpClient();

    record Resp(int status, JsonNode body) {}

    Resp call(String method, String path, String token, Object body, String... headers) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                    .header("Content-Type", "application/json");
            if (token != null) b.header("Authorization", "Bearer " + token);
            for (int i = 0; i < headers.length; i += 2) b.header(headers[i], headers[i + 1]);
            b.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(om.writeValueAsString(body)));
            HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            return new Resp(r.statusCode(), r.body().isBlank() ? null : om.readTree(r.body()));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    void groundedAnswersReflectRealStatusAndClassifyDelays() {
        JsonNode a = call("POST", "/api/eval/actors", null,
                Map.of("riders", 0, "restaurants", 1, "customers", 2,
                        "near", Map.of("lat", 12.97, "lng", 77.59))).body();
        String cust0 = a.get("customers").get(0).get("token").asString();
        String cust1 = a.get("customers").get(1).get("token").asString();
        String restId = a.get("restaurants").get(0).get("id").asString();
        String restTok = a.get("restaurants").get(0).get("token").asString();

        Resp created = call("POST", "/api/orders", cust0,
                Map.of("restaurant_id", restId, "items", List.of(Map.of("name", "poha", "price", 80))),
                "Idempotency-Key", UUID.randomUUID().toString());
        UUID orderId = UUID.fromString(created.body().get("id").asString());

        // Another customer cannot inspect this order
        assertEquals(403, call("POST", "/api/support/ask", cust1,
                Map.of("order_id", orderId.toString(), "question", "where is my order?")).status());

        // Unpaid PLACED order -> payment_delay
        Resp r1 = call("POST", "/api/support/ask", cust0,
                Map.of("order_id", orderId.toString(), "question", "why is it late?"));
        assertEquals(200, r1.status());
        assertEquals("PLACED", r1.body().get("status").asString());
        assertEquals("payment_delay", r1.body().get("delay_reason").asString());
        assertTrue(r1.body().get("answer").asString().contains("PLACED"));
        assertTrue(r1.body().get("sources").size() >= 3);

        // Paid + ACCEPTED + backdated 20 min -> restaurant_slow
        jdbc.update("UPDATE orders SET payment_status='PAID' WHERE id=?", orderId);
        call("POST", "/api/orders/" + orderId + "/status", restTok, Map.of("status", "ACCEPTED"));
        jdbc.update("UPDATE orders SET updated_at = now() - interval '20 minutes' WHERE id=?", orderId);

        Resp r2 = call("POST", "/api/support/ask", cust0,
                Map.of("order_id", orderId.toString(), "question", "why is it late?"));
        assertEquals(200, r2.status());
        assertEquals("ACCEPTED", r2.body().get("status").asString());
        assertEquals("restaurant_slow", r2.body().get("delay_reason").asString());
        assertEquals("restaurant_slow",
                jdbc.queryForObject("SELECT delay_reason FROM orders WHERE id=?", String.class, orderId));

        // READY with no rider -> no_rider_available
        call("POST", "/api/orders/" + orderId + "/status", restTok, Map.of("status", "READY"));
        Resp r3 = call("POST", "/api/support/ask", cust0,
                Map.of("order_id", orderId.toString(), "question", "where is my order?"));
        assertEquals(200, r3.status());
        assertEquals("READY", r3.body().get("status").asString());
        assertEquals("no_rider_available", r3.body().get("delay_reason").asString());
    }
}
