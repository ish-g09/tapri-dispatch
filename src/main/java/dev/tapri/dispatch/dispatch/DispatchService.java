package dev.tapri.dispatch.dispatch;

import dev.tapri.dispatch.common.AppException;
import dev.tapri.dispatch.common.Db;
import dev.tapri.dispatch.riders.LocationStore;
import dev.tapri.dispatch.tracking.EtaCalculator;
import dev.tapri.dispatch.tracking.TrackingService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Lock order used by every transaction that touches several rows: order -> offer -> rider.
 * Keeping it the same everywhere is what keeps these transactions from deadlocking.
 */
@Service
public class DispatchService {
    private final Db db;
    private final TransactionTemplate tx;
    private final StringRedisTemplate redis;
    private final LocationStore locations;
    private final DispatchQueue queue;
    private final ObjectMapper om;
    private final TrackingService tracking;
    private final int offerTtl;

    public DispatchService(Db db, TransactionTemplate tx, StringRedisTemplate redis, LocationStore locations,
                           DispatchQueue queue, ObjectMapper om, TrackingService tracking,
                           @Value("${tapri.offer-ttl-seconds}") int offerTtl) {
        this.db = db;
        this.tx = tx;
        this.redis = redis;
        this.locations = locations;
        this.queue = queue;
        this.om = om;
        this.tracking = tracking;
        this.offerTtl = offerTtl;
    }

    private static double radiusFor(double waitedSeconds, double surgeRatio) {
        double base = waitedSeconds < 45 ? 3 : (waitedSeconds < 120 ? 5 : 8);
        // Under surge (demand >= 1.5x nearby supply), widen radius immediately so orders don't starve
        if (surgeRatio >= 1.5) base = Math.min(12, base + 2);
        return base;
    }

