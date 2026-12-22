package dev.tapri.dispatch.support;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.tapri.dispatch.common.AppException;
import dev.tapri.dispatch.common.Auth;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/support")
@Tag(name = "support")
public class SupportController {
    public record AskReq(@JsonProperty("order_id") UUID orderId, String question, String message) {}

    private final SupportService support;

    public SupportController(SupportService support) {
        this.support = support;
    }

    @PostMapping("/ask")
    @Auth.Required({"customer", "admin"})
    @Operation(summary = "Grounded order support ('where is my order?', 'why is it late?') + ops delay classification")
    public Map<String, Object> ask(@RequestAttribute("user") Auth.User user, @RequestBody AskReq req) {
        String q = (req.question() != null && !req.question().isBlank()) ? req.question() : req.message();
        if (q == null || q.isBlank()) {
            throw new AppException(400, "VALIDATION_ERROR", "question is required");
        }
        return support.ask(user, req.orderId(), q);
    }
}
