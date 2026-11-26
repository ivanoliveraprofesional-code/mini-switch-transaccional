package dev.miniswitch.recon.adapter;

import dev.miniswitch.recon.domain.DailyClearing;
import dev.miniswitch.recon.domain.Model.ReconException;
import dev.miniswitch.recon.domain.Model.TerminalReport;
import dev.miniswitch.recon.domain.Ports;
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
 * API de la conciliacion. PENDIENTE (ADR 0018): las terminales suben su journal por mTLS con CN == terminal; hoy la
 * red interna es la unica barrera.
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

    public ReconController(DailyClearing clearing, Ports.ReconStore store, ReconMetrics metrics) {
        this.clearing = clearing;
        this.store = store;
        this.metrics = metrics;
    }

    @PutMapping("/v1/terminals/{terminalId}/journal/{day}")
    public ResponseEntity<Map<String, String>> report(@PathVariable String terminalId, @PathVariable LocalDate day,
                                                      @RequestBody ReportBody body) {
        if (!terminalId.matches("[A-Za-z0-9]{1,8}") || body == null || body.lines() == null) {
            throw new IllegalArgumentException("reporte invalido");
        }
        TerminalReport report = new TerminalReport(terminalId, day, body.lines());
        if (!store.saveReport(report)) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", "reporte_distinto_ya_cargado"));
        }
        return ResponseEntity.ok(Map.of("fingerprint", report.fingerprint()));
    }

    @PostMapping("/internal/v1/clearing/{day}/run")
    public Ports.RunSummary run(@PathVariable LocalDate day) {
        Ports.RunSummary run = clearing.run(day);
        metrics.record(run, store.exceptionsOf(day));
        return run;
    }

    @GetMapping("/internal/v1/clearing/{day}")
    public ResponseEntity<DayView> day(@PathVariable LocalDate day) {
        return store.runOf(day).map(r -> ResponseEntity.ok(new DayView(r, store.exceptionsOf(day))))
                .orElse(ResponseEntity.notFound().build());
    }

    @ExceptionHandler({IllegalArgumentException.class,
            org.springframework.http.converter.HttpMessageNotReadableException.class,
            org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class})
    ResponseEntity<Map<String, String>> badRequest() {
        return ResponseEntity.badRequest().body(Map.of("error", "solicitud_invalida"));
    }
}
