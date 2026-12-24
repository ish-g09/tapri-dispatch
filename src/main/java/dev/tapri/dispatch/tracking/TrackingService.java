package dev.tapri.dispatch.tracking;

import dev.tapri.dispatch.common.AppException;
import dev.tapri.dispatch.common.Auth;
import dev.tapri.dispatch.common.Db;
import dev.tapri.dispatch.riders.LocationStore;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.PatternTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

@Service
public class TrackingService implements MessageListener {
    private static final Logger log = LoggerFactory.getLogger(TrackingService.class);
    static final String CHANNEL_PREFIX = "track:order:";
    private static final java.time.Duration META_TTL = java.time.Duration.ofHours(6);

    private final Db db;
    private final LocationStore locations;
    private final StringRedisTemplate redis;
    private final ObjectMapper om;
    private final Map<UUID, CopyOnWriteArrayList<SseEmitter>> streams = new ConcurrentHashMap<>();

    public TrackingService(Db db, LocationStore locations, StringRedisTemplate redis, ObjectMapper om) {
        this.db = db;
        this.locations = locations;
        this.redis = redis;
        this.om = om;
    }

    public Map<String, Object> buildSnapshot(UUID orderId) {
        Map<String, Object> row = db.one("""
                SELECT o.id, o.status, o.rider_id, o.customer_id, o.drop_lat, o.drop_lng,
                       u.lat AS rest_lat, u.lng AS rest_lng,
                       COALESCE(r.avg_prep_seconds, 600) AS avg_prep_seconds
                  FROM orders o
                  JOIN users u ON u.id = o.restaurant_id
                  LEFT JOIN restaurants r ON r.id = o.restaurant_id
                 WHERE o.id = ?""", orderId);
        return row == null ? null : snapshotFromRow(orderId, row);
    }

    private Map<String, Object> snapshotFromRow(UUID orderId, Map<String, Object> row) {

        UUID riderId = (UUID) row.get("rider_id");
        LocationStore.Last loc = riderId == null ? null : locations.last(riderId.toString());
        int etaSec = EtaCalculator.estimateSeconds(
                (String) row.get("status"),
                (Double) row.get("rest_lat"), (Double) row.get("rest_lng"),
                (Double) row.get("drop_lat"), (Double) row.get("drop_lng"),
                loc,
                ((Number) row.get("avg_prep_seconds")).intValue());

        Map<String, Object> snap = new LinkedHashMap<>();
        snap.put("order_id", orderId);
        snap.put("status", row.get("status"));
        snap.put("rider_id", riderId);
        if (loc != null) {
            Map<String, Object> pos = new LinkedHashMap<>();
            pos.put("lat", loc.lat());
            pos.put("lng", loc.lng());
            pos.put("ts", loc.ts());
            pos.put("stale", EtaCalculator.isStale(loc));
            if (loc.speed() != null) pos.put("speed", loc.speed());
            if (loc.heading() != null) pos.put("heading", loc.heading());
            snap.put("rider_location", pos);
        } else {
            snap.put("rider_location", null);
        }
        snap.put("eta_seconds", etaSec);
        snap.put("eta_minutes", Math.round(etaSec / 6.0) / 10.0);
        return snap;
    }

    public SseEmitter subscribe(UUID orderId, Auth.User user) {
        Map<String, Object> o = db.one("SELECT customer_id, status FROM orders WHERE id=?", orderId);
        if (o == null) throw new AppException(404, "ORDER_NOT_FOUND", "No such order");
        if (!"admin".equals(user.role()) && !user.id().equals(o.get("customer_id"))) {
            throw new AppException(403, "FORBIDDEN", "Not your order");
        }

        SseEmitter emitter = new SseEmitter(0L); // no server timeout; heartbeat keeps connection alive
        CopyOnWriteArrayList<SseEmitter> list = streams.computeIfAbsent(orderId, k -> new CopyOnWriteArrayList<>());
        list.add(emitter);
        Runnable cleanup = () -> {
            list.remove(emitter);
            if (list.isEmpty()) streams.remove(orderId, list);
        };
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(e -> cleanup.run());

        Map<String, Object> snap = buildSnapshot(orderId);
        if (snap != null) {
            try {
                emitter.send(SseEmitter.event().name("snapshot").data(om.writeValueAsString(snap)));
                if ("DELIVERED".equals(snap.get("status")) || "CANCELLED".equals(snap.get("status"))) {
                    emitter.complete();
                }
            } catch (IOException e) {
                cleanup.run();
            }
        }
        return emitter;
    }

