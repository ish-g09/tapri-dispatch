package dev.tapri.dispatch.orders;

import dev.tapri.dispatch.common.AppException;
import dev.tapri.dispatch.common.Auth;
import dev.tapri.dispatch.common.Db;
import dev.tapri.dispatch.dispatch.DispatchQueue;
import dev.tapri.dispatch.orders.OrderDtos.CreateOrder;
import dev.tapri.dispatch.tracking.TrackingService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class OrderService {
    public record Result(int status, Object body) {}

    private final Db db;
    private final TransactionTemplate tx;
    private final ObjectMapper om;
    private final DispatchQueue queue;
    private final TrackingService tracking;

    public OrderService(Db db, TransactionTemplate tx, ObjectMapper om, DispatchQueue queue, TrackingService tracking) {
        this.db = db;
        this.tx = tx;
        this.om = om;
        this.queue = queue;
        this.tracking = tracking;
    }

    public static Map<String, Object> present(Map<String, Object> o) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", o.get("id"));
        m.put("status", o.get("status"));
        m.put("total", o.get("total"));
        m.put("payment_status", o.get("payment_status"));
        m.put("customer_id", o.get("customer_id"));
        m.put("restaurant_id", o.get("restaurant_id"));
        m.put("rider_id", o.get("rider_id"));
        // jsonb columns come back from the driver as PGobject
        Object items = o.get("items");
        m.put("items", items instanceof org.postgresql.util.PGobject p ? JSON.readTree(p.getValue()) : items);
        m.put("drop", Map.of("lat", o.get("drop_lat"), "lng", o.get("drop_lng")));
        m.put("delay_reason", o.get("delay_reason"));
        m.put("created_at", Db.iso(o.get("created_at")));
        m.put("updated_at", Db.iso(o.get("updated_at")));
        return m;
    }

    private static final tools.jackson.databind.json.JsonMapper JSON = tools.jackson.databind.json.JsonMapper.builder().build();

    public Result create(UUID userId, String key, CreateOrder body) {
        String hash = sha256(om.writeValueAsString(body));
        return tx.execute(st -> {
            // The insert either claims the key or waits for the transaction that holds it to commit,
            // so two concurrent retries can never both create an order.
            int claimed = db.run("INSERT INTO idempotency_keys (user_id, key, request_hash) VALUES (?,?,?) ON CONFLICT DO NOTHING",
                    userId, key, hash);
            if (claimed == 0) {
                Map<String, Object> prev = db.one(
                        "SELECT request_hash, response_status, response_body::text AS body FROM idempotency_keys WHERE user_id=? AND key=?",
                        userId, key);
                if (!hash.equals(prev.get("request_hash"))) {
                    throw new AppException(422, "IDEMPOTENCY_KEY_REUSED", "This key was used with a different request body");
                }
                return new Result((Integer) prev.get("response_status"), om.readTree((String) prev.get("body")));
            }
            if (db.one("SELECT 1 FROM users WHERE id=? AND role='restaurant'", body.restaurantId()) == null) {
                throw new AppException(404, "RESTAURANT_NOT_FOUND", "Unknown restaurant");
            }
            List<Map<String, Object>> items = new ArrayList<>();
            BigDecimal total = BigDecimal.ZERO;
            for (OrderDtos.Item i : body.items()) {
                int qty = i.qty() == null ? 1 : i.qty();
                total = total.add(i.price().multiply(BigDecimal.valueOf(qty)));
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", i.name());
                m.put("qty", qty);
                m.put("price", i.price());
                items.add(m);
            }
            Double lat, lng;
            if (body.drop() != null) {
                lat = body.drop().lat();
                lng = body.drop().lng();
            } else {
                Map<String, Object> c = db.one("SELECT lat, lng FROM users WHERE id=?", userId);
                if (c == null || c.get("lat") == null) throw new AppException(400, "VALIDATION_ERROR", "drop location is required");
                lat = (Double) c.get("lat");
                lng = (Double) c.get("lng");
            }
            Map<String, Object> o = db.one(
                    "INSERT INTO orders (customer_id, restaurant_id, items, total, drop_lat, drop_lng) VALUES (?,?,?::jsonb,?,?,?) RETURNING *",
                    userId, body.restaurantId(), om.writeValueAsString(items), total, lat, lng);
            db.run("INSERT INTO order_events (order_id, type, to_status) VALUES (?, 'created', 'PLACED')", o.get("id"));
            Map<String, Object> out = present(o);
            db.run("UPDATE idempotency_keys SET response_status=201, response_body=?::jsonb WHERE user_id=? AND key=?",
                    om.writeValueAsString(out), userId, key);
            return new Result(201, out);
        });
    }

    public Map<String, Object> get(UUID id, Auth.User u) {
        Map<String, Object> o = db.one("SELECT * FROM orders WHERE id=?", id);
        if (o == null) throw new AppException(404, "ORDER_NOT_FOUND", "No such order");
        boolean mine = u.id().equals(o.get("customer_id")) || u.id().equals(o.get("restaurant_id")) || u.id().equals(o.get("rider_id"));
        if (!u.role().equals("admin") && !mine) throw new AppException(403, "FORBIDDEN", "Not your order");
        return present(o);
    }

    public Map<String, Object> changeStatus(UUID id, String to, Auth.User u) {
        Map<String, Object> updated = tx.execute(st -> {
            Map<String, Object> o = db.one("SELECT * FROM orders WHERE id=? FOR UPDATE", id);
            if (o == null) throw new AppException(404, "ORDER_NOT_FOUND", "No such order");
            String from = (String) o.get("status");

            switch (StateMachine.check(from, to, u.role())) {
                case ILLEGAL -> throw new AppException(409, "ILLEGAL_TRANSITION", "Cannot go from " + from + " to " + to);
                case FORBIDDEN -> throw new AppException(403, "FORBIDDEN", "A " + u.role() + " cannot move an order to " + to);
                default -> { }
            }
            // role is fine in general; now make sure they belong to *this* order
            boolean party = switch (u.role()) {
                case "customer" -> u.id().equals(o.get("customer_id"));
                case "restaurant" -> u.id().equals(o.get("restaurant_id"));
                case "rider" -> u.id().equals(o.get("rider_id"));
                default -> true;
            };
            if (!party) throw new AppException(403, "FORBIDDEN", "Not your order");

            if (to.equals("ACCEPTED") && !"PAID".equals(o.get("payment_status"))) {
                throw new AppException(409, "PAYMENT_PENDING", "Order can be accepted only after payment succeeds");
            }
            Map<String, Object> n = db.one("UPDATE orders SET status=?, updated_at=now() WHERE id=? RETURNING *", to, id);
            db.run("INSERT INTO order_events (order_id, type, from_status, to_status, meta) VALUES (?, 'status', ?, ?, ?::jsonb)",
                    id, from, to, om.writeValueAsString(Map.of("by", u.id().toString(), "role", u.role())));

            if (to.equals("READY")) {
                // rolling average of how long this kitchen takes (feeds ETA)
                db.run("""
                        UPDATE restaurants SET avg_prep_seconds = round(0.8*avg_prep_seconds + 0.2*
                          EXTRACT(EPOCH FROM (now() - (SELECT at FROM order_events WHERE order_id=? AND to_status='ACCEPTED' ORDER BY at DESC LIMIT 1))))
                        WHERE id=?""", id, o.get("restaurant_id"));
            }
            if (to.equals("CANCELLED")) {
                db.run("UPDATE offers SET status='CANCELLED' WHERE order_id=? AND status='OFFERED'", id);
            }
            // finished orders give the rider their slot back, in the same transaction
            if ((to.equals("DELIVERED") || to.equals("CANCELLED")) && o.get("rider_id") != null) {
                db.run("UPDATE riders SET load = load - 1 WHERE id=? AND load > 0", o.get("rider_id"));
            }
            return n;
        });
        // dispatch never runs inside the request: we only drop a job on the queue
        if (to.equals("READY")) queue.enqueue(id);
        tracking.publishStatus(id);
        return present(updated);
    }

    private static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
