package dev.tapri.dispatch.tracking;

import dev.tapri.dispatch.common.Auth;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.UUID;

@RestController
@RequestMapping("/api/orders")
@Tag(name = "tracking")
public class TrackingController {
    private final TrackingService tracking;

    public TrackingController(TrackingService tracking) {
        this.tracking = tracking;
    }

    @GetMapping(value = "/{id}/track", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Auth.Required({"customer", "admin"})
    @Operation(summary = "Live SSE tracking stream (snapshot, status, rider_location, eta events)")
    public SseEmitter track(@RequestAttribute("user") Auth.User user, @PathVariable UUID id) {
        return tracking.subscribe(id, user);
    }
}
