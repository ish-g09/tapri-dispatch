package dev.tapri.dispatch;

import dev.tapri.dispatch.dispatch.DispatchService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {"tapri.workers=false", "tapri.enable-eval=true"})
class TrackingSseTest {
    @LocalServerPort int port;
    @Autowired ObjectMapper om;
    @Autowired JdbcTemplate jdbc;
    @Autowired DispatchService dispatch;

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
    void customerGetsSnapshotLiveLocationAndDecreasingEta() throws Exception {
        Map<String, Object> near = Map.of("lat", 12.9716, "lng", 77.5946);
        JsonNode a = call("POST", "/api/eval/actors", null,
                Map.of("riders", 1, "restaurants", 1, "customers", 2, "near", near, "rider_capacity", 2)).body();
        String cust0Tok = a.get("customers").get(0).get("token").asString();
        String cust1Tok = a.get("customers").get(1).get("token").asString();
        String restId = a.get("restaurants").get(0).get("id").asString();
        String restTok = a.get("restaurants").get(0).get("token").asString();
        String riderId = a.get("riders").get(0).get("id").asString();
        String riderTok = a.get("riders").get(0).get("token").asString();

        // Create order with fixed drop point ~3km north of near
        Resp created = call("POST", "/api/orders", cust0Tok,
                Map.of("restaurant_id", restId, "items", List.of(Map.of("name", "chai", "price", 50)),
                        "drop", Map.of("lat", 13.0000, "lng", 77.5946)),
                "Idempotency-Key", UUID.randomUUID().toString());
        UUID orderId = UUID.fromString(created.body().get("id").asString());

        // Another customer cannot track this order
        Resp forbidden = call("GET", "/api/orders/" + orderId + "/track", cust1Tok, null);
        assertEquals(403, forbidden.status());

        // Mark paid -> ACCEPTED -> READY -> assign rider -> PICKED_UP
        jdbc.update("UPDATE orders SET payment_status='PAID' WHERE id=?", orderId);
        call("POST", "/api/orders/" + orderId + "/status", restTok, Map.of("status", "ACCEPTED"));
        call("POST", "/api/orders/" + orderId + "/status", restTok, Map.of("status", "READY"));
        assertTrue(dispatch.dispatchOrder(orderId));
        UUID offerId = jdbc.queryForObject("SELECT id FROM offers WHERE order_id=? AND status='OFFERED'", UUID.class, orderId);
        assertEquals(200, call("POST", "/api/riders/" + riderId + "/offers/" + offerId + "/accept", riderTok, null).status());

        // Open SSE stream
        HttpRequest sseReq = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/orders/" + orderId + "/track"))
                .header("Authorization", "Bearer " + cust0Tok)
                .header("Accept", "text/event-stream")
                .GET().build();
        HttpResponse<InputStream> streamResp = http.send(sseReq, HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, streamResp.statusCode());

        BlockingQueue<Map.Entry<String, JsonNode>> events = new LinkedBlockingQueue<>();
        ExecutorService exec = Executors.newSingleThreadExecutor();
        Future<?> reader = exec.submit(() -> {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(streamResp.body(), StandardCharsets.UTF_8))) {
                String evName = null;
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.startsWith("event:")) evName = line.substring(6).trim();
                    else if (line.startsWith("data:") && evName != null) {
                        events.offer(Map.entry(evName, om.readTree(line.substring(5).trim())));
                        evName = null;
                    }
                }
            } catch (Exception ignored) {}
        });

        try {
            // 1. Immediate snapshot
            var snap = events.poll(5, TimeUnit.SECONDS);
            assertNotNull(snap, "expected snapshot event");
            assertEquals("snapshot", snap.getKey());
            assertEquals("READY", snap.getValue().get("status").asString());
            assertTrue(snap.getValue().get("eta_seconds").asInt() > 0);

            // 2. Status transition to PICKED_UP arrives over SSE
            assertEquals(200, call("POST", "/api/orders/" + orderId + "/status", riderTok, Map.of("status", "PICKED_UP")).status());
            JsonNode statusEv = waitForEvent(events, "status", 5);
            assertNotNull(statusEv, "expected status event");
            assertEquals("PICKED_UP", statusEv.get("status").asString());

            // 3. Rider pings far from drop, then much closer; ETA should drop
            call("POST", "/api/riders/" + riderId + "/location", riderTok,
                    Map.of("lat", 12.9716, "lng", 77.5946, "speed", 20.0));
            JsonNode loc1 = waitForEvent(events, "rider_location", 5);
            assertNotNull(loc1, "expected first rider_location event");
            int etaFar = loc1.get("eta_seconds").asInt();

            call("POST", "/api/riders/" + riderId + "/location", riderTok,
                    Map.of("lat", 12.9950, "lng", 77.5946, "speed", 20.0));
            JsonNode loc2 = waitForEvent(events, "rider_location", 5);
            assertNotNull(loc2, "expected second rider_location event");
            int etaClose = loc2.get("eta_seconds").asInt();
            assertTrue(etaClose < etaFar, "expected ETA to decrease as rider nears drop: " + etaClose + " vs " + etaFar);
        } finally {
            streamResp.body().close();
            reader.cancel(true);
            exec.shutdownNow();
        }
    }

    private JsonNode waitForEvent(BlockingQueue<Map.Entry<String, JsonNode>> q, String name, int timeoutSec) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutSec * 1000L;
        while (System.currentTimeMillis() < deadline) {
            var ev = q.poll(deadline - System.currentTimeMillis(), TimeUnit.MILLISECONDS);
            if (ev == null) return null;
            if (name.equals(ev.getKey())) return ev.getValue();
        }
        return null;
    }
}