    /**
     * Try to put one live offer on a READY order. Safe to call any number of times from any number of
     * workers: the Redis lock stops pile-ups, the order row lock serialises the decision, and the
     * partial unique index on offers is the final backstop.
     */
    public boolean dispatchOrder(UUID orderId) {
        String lockKey = "lock:dispatch:" + orderId;
        if (!Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(lockKey, "1", Duration.ofSeconds(10)))) return false;
        try {
            return Boolean.TRUE.equals(tx.execute(st -> doDispatch(orderId)));
        } finally {
            redis.delete(lockKey);
        }
    }

    private boolean doDispatch(UUID orderId) {
        Map<String, Object> o = db.one("""
                SELECT o.id, o.status, o.rider_id, o.updated_at, o.drop_lat, o.drop_lng, u.lat, u.lng,
                       EXISTS (SELECT 1 FROM offers f WHERE f.order_id = o.id AND f.status = 'OFFERED') AS has_offer,
                       (SELECT count(*) FROM orders WHERE status = 'READY' AND rider_id IS NULL) AS backlog
                  FROM orders o JOIN users u ON u.id = o.restaurant_id
                 WHERE o.id = ? FOR UPDATE OF o""", orderId);
        if (o == null || !"READY".equals(o.get("status")) || o.get("rider_id") != null) return false;

        // a live offer exists (even one that just expired but the sweeper hasn't flipped yet)
        if (Boolean.TRUE.equals(o.get("has_offer"))) return false;

        double restLat = (Double) o.get("lat");
        double restLng = (Double) o.get("lng");
        double dropLat = (Double) o.get("drop_lat");
        double dropLng = (Double) o.get("drop_lng");

        // Surge-aware radius: compare unassigned READY backlog against nearby rider supply
        int backlog = ((Number) o.get("backlog")).intValue();
        List<LocationStore.Near> probe = locations.nearby(restLat, restLng, 3.0, 30);
        double surgeRatio = Math.round(((double) backlog / Math.max(1, probe.size())) * 100.0) / 100.0;

        double waited = (System.currentTimeMillis() - ((java.sql.Timestamp) o.get("updated_at")).getTime()) / 1000.0;
        double radius = radiusFor(waited, surgeRatio);
        List<LocationStore.Near> near = radius <= 3.0 ? probe : locations.nearby(restLat, restLng, radius, 40);
        if (near.isEmpty()) return markNoRider(orderId);

        // skip riders cooling off after ignoring an offer, or already tried for this order recently
        Set<String> ok = new HashSet<>();
        boolean anyBusy = false;
        for (Map<String, Object> r : db.all("""
                SELECT r.id, r.load FROM riders r
                 WHERE r.id = ANY(?::uuid[])
                   AND r.load < r.capacity
                   AND (r.cooldown_until IS NULL OR r.cooldown_until < now())
                   AND NOT EXISTS (SELECT 1 FROM offers f WHERE f.order_id=? AND f.rider_id=r.id
                                     AND f.created_at > now() - interval '90 seconds')""",
                near.stream().map(LocationStore.Near::id).toArray(String[]::new), orderId)) {
            ok.add(r.get("id").toString());
            if (((Number) r.get("load")).intValue() > 0) anyBusy = true;
        }
        if (ok.isEmpty()) return markNoRider(orderId);

        // Route batching: only query active orders when at least one eligible nearby rider already carries an order
        Set<String> batchCandidates = anyBusy
                ? findBatchCandidates(near, ok, restLat, restLng, dropLat, dropLng)
                : Set.of();
        List<LocationStore.Near> ordered = new java.util.ArrayList<>(near.size());
        for (LocationStore.Near cand : near) if (batchCandidates.contains(cand.id())) ordered.add(cand);
        for (LocationStore.Near cand : near) if (!batchCandidates.contains(cand.id())) ordered.add(cand);

        for (LocationStore.Near cand : ordered) {
            if (!ok.contains(cand.id())) continue;
            UUID riderId = UUID.fromString(cand.id());
            // lock the rider first, then count in a *second* statement: a subquery inside the locking
            // statement would use the pre-lock snapshot and miss offers committed while we waited.
            Map<String, Object> r = db.one("SELECT capacity, load FROM riders WHERE id=? FOR UPDATE", riderId);
            if (r == null) continue;
            int pending = ((Number) db.one(
                    "SELECT count(*) AS n FROM offers WHERE rider_id=? AND status='OFFERED' AND expires_at > now()", riderId).get("n")).intValue();
            if ((Integer) r.get("load") + pending >= (Integer) r.get("capacity")) continue;

            boolean batched = batchCandidates.contains(cand.id());
            db.run("INSERT INTO offers (order_id, rider_id, expires_at) VALUES (?,?, now() + make_interval(secs => ?))",
                    orderId, riderId, offerTtl);
            db.run("INSERT INTO order_events (order_id, type, meta) VALUES (?, 'offered', ?::jsonb)", orderId,
                    om.writeValueAsString(Map.of(
                            "rider_id", cand.id(),
                            "km", cand.km(),
                            "batched", batched,
                            "surge_ratio", surgeRatio,
                            "radius_km", radius)));
            return true;
        }
        return markNoRider(orderId);
    }

    private Set<String> findBatchCandidates(
            List<LocationStore.Near> near, Set<String> eligible,
            double restLat, double restLng, double dropLat, double dropLng) {
        String[] ids = near.stream().map(LocationStore.Near::id).filter(eligible::contains).toArray(String[]::new);
        if (ids.length == 0) return Set.of();
        Set<String> matches = new HashSet<>();
        for (Map<String, Object> row : db.all("""
                SELECT o.rider_id, o.drop_lat, o.drop_lng, u.lat AS rest_lat, u.lng AS rest_lng
                  FROM orders o
                  JOIN users u ON u.id = o.restaurant_id
                 WHERE o.rider_id = ANY(?::uuid[])
                   AND o.status IN ('READY','PICKED_UP')""", (Object) ids)) {
            double pickupKm = EtaCalculator.haversineKm(restLat, restLng, (Double) row.get("rest_lat"), (Double) row.get("rest_lng"));
            double dropKm = EtaCalculator.haversineKm(dropLat, dropLng, (Double) row.get("drop_lat"), (Double) row.get("drop_lng"));
            if (pickupKm <= 0.5 && dropKm <= 1.5) {
                matches.add(row.get("rider_id").toString());
            }
        }
        return matches;
    }

    private boolean markNoRider(UUID orderId) {
        db.run("UPDATE orders SET delay_reason='no_rider_available' WHERE id=? AND delay_reason IS NULL", orderId);
        return false;
    }

    public Map<String, Object> acceptOffer(UUID riderId, UUID offerId) {
        Map<String, Object> assigned = tx.execute(st -> {
            Map<String, Object> peek = db.one("SELECT order_id FROM offers WHERE id=? AND rider_id=?", offerId, riderId);
            if (peek == null) throw new AppException(404, "OFFER_NOT_FOUND", "No such offer for this rider");

            Map<String, Object> order = db.one("SELECT * FROM orders WHERE id=? FOR UPDATE", peek.get("order_id"));
            Map<String, Object> offer = db.one("SELECT status, expires_at <= now() AS late FROM offers WHERE id=? FOR UPDATE", offerId);
            String status = (String) offer.get("status");
            boolean late = Boolean.TRUE.equals(offer.get("late"));

            // a retried accept (flaky mobile network) gets the same answer instead of an error
            if (status.equals("ACCEPTED")) return order;
            if (status.equals("EXPIRED") || (status.equals("OFFERED") && late)) {
                throw new AppException(409, "OFFER_EXPIRED", "This offer ran out of time and may have gone to another rider");
            }
            if (!status.equals("OFFERED")) throw new AppException(409, "OFFER_NOT_ACTIVE", "Offer is " + status);
            if (!"READY".equals(order.get("status")) || order.get("rider_id") != null) {
                throw new AppException(409, "ORDER_UNAVAILABLE", "Order is no longer waiting for a rider");
            }

            // the capacity guarantee: this UPDATE can only succeed while load < capacity
            if (db.run("UPDATE riders SET load = load + 1 WHERE id=? AND load < capacity", riderId) == 0) {
                throw new AppException(409, "RIDER_AT_CAPACITY", "You are carrying the maximum number of orders");
            }
            Map<String, Object> upd = db.one(
                    "UPDATE orders SET rider_id=?, updated_at=now() WHERE id=? AND rider_id IS NULL RETURNING *", riderId, order.get("id"));
            if (upd == null) throw new AppException(409, "ORDER_UNAVAILABLE", "Order was taken");
            db.run("UPDATE offers SET status='ACCEPTED' WHERE id=?", offerId);
            db.run("INSERT INTO order_events (order_id, type, meta) VALUES (?, 'assigned', ?::jsonb)", order.get("id"),
                    om.writeValueAsString(Map.of("rider_id", riderId.toString(), "offer_id", offerId.toString())));
            return upd;
        });
        tracking.publishStatus((UUID) assigned.get("id"));
        return assigned;
    }

    public List<Map<String, Object>> liveOffers(UUID riderId) {
        return db.all("""
                SELECT id AS offer_id, order_id, expires_at FROM offers
                 WHERE rider_id=? AND status='OFFERED' AND expires_at > now() ORDER BY created_at""", riderId)
                .stream().peek(m -> m.put("expires_at", Db.iso(m.get("expires_at")))).toList();
    }

    /** Flip timed-out offers, give the ghosting rider a short cooldown, push the order to the next rider. */
    public int expireOffers() {
        List<Map<String, Object>> rows = tx.execute(st -> {
            List<Map<String, Object>> r = db.all("""
                    UPDATE offers SET status='EXPIRED'
                     WHERE id IN (SELECT id FROM offers WHERE status='OFFERED' AND expires_at < now()
                                   ORDER BY expires_at LIMIT 200 FOR UPDATE SKIP LOCKED)
                    RETURNING order_id, rider_id""");
            if (!r.isEmpty()) {
                db.run("UPDATE riders SET cooldown_until = now() + interval '20 seconds' WHERE id = ANY(?::uuid[])",
                        (Object) r.stream().map(x -> x.get("rider_id").toString()).toArray(String[]::new));
            }
            return r;
        });
        for (Map<String, Object> x : rows) queue.enqueue((UUID) x.get("order_id"));
        return rows.size();
    }

    /** Safety net: READY orders nobody is offering (enqueue failed, no riders earlier, worker crashed). */
    public int reconcileReadyOrders() {
        List<Map<String, Object>> r = db.all("""
                SELECT id FROM orders o
                 WHERE status='READY' AND rider_id IS NULL
                   AND NOT EXISTS (SELECT 1 FROM offers f WHERE f.order_id=o.id AND f.status='OFFERED')
                 ORDER BY updated_at LIMIT 200""");
        for (Map<String, Object> x : r) queue.enqueue((UUID) x.get("id"));
        return r.size();
    }
}
