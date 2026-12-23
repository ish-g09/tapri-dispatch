package dev.tapri.dispatch;

import dev.tapri.dispatch.dispatch.DispatchService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Needs Postgres + Redis (docker compose up -d). Background workers are off so each test drives
 * dispatch explicitly. Every scenario gets its own patch of map so riders from other scenarios
 * are never "nearby".
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {"tapri.workers=false", "tapri.enable-eval=true"})
class DispatchRaceTest {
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

    JsonNode actors(int riders, int capacity) {
        Map<String, Object> near = Map.of("lat", 10 + Math.random() * 20, "lng", 70 + Math.random() * 20);
        Resp r = call("POST", "/api/eval/actors", null,
                Map.of("riders", riders, "restaurants", 1, "customers", 1, "near", near, "rider_capacity", capacity));
        assertEquals(200, r.status());
        return r.body();
    }

    /** A paid, accepted, READY order (without going through the queue). */
    UUID readyOrder(JsonNode a) {
        Resp c = call("POST", "/api/orders", a.get("customers").get(0).get("token").asString(),
                Map.of("restaurant_id", a.get("restaurants").get(0).get("id").asString(), "items", List.of(Map.of("name", "dosa", "price", 120))),
                "Idempotency-Key", UUID.randomUUID().toString());
        assertEquals(201, c.status());
        UUID id = UUID.fromString(c.body().get("id").asString());
        jdbc.update("UPDATE orders SET payment_status='PAID' WHERE id=?", id);
        for (String s : List.of("ACCEPTED", "READY")) {
            assertEquals(200, call("POST", "/api/orders/" + id + "/status", a.get("restaurants").get(0).get("token").asString(),
                    Map.of("status", s)).status());
        }
        return id;
    }

    Resp accept(JsonNode a, int rider, Object offerId) {
        JsonNode r = a.get("riders").get(rider);
        return call("POST", "/api/riders/" + r.get("id").asString() + "/offers/" + offerId + "/accept", r.get("token").asString(), null);
    }

    @Test
    void twentyParallelDispatchesLeaveOneLiveOffer() {
        JsonNode a = actors(5, 2);
        UUID id = readyOrder(a);
        IntStream.range(0, 20).mapToObj(i -> CompletableFuture.runAsync(() -> dispatch.dispatchOrder(id))).toList()
                .forEach(CompletableFuture::join);
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM offers WHERE order_id=? AND status='OFFERED'", Integer.class, id));
    }

    @Test
    void databaseRefusesSecondLiveOffer() {
        JsonNode a = actors(2, 2);
        UUID id = readyOrder(a);
        dispatch.dispatchOrder(id);
        UUID other = UUID.fromString(a.get("riders").get(1).get("id").asString());
        assertThrows(DuplicateKeyException.class, () ->
                jdbc.update("INSERT INTO offers (order_id, rider_id, expires_at) VALUES (?,?, now() + interval '30 seconds')", id, other));
    }

