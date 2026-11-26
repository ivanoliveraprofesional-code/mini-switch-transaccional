package dev.miniswitch.qr.adapter.web;

import dev.miniswitch.observability.SwitchTelemetry;
import dev.miniswitch.qr.domain.QrService;
import dev.miniswitch.qr.domain.QrSession;
import dev.miniswitch.qr.domain.QrToken;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * API de M3. Wallet: crear y consultar sesiones. Terminal: escanear, confirmar dispensado, informar conteo.
 * Conciliacion (solo clearing-recon): cerrar sesiones abiertas con evidencia.
 * PENDIENTE (ADR 0018 y spec M3): OAuth 2.1/FAPI para la wallet y mTLS para terminales y servicios; hoy la identidad
 * del llamador interno es un header que solo la red interna puede alcanzar.
 */
@RestController
public class QrController {

    private static final Logger log = LoggerFactory.getLogger(QrController.class);
    static final Set<String> RECON_CALLERS = Set.of("clearing-recon");

    record CreateRequest(long amountMinor, String currency) {
    }

    record CreateResponse(UUID sessionId, String qr, Instant expiresAt) {
    }

    record SessionView(UUID sessionId, String kind, String state, long amountMinor, String currency,
                       String responseCode, String authorizationId, Instant expiresAt) {
        static SessionView of(QrSession s) {
            return new SessionView(s.id(), s.kind().name(), s.state().name(), s.amountMinor(), s.currency(),
                    s.responseCode(), s.authorizationId(), s.expiresAt());
        }
    }

    record ScanRequest(String qr) {
    }

    record DispenseRequest(boolean dispensed) {
    }

    record CountRequest(long countedMinor) {
    }

    record ReconciliationRequest(QrService.ReconciliationOutcome outcome, Long verifiedMinor) {
    }

    private final QrService qr;
    private final SwitchTelemetry telemetry;

    public QrController(QrService qr, SwitchTelemetry telemetry) {
        this.qr = qr;
        this.telemetry = telemetry;
    }

    @PostMapping("/v1/wallets/{walletId}/qr/withdrawals")
    public ResponseEntity<CreateResponse> withdrawal(@PathVariable String walletId, @RequestBody CreateRequest body) {
        return create("withdrawal", () -> qr.createWithdrawal(walletId, body.amountMinor(), body.currency()));
    }

    @PostMapping("/v1/wallets/{walletId}/qr/deposits")
    public ResponseEntity<CreateResponse> deposit(@PathVariable String walletId, @RequestBody CreateRequest body) {
        return create("deposit", () -> qr.createDeposit(walletId, body.amountMinor(), body.currency()));
    }

    private ResponseEntity<CreateResponse> create(String kind, Supplier<QrService.Created> action) {
        try (var u = telemetry.start("qr.create", null)) {
            u.low("kind", kind);
            QrService.Created c = action.get();
            u.low("outcome", "created");
            return ResponseEntity.status(HttpStatus.CREATED).body(new CreateResponse(c.sessionId(), c.qr(),
                    c.expiresAt()));
        }
    }

    @GetMapping("/v1/wallets/{walletId}/qr/sessions/{id}")
    public SessionView session(@PathVariable String walletId, @PathVariable UUID id) {
        return SessionView.of(qr.get(walletId, id));
    }

    @PostMapping("/v1/terminals/{terminalId}/qr/scan")
    public QrService.ScanResult scan(@PathVariable String terminalId, @RequestBody ScanRequest body) {
        try (var u = telemetry.start("qr.scan", null)) {
            u.high("terminal_id", terminalId);
            QrService.ScanResult r = qr.scan(terminalId, body.qr());
            u.low("kind", r.kind().name().toLowerCase()).low("state", r.state().name().toLowerCase());
            if (r.responseCode() != null) {
                u.outcome(r.responseCode());
            }
            return r;
        }
    }

    @PostMapping("/v1/terminals/{terminalId}/qr/sessions/{id}/dispense")
    public SessionView dispense(@PathVariable String terminalId, @PathVariable UUID id,
                                @RequestBody DispenseRequest body) {
        return transition("dispense", () -> qr.dispense(terminalId, id, body.dispensed()));
    }

