package dev.tapri.dispatch.riders;

import dev.tapri.dispatch.common.AppException;
import dev.tapri.dispatch.common.Auth;
import dev.tapri.dispatch.dispatch.DispatchService;
import dev.tapri.dispatch.orders.OrderService;
import dev.tapri.dispatch.tracking.TrackingService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/riders/{id}")
@Tag(name = "riders")
public class RiderController {
    public record Ping(@NotNull @DecimalMin("-90") @DecimalMax("90") Double lat,
                       @NotNull @DecimalMin("-180") @DecimalMax("180") Double lng,
                       @DecimalMin("0") @DecimalMax("150") Double speed,
                       @DecimalMin("0") @DecimalMax("360") Double heading) {}

    private final LocationStore locations;
    private final DispatchService dispatch;
    private final TrackingService tracking;

    public RiderController(LocationStore locations, DispatchService dispatch, TrackingService tracking) {
        this.locations = locations;
        this.dispatch = dispatch;
        this.tracking = tracking;
    }

    private static void onlySelf(Auth.User u, UUID id) {
        if (!u.role().equals("admin") && !u.id().equals(id)) {
            throw new AppException(403, "FORBIDDEN", "You can only act for your own rider id");
        }
    }

    @PostMapping("/location")
    @Auth.Required("rider")
    @Operation(summary = "Location ping (every ~5s). Silent for 60s = offline.")
    public Map<String, Object> ping(@RequestAttribute("user") Auth.User u, @PathVariable UUID id, @Valid @RequestBody Ping p) {
        onlySelf(u, id);
        long ts = locations.recordPing(id.toString(), p.lat(), p.lng(), p.speed(), p.heading());
        tracking.publishRiderLocation(id, p.lat(), p.lng(), p.speed(), p.heading(), ts);
        return Map.of("ok", true, "ts", ts);
    }

    @GetMapping("/offers")
    @Auth.Required({"rider", "admin"})
    public Map<String, Object> offers(@RequestAttribute("user") Auth.User u, @PathVariable UUID id) {
        onlySelf(u, id);
        List<Map<String, Object>> offers = dispatch.liveOffers(id);
        return Map.of("offers", offers);
    }

    @PostMapping("/offers/{offerId}/accept")
    @Auth.Required("rider")
    @Operation(summary = "Accept an offer. 409 OFFER_EXPIRED if the 30s window has passed.")
    public Map<String, Object> accept(@RequestAttribute("user") Auth.User u, @PathVariable UUID id, @PathVariable UUID offerId) {
        onlySelf(u, id);
        return OrderService.present(dispatch.acceptOffer(id, offerId));
    }
}
