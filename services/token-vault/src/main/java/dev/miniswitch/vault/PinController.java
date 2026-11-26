package dev.miniswitch.vault;

import dev.miniswitch.common.pan.PanToken;
import dev.miniswitch.crypto.EncryptedPinBlock;
import dev.miniswitch.crypto.KeyAlias;
import dev.miniswitch.crypto.PinVerifier;
import dev.miniswitch.tls.spring.HttpCallers;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.HexFormat;
import java.util.Map;

/**
 * Verificacion de PIN dentro del CDE (propuesta A, docs/specs/pin-verificacion-propuestas.md).
 *
 * <p>El emisor solo conoce el token y el PVV; el vault destokeniza en memoria (auditado, proposito
 * {@code pin-verify}) y el HSM verifica. El PAN y el PIN nunca salen de aca: la respuesta es un booleano.
 * Solo {@code svc/issuer-authorizer} puede llamar: identidad por el certificado mTLS (ADR 0018).
 */
@RestController
@RequestMapping("/v1/pin")
public class PinController {

    static final String ALLOWED_CALLER = "issuer-authorizer";

    private final TokenVault vault;
    private final PinVerifier hsm;
    private final PinProperties props;
    private final MeterRegistry meters;
    private final TokenController.RateLimiter limiter;
    private final HttpCallers callers;

    public PinController(TokenVault vault, PinVerifier hsm, PinProperties props, MeterRegistry meters,
                         HttpCallers callers) {
        this.callers = callers;
        this.vault = vault;
        this.hsm = hsm;
        this.props = props;
        this.meters = meters;
        this.limiter = new TokenController.RateLimiter(props.verifyPerSecond());
    }

    record VerifyRequest(String token, String pinBlock, String pvv, int pvki) {
        @Override
        public String toString() {
            return "VerifyRequest[token=" + token + ", ****]";
        }
    }

    @PostMapping("/verify")
    public ResponseEntity<Map<String, Object>> verify(@RequestBody VerifyRequest req,
            HttpServletRequest request) {
        if (!callers.isService(request, ALLOWED_CALLER)) {
            count("forbidden");
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        if (!limiter.tryAcquire()) {
            count("rate_limited");
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).build();
        }
        EncryptedPinBlock pinBlock;
        PanToken token;
        try {
            pinBlock = EncryptedPinBlock.of(HexFormat.of().parseHex(req.pinBlock()));
            token = new PanToken(req.token());
        } catch (IllegalArgumentException | NullPointerException e) {
            count("bad_request");
            return ResponseEntity.badRequest().body(Map.of("error", "solicitud invalida"));
        }
        var pan = vault.detokenize(token, ALLOWED_CALLER, "pin-verify");
        if (pan.isEmpty()) {
            count("not_found");
            return ResponseEntity.notFound().build();
        }
        boolean ok = hsm.verifyPvv(pinBlock, pan.get(), new KeyAlias(props.zonePinKey()), new KeyAlias(props.pvk()),
                req.pvki(), req.pvv());
        count(ok ? "match" : "mismatch");
        return ResponseEntity.ok(Map.of("verified", ok));
    }

    private void count(String outcome) {
        Counter.builder("switch.vault.pin_verify").description("verificaciones de PIN en el CDE")
                .tag("outcome", outcome).register(meters).increment();
    }
}