    /** Called after order status change or rider assignment. Updates Redis tracking cache & fans out via pub/sub. */
    public void publishStatus(UUID orderId) {
        try {
            Map<String, Object> row = db.one("""
                    SELECT o.id, o.status, o.rider_id, o.drop_lat, o.drop_lng,
                           u.lat AS rest_lat, u.lng AS rest_lng,
                           COALESCE(r.avg_prep_seconds, 600) AS avg_prep_seconds
                      FROM orders o
                      JOIN users u ON u.id = o.restaurant_id
                      LEFT JOIN restaurants r ON r.id = o.restaurant_id
                     WHERE o.id = ?""", orderId);
            if (row == null) return;

            String status = (String) row.get("status");
            UUID riderId = (UUID) row.get("rider_id");
            String metaKey = "order:" + orderId + ":meta";
            if (riderId != null) {
                String riderOrdersKey = "rider:" + riderId + ":orders";
                if ("READY".equals(status) || "PICKED_UP".equals(status)) {
                    redis.opsForSet().add(riderOrdersKey, orderId.toString());
                    redis.expire(riderOrdersKey, META_TTL);
                    redis.opsForHash().putAll(metaKey, Map.of(
                            "status", status,
                            "rest_lat", String.valueOf(row.get("rest_lat")),
                            "rest_lng", String.valueOf(row.get("rest_lng")),
                            "drop_lat", String.valueOf(row.get("drop_lat")),
                            "drop_lng", String.valueOf(row.get("drop_lng")),
                            "avg_prep", String.valueOf(row.get("avg_prep_seconds"))));
                    redis.expire(metaKey, META_TTL);
                } else {
                    redis.opsForSet().remove(riderOrdersKey, orderId.toString());
                    redis.delete(metaKey);
                }
            }

            Map<String, Object> snap = snapshotFromRow(orderId, row);
            publish(orderId, "status", snap);
            publish(orderId, "eta", Map.of(
                    "order_id", orderId,
                    "eta_seconds", snap.get("eta_seconds"),
                    "eta_minutes", snap.get("eta_minutes")));
        } catch (Exception e) {
            log.warn("tracking publishStatus failed for {}: {}", orderId, e.getMessage());
        }
    }

    /**
     * Called on rider GPS ping. Zero Postgres queries on the hot path:
     * active orders and route coordinates are read purely from Redis.
     */
    public void publishRiderLocation(UUID riderId, double lat, double lng, Double speed, Double heading, long ts) {
        try {
            Set<String> orderIds = redis.opsForSet().members("rider:" + riderId + ":orders");
            if (orderIds == null || orderIds.isEmpty()) return;
            LocationStore.Last loc = new LocationStore.Last(lat, lng, speed, heading, ts);

            for (String oidStr : orderIds) {
                Map<Object, Object> meta = redis.opsForHash().entries("order:" + oidStr + ":meta");
                if (meta.isEmpty()) continue;
                UUID orderId = UUID.fromString(oidStr);
                int etaSec = EtaCalculator.estimateSeconds(
                        (String) meta.get("status"),
                        Double.parseDouble((String) meta.get("rest_lat")),
                        Double.parseDouble((String) meta.get("rest_lng")),
                        Double.parseDouble((String) meta.get("drop_lat")),
                        Double.parseDouble((String) meta.get("drop_lng")),
                        loc,
                        Integer.parseInt((String) meta.get("avg_prep")));
                double etaMin = Math.round(etaSec / 6.0) / 10.0;

                Map<String, Object> locPayload = new LinkedHashMap<>();
                locPayload.put("order_id", orderId);
                locPayload.put("rider_id", riderId);
                locPayload.put("lat", lat);
                locPayload.put("lng", lng);
                locPayload.put("ts", ts);
                locPayload.put("stale", false);
                if (speed != null) locPayload.put("speed", speed);
                if (heading != null) locPayload.put("heading", heading);
                locPayload.put("eta_seconds", etaSec);
                locPayload.put("eta_minutes", etaMin);
                publish(orderId, "rider_location", locPayload);
                publish(orderId, "eta", Map.of(
                        "order_id", orderId,
                        "eta_seconds", etaSec,
                        "eta_minutes", etaMin));
            }
        } catch (Exception e) {
            log.warn("tracking publishRiderLocation failed for {}: {}", riderId, e.getMessage());
        }
    }

    private void publish(UUID orderId, String event, Object data) {
        String envelope = om.writeValueAsString(Map.of("event", event, "data", data));
        redis.convertAndSend(CHANNEL_PREFIX + orderId, envelope);
    }

    @Override
    public void onMessage(Message message, byte[] pattern) {
        String channel = new String(message.getChannel(), StandardCharsets.UTF_8);
        if (!channel.startsWith(CHANNEL_PREFIX)) return;
        UUID orderId;
        try {
            orderId = UUID.fromString(channel.substring(CHANNEL_PREFIX.length()));
        } catch (IllegalArgumentException e) {
            return;
        }
        CopyOnWriteArrayList<SseEmitter> list = streams.get(orderId);
        if (list == null || list.isEmpty()) return;

        JsonNode env = om.readTree(message.getBody());
        String event = env.get("event").asString();
        String data = om.writeValueAsString(env.get("data"));
        boolean terminal = "status".equals(event)
                && env.get("data").has("status")
                && ("DELIVERED".equals(env.get("data").get("status").asString())
                || "CANCELLED".equals(env.get("data").get("status").asString()));

        for (SseEmitter emitter : list) {
            try {
                emitter.send(SseEmitter.event().name(event).data(data));
                if (terminal) emitter.complete();
            } catch (Exception e) {
                list.remove(emitter);
            }
        }
    }

    @PreDestroy
    void closeAll() {
        streams.values().forEach(list -> list.forEach(SseEmitter::complete));
        streams.clear();
    }

    @Scheduled(fixedDelay = 15_000)
    void heartbeat() {
        for (var entry : streams.entrySet()) {
            for (SseEmitter emitter : entry.getValue()) {
                try {
                    emitter.send(SseEmitter.event().comment("ping"));
                } catch (Exception e) {
                    entry.getValue().remove(emitter);
                }
            }
        }
    }

    @Configuration
    static class PubSubConfig {
        @Bean
        RedisMessageListenerContainer trackingListenerContainer(RedisConnectionFactory factory, TrackingService service) {
            RedisMessageListenerContainer c = new RedisMessageListenerContainer();
            c.setConnectionFactory(factory);
            c.addMessageListener(service, new PatternTopic(CHANNEL_PREFIX + "*"));
            return c;
        }
    }
}