    @PostMapping("/v1/terminals/{terminalId}/qr/sessions/{id}/count")
    public SessionView count(@PathVariable String terminalId, @PathVariable UUID id, @RequestBody CountRequest body) {
        return transition("count", () -> qr.count(terminalId, id, body.countedMinor()));
    }

    @PostMapping("/internal/v1/qr/sessions/{id}/reconciliation")
    public SessionView reconcile(@PathVariable UUID id, @RequestBody ReconciliationRequest body,
                                 @RequestHeader(value = "X-Caller", defaultValue = "unknown") String caller) {
        if (!RECON_CALLERS.contains(caller)) {
            throw new QrService.ForbiddenException();
        }
        if (body.outcome() == null) {
            throw new IllegalArgumentException("falta el resultado");
        }
        return transition("reconcile", () -> qr.reconcile(id, body.outcome(), body.verifiedMinor()));
    }

    /** Vista interna para la conciliacion: incluye los datos ISO con los que el emisor conoce la operacion. */
    record ReconView(UUID sessionId, String kind, String state, String terminalId, String acquirerTerminal,
                     String stan, String rrn, long amountMinor, Long countedMinor) {
    }

    @GetMapping("/internal/v1/qr/sessions/open")
    public java.util.List<ReconView> open(@RequestHeader(value = "X-Caller", defaultValue = "unknown") String caller) {
        requireRecon(caller);
        return qr.openForReconciliation(10_000).stream().map(this::recon).toList();
    }

    @GetMapping("/internal/v1/qr/holds/not-capturable")
    public java.util.List<ReconView> notCapturable(
            @RequestHeader(value = "X-Caller", defaultValue = "unknown") String caller) {
        requireRecon(caller);
        return qr.notCapturable(10_000).stream().map(this::recon).toList();
    }

    @PostMapping("/internal/v1/qr/relay")
    public Map<String, Integer> relay(@RequestHeader(value = "X-Caller", defaultValue = "unknown") String caller) {
        requireRecon(caller);
        return Map.of("delivered", qr.relay(1_000));
    }

    private ReconView recon(QrSession s) {
        return new ReconView(s.id(), s.kind().name(), s.state().name(), s.terminalId(), qr.acquirerTerminal(),
                s.stan(), s.rrn(), s.amountMinor(), s.countedMinor());
    }

    private static void requireRecon(String caller) {
        if (!RECON_CALLERS.contains(caller)) {
            throw new QrService.ForbiddenException();
        }
    }

    private SessionView transition(String name, Supplier<QrSession> action) {
        try (var u = telemetry.start("qr." + name, null)) {
            QrSession s = action.get();
            u.low("kind", s.kind().name().toLowerCase()).low("state", s.state().name().toLowerCase());
            return SessionView.of(s);
        }
    }

    // ------------------------------------------------------------------ errores (sin detalle hacia afuera)

    @ExceptionHandler(QrToken.InvalidTokenException.class)
    ResponseEntity<Map<String, String>> invalidToken() {
        return error(HttpStatus.UNPROCESSABLE_ENTITY, "qr_invalido");
    }

    @ExceptionHandler(QrService.ConflictException.class)
    ResponseEntity<Map<String, String>> conflict(QrService.ConflictException e) {
        log.info("conflicto de estado QR: {}", e.getMessage());
        return error(HttpStatus.CONFLICT, "estado_invalido");
    }

    @ExceptionHandler(QrService.NotFoundException.class)
    ResponseEntity<Map<String, String>> notFound() {
        return error(HttpStatus.NOT_FOUND, "no_encontrado");
    }

    @ExceptionHandler(QrService.ForbiddenException.class)
    ResponseEntity<Map<String, String>> forbidden() {
        return error(HttpStatus.FORBIDDEN, "prohibido");
    }

    @ExceptionHandler({IllegalArgumentException.class,
            org.springframework.http.converter.HttpMessageNotReadableException.class})
    ResponseEntity<Map<String, String>> badRequest() {
        return error(HttpStatus.BAD_REQUEST, "solicitud_invalida");
    }

    private static ResponseEntity<Map<String, String>> error(HttpStatus status, String code) {
        return ResponseEntity.status(status).body(Map.of("error", code));
    }
}
