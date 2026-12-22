package dev.tapri.dispatch.support;

import dev.tapri.dispatch.common.AppException;
import dev.tapri.dispatch.common.Auth;
import dev.tapri.dispatch.common.Db;
import dev.tapri.dispatch.riders.LocationStore;
import dev.tapri.dispatch.tracking.EtaCalculator;
import dev.tapri.dispatch.tracking.TrackingService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.*;

/**
 * Grounded support assistant. Every answer comes from three real data tools:
 *   get_order, get_rider_eta, get_delay_signals.
 * Uses Gemini tool-calling when GEMINI_API_KEY is set, with a deterministic
 * grounded fallback so outages or rate limits never break support or invent status.
 */
@Service
public class SupportService {
    private static final Logger log = LoggerFactory.getLogger(SupportService.class);

    private final Db db;
    private final LocationStore locations;
    private final TrackingService tracking;
    private final ObjectMapper om;
    private final String geminiKey;
    private final String geminiModel;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    public SupportService(Db db, LocationStore locations, TrackingService tracking, ObjectMapper om,
                          @Value("${tapri.gemini-api-key:}") String geminiKey,
                          @Value("${tapri.gemini-model:gemini-2.5-flash}") String geminiModel) {
        this.db = db;
        this.locations = locations;
        this.tracking = tracking;
        this.om = om;
        this.geminiKey = geminiKey == null ? "" : geminiKey.trim();
        this.geminiModel = geminiModel;
    }