    @Test
    void capacityTwoRiderWinsAtMostTwoOfFiveSimultaneousAccepts() {
        JsonNode a = actors(1, 2);
        UUID rider = UUID.fromString(a.get("riders").get(0).get("id").asString());
        List<UUID> offers = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            UUID order = readyOrder(a);
            // skip dispatch's own capacity check so accept's guarantee is tested on its own
            offers.add(jdbc.queryForObject("INSERT INTO offers (order_id, rider_id, expires_at) VALUES (?,?, now() + interval '30 seconds') RETURNING id",
                    UUID.class, order, rider));
        }
        List<Resp> res = offers.stream().map(o -> CompletableFuture.supplyAsync(() -> accept(a, 0, o))).toList()
                .stream().map(CompletableFuture::join).toList();
        assertEquals(2, res.stream().filter(r -> r.status() == 200).count());
        assertTrue(res.stream().filter(r -> r.status() == 409)
                .allMatch(r -> r.body().get("error").get("code").asString().equals("RIDER_AT_CAPACITY")));
        assertEquals(2, jdbc.queryForObject("SELECT load FROM riders WHERE id=?", Integer.class, rider));
    }

    @Test
    void acceptingAfterTheWindowIs409AndAssignsNothing() {
        JsonNode a = actors(1, 2);
        UUID id = readyOrder(a);
        dispatch.dispatchOrder(id);
        UUID offer = jdbc.queryForObject("SELECT id FROM offers WHERE order_id=?", UUID.class, id);
        jdbc.update("UPDATE offers SET expires_at = now() - interval '1 second' WHERE id=?", offer);
        Resp r = accept(a, 0, offer);
        assertEquals(409, r.status());
        assertEquals("OFFER_EXPIRED", r.body().get("error").get("code").asString());
        assertNull(jdbc.queryForObject("SELECT rider_id FROM orders WHERE id=?", UUID.class, id));
    }

    @Test
    void ignoredOfferExpiresAndMovesToTheNextRider() {
        JsonNode a = actors(2, 2);
        UUID id = readyOrder(a);
        dispatch.dispatchOrder(id);
        Map<String, Object> first = jdbc.queryForMap("SELECT id, rider_id FROM offers WHERE order_id=?", id);
        jdbc.update("UPDATE offers SET expires_at = now() - interval '1 second' WHERE id=?", first.get("id"));
        assertTrue(dispatch.expireOffers() >= 1);
        assertEquals("EXPIRED", jdbc.queryForObject("SELECT status FROM offers WHERE id=?", String.class, first.get("id")));
        // the rider who ghosted is cooling off, so the order goes to the other one
        assertTrue(dispatch.dispatchOrder(id));
        UUID second = jdbc.queryForObject("SELECT rider_id FROM offers WHERE order_id=? AND status='OFFERED'", UUID.class, id);
        assertNotEquals(first.get("rider_id"), second);
    }

    @Test
    void retryingAnAcceptIsSafe() {
        JsonNode a = actors(1, 2);
        UUID id = readyOrder(a);
        dispatch.dispatchOrder(id);
        UUID offer = jdbc.queryForObject("SELECT id FROM offers WHERE order_id=?", UUID.class, id);
        assertEquals(200, accept(a, 0, offer).status());
        assertEquals(200, accept(a, 0, offer).status());
        assertEquals(1, jdbc.queryForObject("SELECT load FROM riders WHERE id=?", Integer.class,
                UUID.fromString(a.get("riders").get(0).get("id").asString())));
    }

    @Test
    void tenRidersTwentyFiveOrdersAllParallelNoDoubleAssignmentNoOverload() {
        JsonNode a = actors(10, 2);
        List<UUID> ids = IntStream.range(0, 25).mapToObj(i -> readyOrder(a)).toList();
        ids.stream().flatMap(id -> Collections.nCopies(3, id).stream())
                .map(id -> CompletableFuture.runAsync(() -> dispatch.dispatchOrder(id))).toList().forEach(CompletableFuture::join);

        Map<String, Integer> idx = new HashMap<>();
        for (int i = 0; i < 10; i++) idx.put(a.get("riders").get(i).get("id").asString(), i);
        List<Map<String, Object>> offers = jdbc.queryForList(
                "SELECT id, rider_id FROM offers WHERE order_id = ANY(?::uuid[]) AND status='OFFERED'",
                (Object) ids.stream().map(UUID::toString).toArray(String[]::new));
        assertTrue(offers.size() <= 20, "dispatch handed out more live offers than riders can carry: " + offers.size());
        List<Resp> res = offers.stream().map(o -> CompletableFuture.supplyAsync(
                () -> accept(a, idx.get(o.get("rider_id").toString()), o.get("id")))).toList().stream().map(CompletableFuture::join).toList();
        assertTrue(res.stream().allMatch(r -> r.status() == 200));

        for (Map<String, Object> r : jdbc.queryForList("SELECT load, capacity FROM riders WHERE id = ANY(?::uuid[])",
                (Object) idx.keySet().toArray(String[]::new))) {
            assertTrue((Integer) r.get("load") <= (Integer) r.get("capacity"));
        }
        int assigned = jdbc.queryForObject("SELECT count(*) FROM orders WHERE id = ANY(?::uuid[]) AND rider_id IS NOT NULL",
                Integer.class, (Object) ids.stream().map(UUID::toString).toArray(String[]::new));
        assertEquals(20, assigned); // 10 riders x capacity 2
    }
}
