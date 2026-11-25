package dev.miniswitch.vault;

import dev.miniswitch.common.pan.Pan;
import dev.miniswitch.common.pan.PanToken;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * API interna de la boveda. Solo accesible en net-cde. Los errores nunca devuelven el PAN recibido.
 * PENDIENTE (ADR 0018): identidad del llamador por certificado mTLS en lugar del header.
 */
@RestController
@RequestMapping("/v1")
public class TokenController {

    private final TokenVault vault;
    private final RateLimiter detokenizeLimiter;
    private final MeterRegistry meters;
    /** El header lo controla el cliente: solo estos valores van como tag (evita explosion de cardinalidad). */
    private static final java.util.Set<String> KNOWN_CALLERS = java.util.Set.of("acquirer-gateway", "clearing-recon");

    public TokenController(TokenVault vault, VaultProperties props, MeterRegistry meters) {
        this.meters = meters;
        this.vault = vault;
        this.detokenizeLimiter = new RateLimiter(props.detokenizePerSecond());
    }

    record TokenizeRequest(String pan) {
        @Override
        public String toString() {
            return "TokenizeRequest[****]";
        }
    }

    record TokenizeResponse(String token) {
    }

    record DetokenizeRequest(String token, String purpose) {
    }

    @PostMapping("/tokens")
    public TokenizeResponse tokenize(@RequestBody TokenizeRequest req) {
        return new TokenizeResponse(vault.tokenize(Pan.of(req.pan())).value());
    }

    @PostMapping("/detokenize")
    public ResponseEntity<Map<String, String>> detokenize(@RequestBody DetokenizeRequest req,
                                                          @RequestHeader(value = "X-Caller", defaultValue = "unknown") String caller) {
        if (!detokenizeLimiter.tryAcquire()) {
            count(caller, "rate_limited");
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).build();
        }
        if (req.purpose() == null || req.purpose().isBlank()) {
            count(caller, "bad_request");
            return ResponseEntity.badRequest().body(Map.of("error", "purpose obligatorio"));
        }
        var pan = vault.detokenize(new PanToken(req.token()), caller, req.purpose());
        count(caller, pan.isPresent() ? "found" : "not_found");
        return pan.map(p -> ResponseEntity.ok(Map.of("pan", p.reveal())))
                .orElse(ResponseEntity.notFound().build());
    }

    /** Detokenizaciones por llamador y resultado: alerta de abuso (PCI 10, 3.5). */
    private void count(String caller, String outcome) {
        Counter.builder("switch.vault.detokenize").description("solicitudes de destokenizacion")
                .tag("caller", KNOWN_CALLERS.contains(caller) ? caller : "other").tag("outcome", outcome)
                .register(meters).increment();
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> invalid(IllegalArgumentException e) {
        // Los mensajes de Pan/PanToken no incluyen el valor recibido.
        return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
    }

    /** Rate limit simple por segundo (instancia unica en M1; distribuido en Redis en M3). */
    static final class RateLimiter {
        private final int perSecond;
        private final AtomicLong window = new AtomicLong();
        private final AtomicLong count = new AtomicLong();

        RateLimiter(int perSecond) {
            this.perSecond = perSecond;
        }

        synchronized boolean tryAcquire() {
            long now = System.currentTimeMillis() / 1000;
            if (window.get() != now) {
                window.set(now);
                count.set(0);
            }
            return count.incrementAndGet() <= perSecond;
        }
    }
}