    public Map<String, Object> ask(Auth.User user, UUID requestedOrderId, String question) {
        UUID orderId = resolveOrder(user, requestedOrderId);
        List<Map<String, Object>> sources = new ArrayList<>();

        String answer = null;
        String mode = "grounded_fallback";

        if (!geminiKey.isBlank()) {
            try {
                answer = runGeminiToolLoop(orderId, question, sources);
                if (answer != null && !answer.isBlank()) mode = "gemini_tools";
            } catch (Exception e) {
                log.warn("Gemini support loop failed, using grounded fallback: {}", e.getMessage());
            }
        }

        // Ensure all three tools ran (also populates fallback and ops delay classification)
        Map<String, Object> orderTool = findOrRun(sources, "get_order", () -> toolGetOrder(orderId));
        Map<String, Object> etaTool = findOrRun(sources, "get_rider_eta", () -> toolGetRiderEta(orderId));
        Map<String, Object> delayTool = findOrRun(sources, "get_delay_signals", () -> toolGetDelaySignals(orderId));

        if (answer == null || answer.isBlank()) {
            answer = composeGroundedAnswer(question, orderTool, etaTool, delayTool);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("answer", answer);
        out.put("order_id", orderId);
        out.put("status", orderTool.get("status"));
        out.put("delay_reason", delayTool.get("delay_reason"));
        out.put("eta_minutes", etaTool.get("eta_minutes"));
        out.put("mode", mode);
        out.put("sources", sources);
        return out;
    }

    private UUID resolveOrder(Auth.User user, UUID orderId) {
        if (orderId != null) {
            Map<String, Object> o = db.one("SELECT id, customer_id FROM orders WHERE id=?", orderId);
            if (o == null) throw new AppException(404, "ORDER_NOT_FOUND", "No such order");
            if (!"admin".equals(user.role()) && !user.id().equals(o.get("customer_id"))) {
                throw new AppException(403, "FORBIDDEN", "Not your order");
            }
            return orderId;
        }
        Map<String, Object> latest = db.one(
                "SELECT id FROM orders WHERE customer_id=? ORDER BY created_at DESC LIMIT 1", user.id());
        if (latest == null) throw new AppException(404, "ORDER_NOT_FOUND", "No orders found for this customer");
        return (UUID) latest.get("id");
    }

    // ---- Real data tools (called by Gemini or fallback) ----

    Map<String, Object> toolGetOrder(UUID orderId) {
        Map<String, Object> o = db.one("""
                SELECT id, status, payment_status, total, rider_id, delay_reason, created_at, updated_at
                  FROM orders WHERE id=?""", orderId);
        if (o == null) return Map.of("found", false);
        List<Map<String, Object>> evs = db.all(
                "SELECT type, from_status, to_status, at FROM order_events WHERE order_id=? ORDER BY at DESC LIMIT 5",
                orderId);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("found", true);
        m.put("order_id", o.get("id"));
        m.put("status", o.get("status"));
        m.put("payment_status", o.get("payment_status"));
        m.put("total", o.get("total"));
        m.put("rider_id", o.get("rider_id"));
        m.put("delay_reason", o.get("delay_reason"));
        m.put("created_at", Db.iso(o.get("created_at")));
        m.put("updated_at", Db.iso(o.get("updated_at")));
        m.put("recent_events", evs.stream().map(e -> Map.of(
                "type", e.get("type"),
                "to_status", String.valueOf(e.get("to_status")),
                "at", String.valueOf(Db.iso(e.get("at"))))).toList());
        return m;
    }

    Map<String, Object> toolGetRiderEta(UUID orderId) {
        Map<String, Object> snap = tracking.buildSnapshot(orderId);
        return snap == null ? Map.of("found", false) : snap;
    }

    /** Rule-based delay classifier; saves the classified reason on orders.delay_reason for ops. */
    Map<String, Object> toolGetDelaySignals(UUID orderId) {
        Map<String, Object> o = db.one("""
                SELECT o.id, o.status, o.payment_status, o.rider_id, o.delay_reason, o.created_at, o.updated_at,
                       COALESCE(r.avg_prep_seconds, 600) AS avg_prep_seconds
                  FROM orders o
                  LEFT JOIN restaurants r ON r.id = o.restaurant_id
                 WHERE o.id=?""", orderId);
        if (o == null) return Map.of("found", false);

        String status = (String) o.get("status");
        String payStatus = (String) o.get("payment_status");
        UUID riderId = (UUID) o.get("rider_id");
        long now = System.currentTimeMillis();
        long ageSec = (now - ((Timestamp) o.get("created_at")).getTime()) / 1000;
        long sinceUpdateSec = (now - ((Timestamp) o.get("updated_at")).getTime()) / 1000;
        int avgPrep = ((Number) o.get("avg_prep_seconds")).intValue();

        int expiredOffers = ((Number) db.one(
                "SELECT count(*) AS n FROM offers WHERE order_id=? AND status='EXPIRED'", orderId).get("n")).intValue();
        LocationStore.Last riderLoc = riderId == null ? null : locations.last(riderId.toString());
        boolean gpsStale = riderId != null && (riderLoc == null || EtaCalculator.isStale(riderLoc));

        String reason = null;
        if ("PLACED".equals(status) && "PENDING".equals(payStatus)) {
            reason = "payment_delay";
        } else if ("ACCEPTED".equals(status) && sinceUpdateSec > Math.max(avgPrep, 600)) {
            reason = "restaurant_slow";
        } else if ("READY".equals(status) && riderId == null) {
            reason = "no_rider_available";
        } else if (("READY".equals(status) || "PICKED_UP".equals(status)) && riderId != null && (gpsStale || sinceUpdateSec > 900)) {
            reason = "rider_stalled";
        } else if ("PICKED_UP".equals(status)) {
            Map<String, Object> snap = tracking.buildSnapshot(orderId);
            int etaSec = snap == null ? 0 : ((Number) snap.get("eta_seconds")).intValue();
            if (etaSec > 1200 || sinceUpdateSec > 1200) {
                reason = "traffic_eta_drift";
            }
        }

        if (reason != null && !reason.equals(o.get("delay_reason"))) {
            db.run("UPDATE orders SET delay_reason=? WHERE id=?", reason, orderId);
        }

        Map<String, Object> signals = new LinkedHashMap<>();
        signals.put("status", status);
        signals.put("payment_status", payStatus);
        signals.put("order_age_seconds", ageSec);
        signals.put("seconds_in_current_status", sinceUpdateSec);
        signals.put("restaurant_avg_prep_seconds", avgPrep);
        signals.put("expired_offers", expiredOffers);
        signals.put("rider_assigned", riderId != null);
        signals.put("rider_gps_stale", gpsStale);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("delay_reason", reason);
        res.put("signals", signals);
        return res;
    }

    // ---- Gemini function-calling loop ----

    private String runGeminiToolLoop(UUID orderId, String question, List<Map<String, Object>> sources) throws Exception {
        String url = "https://generativelanguage.googleapis.com/v1beta/models/" + geminiModel
                + ":generateContent?key=" + geminiKey;

        List<Map<String, Object>> contents = new ArrayList<>();
        contents.add(Map.of("role", "user", "parts", List.of(Map.of(
                "text", "Order ID: " + orderId + "\nCustomer question: " + question))));

        Map<String, Object> toolDefs = Map.of("functionDeclarations", List.of(
                fnDecl("get_order", "Fetch real order status, payment status, rider assignment, and recent events"),
                fnDecl("get_rider_eta", "Fetch live rider coordinates, GPS staleness, and current ETA"),
                fnDecl("get_delay_signals", "Classify any delay reason and return timing/dispatch signals")));

        Map<String, Object> sys = Map.of("parts", List.of(Map.of("text",
                "You are Tomato Live order support. Always call tools before answering. "
                        + "Answer ONLY from tool outputs—never invent a status, rider location, or ETA. "
                        + "If something is not in tool data, say you cannot find it. Be concise (2-3 sentences).")));

        for (int turn = 0; turn < 4; turn++) {
            String body = om.writeValueAsString(Map.of(
                    "systemInstruction", sys,
                    "contents", contents,
                    "tools", List.of(toolDefs)));
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(12))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) throw new IllegalStateException("Gemini HTTP " + resp.statusCode());

            JsonNode root = om.readTree(resp.body());
            JsonNode parts = root.path("candidates").path(0).path("content").path("parts");
            if (!parts.isArray() || parts.isEmpty()) return null;

            List<Map<String, Object>> calls = new ArrayList<>();
            StringBuilder text = new StringBuilder();
            for (JsonNode p : parts) {
                if (p.has("functionCall")) {
                    calls.add(Map.of("name", p.get("functionCall").get("name").asString()));
                } else if (p.has("text")) {
                    text.append(p.get("text").asString());
                }
            }
            if (calls.isEmpty()) return text.toString().trim();

            // Record model turn + execute requested tools
            contents.add(om.convertValue(root.path("candidates").path(0).path("content"), Map.class));
            List<Map<String, Object>> responses = new ArrayList<>();
            for (Map<String, Object> call : calls) {
                String name = (String) call.get("name");
                Map<String, Object> result = switch (name) {
                    case "get_order" -> toolGetOrder(orderId);
                    case "get_rider_eta" -> toolGetRiderEta(orderId);
                    case "get_delay_signals" -> toolGetDelaySignals(orderId);
                    default -> Map.of("error", "unknown tool");
                };
                sources.add(Map.of("tool", name, "data", result));
                responses.add(Map.of("functionResponse", Map.of("name", name, "response", result)));
            }
            contents.add(Map.of("role", "user", "parts", responses));
        }
        return null;
    }

    private static Map<String, Object> fnDecl(String name, String desc) {
        return Map.of("name", name, "description", desc,
                "parameters", Map.of("type", "OBJECT", "properties",
                        Map.of("order_id", Map.of("type", "STRING", "description", "UUID of the order"))));
    }

    // ---- Grounded deterministic fallback ----

    @SuppressWarnings("unchecked")
    private Map<String, Object> findOrRun(List<Map<String, Object>> sources, String name,
                                          java.util.function.Supplier<Map<String, Object>> fn) {
        for (Map<String, Object> s : sources) {
            if (name.equals(s.get("tool"))) return (Map<String, Object>) s.get("data");
        }
        Map<String, Object> data = fn.get();
        sources.add(Map.of("tool", name, "data", data));
        return data;
    }

    private String composeGroundedAnswer(String question, Map<String, Object> order,
                                         Map<String, Object> eta, Map<String, Object> delay) {
        String status = String.valueOf(order.get("status"));
        String reason = delay.get("delay_reason") == null ? null : String.valueOf(delay.get("delay_reason"));
        Object etaMin = eta.get("eta_minutes");

        StringBuilder sb = new StringBuilder();
        switch (status) {
            case "PLACED" -> sb.append("Your order is currently PLACED (payment status: ")
                    .append(order.get("payment_status")).append(").");
            case "ACCEPTED" -> sb.append("Your order has been ACCEPTED by the restaurant and is being prepared.");
            case "READY" -> sb.append(order.get("rider_id") == null
                    ? "Your food is READY at the restaurant and we are assigning a nearby rider."
                    : "Your food is READY and a rider has been assigned and is heading to the restaurant.");
            case "PICKED_UP" -> sb.append("Your order has been PICKED_UP and your rider is on the way.");
            case "DELIVERED" -> sb.append("Your order has been DELIVERED.");
            case "CANCELLED" -> sb.append("Your order was CANCELLED.");
            default -> sb.append("Order status is ").append(status).append(".");
        }

        if (!"DELIVERED".equals(status) && !"CANCELLED".equals(status) && etaMin != null) {
            sb.append(" Current ETA is about ").append(etaMin).append(" minutes.");
        }

        if (reason != null) {
            String explanation = switch (reason) {
                case "payment_delay" -> "Payment has not completed yet, so the restaurant cannot accept the order.";
                case "restaurant_slow" -> "The restaurant is taking longer than its usual preparation time.";
                case "no_rider_available" -> "No free rider was immediately available nearby; dispatch is still searching.";
                case "rider_stalled" -> "The assigned rider's GPS has been quiet or movement has paused.";
                case "traffic_eta_drift" -> "Delivery is taking longer than expected due to route/traffic conditions.";
                default -> "Delay reason: " + reason + ".";
            };
            sb.append(" Delay cause (").append(reason).append("): ").append(explanation);
        } else if (question != null && question.toLowerCase().contains("late")) {
            sb.append(" No delay signals are currently flagged on this order.");
        }
        return sb.toString();
    }
}
