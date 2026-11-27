package dev.miniswitch.vault;

import dev.miniswitch.common.pan.Pan;
import dev.miniswitch.common.pan.PanToken;
import dev.miniswitch.tls.PeerIdentity;
import dev.miniswitch.tls.spring.HttpCallers;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * API interna de la boveda. Solo accesible en net-cde. Los errores nunca devuelven el PAN recibido.
 * Identidad por mTLS (ADR 0018): tokenizar solo {@code svc/acquirer-gateway} y {@code svc/demo-provisioner};
 * destokenizar por HTTP esta <b>cerrado</b> (no hay consumidor): todo intento responde 403 y se cuenta como
 * {@code forbidden}, que dispara la alerta {@code DetokenizationAbuse}.
 */
@RestController
@RequestMapping("/v1")
public class TokenController {

    private final TokenVault vault;
    private final RateLimiter detokenizeLimiter;
    private final MeterRegistry meters;
    private final HttpCallers callers;
    private final Set<PeerIdentity> detokenizers;

    static final Set<String> TOKENIZERS = Set.of("acquirer-gateway", "demo-provisioner");
    /** Nadie destokeniza por HTTP (ADR 0018). Habilitar un llamador exige un ADR. */
    static final Set<PeerIdentity> NO_DETOKENIZERS = Set.of();

    @org.springframework.beans.factory.annotation.Autowired
    public TokenController(TokenVault vault, VaultProperties props, MeterRegistry meters, HttpCallers callers) {
        this(vault, props, meters, callers, NO_DETOKENIZERS);
    }

    /** Solo tests: la allowlist de destokenizacion es inyectable para probar el resto de las reglas. */
    TokenController(TokenVault vault, VaultProperties props, MeterRegistry meters, HttpCallers callers,
                    Set<PeerIdentity> detokenizers) {
        this.meters = meters;
        this.vault = vault;
        this.callers = callers;
        this.detokenizers = Set.copyOf(detokenizers);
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
    public ResponseEntity<TokenizeResponse> tokenize(@RequestBody TokenizeRequest req, HttpServletRequest request) {
        if (!callers.isService(request, TOKENIZERS.toArray(String[]::new))) {
            // Sin esto el vault es un oraculo PAN -> token para cualquiera en la red.
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        return ResponseEntity.ok(new TokenizeResponse(vault.tokenize(Pan.of(req.pan())).value()));
    }

    @PostMapping("/detokenize")
    public ResponseEntity<Map<String, String>> detokenize(@RequestBody DetokenizeRequest req,
                                                          HttpServletRequest request) {
        Optional<PeerIdentity> peer = callers.of(request);
        if (peer.isEmpty() || !detokenizers.contains(peer.get())) {
            count("other", "forbidden");
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        String caller = peer.get().name();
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
                .tag("caller", caller).tag("outcome", outcome)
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
