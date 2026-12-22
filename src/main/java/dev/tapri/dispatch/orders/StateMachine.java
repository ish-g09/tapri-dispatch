package dev.tapri.dispatch.orders;

import java.util.List;
import java.util.Map;

/** Who may push an order along each edge. Anything not listed is an illegal transition. */
public final class StateMachine {
    private StateMachine() {}

    public enum Check { OK, ILLEGAL, FORBIDDEN }

    private static final Map<String, List<String>> EDGES = Map.of(
            "PLACED>ACCEPTED", List.of("restaurant", "admin"),
            "ACCEPTED>READY", List.of("restaurant", "admin"),
            "READY>PICKED_UP", List.of("rider", "admin"),
            "PICKED_UP>DELIVERED", List.of("rider", "admin"),
            // cancelling is free before the kitchen is done, admin-only once food is ready,
            // and impossible once a rider has the food
            "PLACED>CANCELLED", List.of("customer", "restaurant", "admin"),
            "ACCEPTED>CANCELLED", List.of("customer", "restaurant", "admin"),
            "READY>CANCELLED", List.of("admin"));

    public static Check check(String from, String to, String role) {
        List<String> allowed = EDGES.get(from + ">" + to);
        if (allowed == null) return Check.ILLEGAL;
        return allowed.contains(role) ? Check.OK : Check.FORBIDDEN;
    }
}
