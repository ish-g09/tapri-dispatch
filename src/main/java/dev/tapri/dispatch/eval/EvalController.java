package dev.tapri.dispatch.eval;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.tapri.dispatch.common.Auth;
import dev.tapri.dispatch.common.Db;
import dev.tapri.dispatch.riders.LocationStore;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.*;

/** Test hooks for the evaluators. Only exists when ENABLE_EVAL=true. */
@RestController
@RequestMapping("/api/eval")
@Tag(name = "eval")
@ConditionalOnProperty(name = "tapri.enable-eval", havingValue = "true")
public class EvalController {
    public record Near(@NotNull Double lat, @NotNull Double lng) {}

    public record Req(@Min(0) @Max(1000) Integer riders, @Min(0) @Max(1000) Integer restaurants,
                      @Min(0) @Max(1000) Integer customers,
                      @JsonProperty("rider_capacity") @Min(1) @Max(10) Integer riderCapacity,
                      @NotNull @Valid Near near) {}

    private record Spot(UUID id, String token, double lat, double lng) {}

    private final Db db;
    private final TransactionTemplate tx;
    private final Auth.Jwt jwt;
    private final LocationStore locations;
    private final Random rnd = new Random();

    public EvalController(Db db, TransactionTemplate tx, Auth.Jwt jwt, LocationStore locations) {
        this.db = db;
        this.tx = tx;
        this.jwt = jwt;
        this.locations = locations;
    }

    // scatter within ~1km so everyone is inside the dispatch radius of `near`
    private Spot make(String role, int i, Near near) {
        double d = 1.0 / 111;
        double lat = near.lat() + (rnd.nextDouble() * 2 - 1) * d;
        double lng = near.lng() + (rnd.nextDouble() * 2 - 1) * d / Math.cos(Math.toRadians(near.lat()));
        UUID id = (UUID) db.one("INSERT INTO users (role, name, lat, lng) VALUES (?,?,?,?) RETURNING id",
                role, role + "-" + (i + 1), lat, lng).get("id");
        return new Spot(id, jwt.sign(id, role), lat, lng);
    }

    @PostMapping("/actors")
    @Operation(summary = "Test hook: create riders, restaurants and customers near a point")
    public Map<String, Object> actors(@Valid @RequestBody Req b) {
        int capacity = b.riderCapacity() == null ? 2 : b.riderCapacity();
        List<Spot> riderSpots = new ArrayList<>();
        Map<String, Object> out = tx.execute(st -> {
            List<Map<String, Object>> riders = new ArrayList<>(), rests = new ArrayList<>(), custs = new ArrayList<>();
            for (int i = 0; i < (b.riders() == null ? 0 : b.riders()); i++) {
                Spot s = make("rider", i, b.near());
                db.run("INSERT INTO riders (id, capacity) VALUES (?,?)", s.id(), capacity);
                riderSpots.add(s);
                riders.add(Map.of("id", s.id(), "token", s.token(), "capacity", capacity));
            }
            for (int i = 0; i < (b.restaurants() == null ? 0 : b.restaurants()); i++) {
                Spot s = make("restaurant", i, b.near());
                db.run("INSERT INTO restaurants (id) VALUES (?)", s.id());
                rests.add(Map.of("id", s.id(), "token", s.token()));
            }
            for (int i = 0; i < (b.customers() == null ? 0 : b.customers()); i++) {
                Spot s = make("customer", i, b.near());
                custs.add(Map.of("id", s.id(), "token", s.token()));
            }
            return Map.of("riders", riders, "restaurants", rests, "customers", custs);
        });
        // riders start online at their seeded spot; real pings take over from here
        for (Spot s : riderSpots) locations.recordPing(s.id().toString(), s.lat(), s.lng(), null, null);
        return out;
    }

    @PostMapping("/admin")
    @Operation(summary = "Test hook: mint an admin token")
    public Map<String, Object> admin() {
        UUID id = (UUID) db.one("INSERT INTO users (role, name) VALUES ('admin','admin') RETURNING id").get("id");
        return Map.of("id", id, "token", jwt.sign(id, "admin"));
    }
}
