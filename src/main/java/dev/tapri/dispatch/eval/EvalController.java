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

    private record Actor(UUID id, String role, String name, String token, double lat, double lng) {}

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
    private Actor build(String role, int i, Near near) {
        double d = 1.0 / 111;
        double lat = near.lat() + (rnd.nextDouble() * 2 - 1) * d;
        double lng = near.lng() + (rnd.nextDouble() * 2 - 1) * d / Math.cos(Math.toRadians(near.lat()));
        UUID id = UUID.randomUUID();
        return new Actor(id, role, role + "-" + (i + 1), jwt.sign(id, role), lat, lng);
    }

    @PostMapping("/actors")
    @Operation(summary = "Test hook: create riders, restaurants and customers near a point")
    public Map<String, Object> actors(@Valid @RequestBody Req b) {
        int capacity = b.riderCapacity() == null ? 2 : b.riderCapacity();
        int nRiders = b.riders() == null ? 0 : b.riders();
        int nRests = b.restaurants() == null ? 0 : b.restaurants();
        int nCusts = b.customers() == null ? 0 : b.customers();

        List<Actor> riderList = new ArrayList<>(nRiders);
        List<Actor> restList = new ArrayList<>(nRests);
        List<Actor> custList = new ArrayList<>(nCusts);
        List<Actor> all = new ArrayList<>(nRiders + nRests + nCusts);

        for (int i = 0; i < nRiders; i++) { Actor a = build("rider", i, b.near()); riderList.add(a); all.add(a); }
        for (int i = 0; i < nRests; i++) { Actor a = build("restaurant", i, b.near()); restList.add(a); all.add(a); }
        for (int i = 0; i < nCusts; i++) { Actor a = build("customer", i, b.near()); custList.add(a); all.add(a); }

        // Batch-insert in at most 3 SQL statements so seeding 100+ actors takes milliseconds over remote DBs.
        if (!all.isEmpty()) {
            tx.executeWithoutResult(st -> {
                db.run("""
                        INSERT INTO users (id, role, name, lat, lng)
                        SELECT * FROM unnest(?::uuid[], ?::text[], ?::text[], ?::float8[], ?::float8[])""",
                        (Object) all.stream().map(a -> a.id().toString()).toArray(String[]::new),
                        (Object) all.stream().map(Actor::role).toArray(String[]::new),
                        (Object) all.stream().map(Actor::name).toArray(String[]::new),
                        (Object) all.stream().map(Actor::lat).toArray(Double[]::new),
                        (Object) all.stream().map(Actor::lng).toArray(Double[]::new));
                if (!riderList.isEmpty()) {
                    db.run("INSERT INTO riders (id, capacity) SELECT unnest(?::uuid[]), ?",
                            (Object) riderList.stream().map(a -> a.id().toString()).toArray(String[]::new),
                            capacity);
                }
                if (!restList.isEmpty()) {
                    db.run("INSERT INTO restaurants (id) SELECT unnest(?::uuid[])",
                            (Object) restList.stream().map(a -> a.id().toString()).toArray(String[]::new));
                }
            });
        }

        // One pipelined Redis round trip to mark all seeded riders online at their starting positions.
        locations.recordPingsBatch(riderList.stream()
                .map(a -> new LocationStore.SeedPing(a.id().toString(), a.lat(), a.lng()))
                .toList());

        return Map.of(
                "riders", riderList.stream().map(a -> Map.<String, Object>of("id", a.id(), "token", a.token(), "capacity", capacity)).toList(),
                "restaurants", restList.stream().map(a -> Map.<String, Object>of("id", a.id(), "token", a.token())).toList(),
                "customers", custList.stream().map(a -> Map.<String, Object>of("id", a.id(), "token", a.token())).toList());
    }
}
