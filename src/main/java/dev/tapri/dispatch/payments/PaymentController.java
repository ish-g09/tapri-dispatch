package dev.tapri.dispatch.payments;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/payments")
@Tag(name = "payments")
public class PaymentController {
    private final PaymentService payments;

    public PaymentController(PaymentService payments) {
        this.payments = payments;
    }

    @PostMapping("/webhook")
    @Operation(summary = "Signed payment webhook (X-Signature: t=<unix>,v1=<hex HMAC-SHA256>)")
    public Map<String, Object> webhook(
            @RequestHeader(value = "X-Signature", required = false) String signature,
            @RequestBody String rawBody) {
        return payments.handleWebhook(signature, rawBody);
    }
}
