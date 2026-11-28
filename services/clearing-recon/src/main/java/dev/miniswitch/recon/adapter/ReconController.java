package dev.miniswitch.recon.adapter;

import dev.miniswitch.recon.domain.DailyClearing;
import dev.miniswitch.recon.domain.Model.ReconException;
import dev.miniswitch.recon.domain.Model.TerminalReport;
import dev.miniswitch.recon.domain.Ports;
import dev.miniswitch.tls.spring.HttpCallers;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * API de la conciliacion. Identidad por mTLS (ADR 0018): cada terminal sube solo su journal ({@code terminal/<id>} ==
 * id de la ruta) y las corridas y consultas manuales son de {@code svc/ops}.
 */
@RestController
public class ReconController {

    record ReportBody(List<TerminalReport.Line> lines) {
    }

    record DayView(Ports.RunSummary run, List<ReconException> exceptions) {
    }

    private final DailyClearing clearing;
    private final Ports.ReconStore store;
    private final ReconMetrics metrics;
    private final HttpCallers callers;
    private final ReconTerminalGuard terminals;

    /** Identidad de operaciones (corridas manuales y consultas): {@code svc/ops}. */
    static final String OPS = "ops";

    public ReconController(DailyClearing clearing, Ports.ReconStore store, ReconMetrics metrics, HttpCallers callers,
                           ReconTerminalGuard terminals) {
        this.terminals = terminals;
        this.callers = callers;
        this.clearing = clearing;
        this.store = store;
        this.metrics = metrics;
    }

    @PutMapping("/v1/terminals/{terminalId}/journal/{day}")
    public ResponseEntity<Map<String, String>> report(@PathVariable String terminalId, @PathVariable LocalDate day,
                                                      @RequestBody ReportBody body, HttpServletRequest request) {
        if (!terminalId.matches("[A-Za-z0-9]{1,8}") || body == null || body.lines() == null) {
            throw new IllegalArgumentException("reporte invalido");
        }
        if (!callers.isTerminal(request, terminalId)) {
            // Una terminal solo sube su propio journal: el id de la ruta es el de su certificado (ADR 0018).
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", "prohibido"));
        }
        TerminalReport report = new TerminalReport(terminalId, day, body.lines());
        if (!store.saveReport(report)) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", "reporte_distinto_ya_cargado"));
        }
        return ResponseEntity.ok(Map.of("fingerprint", report.fingerprint()));
    }

    @PostMapping("/internal/v1/clearing/{day}/run")
    public ResponseEntity<Ports.RunSummary> run(@PathVariable LocalDate day, HttpServletRequest request) {
        if (!callers.isService(request, OPS)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        Ports.RunSummary run = clearing.run(day);
        List<ReconException> exceptions = store.exceptionsOf(day);
        metrics.record(run, exceptions);
        terminals.afterRun(day, exceptions); // D6 (ADR 0030)
        return ResponseEntity.ok(run);
    }

    @GetMapping("/internal/v1/clearing/{day}")
    public ResponseEntity<DayView> day(@PathVariable LocalDate day, HttpServletRequest request) {
        if (!callers.isService(request, OPS)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        return store.runOf(day).map(r -> ResponseEntity.ok(new DayView(r, store.exceptionsOf(day))))
                .orElse(ResponseEntity.notFound().build());
    }

    // ------------------------------------------------------------------ terminales (ADR 0030, solo svc/ops)

    record TerminalView(String terminalId, String status, List<String> reasons, String source, String at) {
    }

    @GetMapping("/internal/v1/terminals/{terminalId}")
    public ResponseEntity<TerminalView> terminal(@PathVariable String terminalId, HttpServletRequest request) {
        if (!callers.isService(request, OPS)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        requireTerminalId(terminalId);
        var last = terminals.status(terminalId);
        return ResponseEntity.ok(new TerminalView(terminalId, terminals.current(terminalId).name(),
                last.map(e -> e.reasons()).orElse(List.of()), last.map(e -> e.source()).orElse(null),
                last.map(e -> e.at().toString()).orElse(null)));
    }

    @PostMapping("/internal/v1/terminals/{terminalId}/quarantine")
    public ResponseEntity<Map<String, String>> quarantine(@PathVariable String terminalId, HttpServletRequest request) {
        return terminalAction(terminalId, request, () -> terminals.quarantine(terminalId));
    }

    @PostMapping("/internal/v1/terminals/{terminalId}/release")
    public ResponseEntity<Map<String, String>> release(@PathVariable String terminalId, HttpServletRequest request) {
        return terminalAction(terminalId, request, () -> terminals.release(terminalId));
    }

    private ResponseEntity<Map<String, String>> terminalAction(String terminalId, HttpServletRequest request,
                                                               java.util.function.Supplier<ReconTerminalGuard.Outcome> action) {
        if (!callers.isService(request, OPS)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", "prohibido"));
        }
        requireTerminalId(terminalId);
        return switch (action.get()) {
            case APPLIED -> ResponseEntity.ok(Map.of("status", terminals.current(terminalId).name()));
            case NOT_ALLOWED -> ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", "transicion_invalida"));
            case NOT_PUBLISHED -> ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("error", "no_disponible"));
        };
    }

    private static void requireTerminalId(String terminalId) {
        if (!terminalId.matches("[A-Za-z0-9]{1,8}")) {
            throw new IllegalArgumentException("terminal invalida");
        }
    }

    @ExceptionHandler({IllegalArgumentException.class,
            org.springframework.http.converter.HttpMessageNotReadableException.class,
            org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class})
    ResponseEntity<Map<String, String>> badRequest() {
        return ResponseEntity.badRequest().body(Map.of("error", "solicitud_invalida"));
    }
}
