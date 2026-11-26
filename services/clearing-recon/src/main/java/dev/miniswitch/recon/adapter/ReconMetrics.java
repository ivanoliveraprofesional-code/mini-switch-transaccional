package dev.miniswitch.recon.adapter;

import dev.miniswitch.recon.domain.Model.ReconException;
import dev.miniswitch.recon.domain.Ports;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.Tags;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

/**
 * Resultado de la ultima corrida como gauges (no contadores: repetir la corrida no tiene que inflar nada). Las alertas
 * de Prometheus disparan sobre {@code switch_recon_chain_valid == 0} y sobre excepciones de perdida o exposicion.
 */
public class ReconMetrics {

    private final MultiGauge exceptions;
    private final AtomicLong chainValid = new AtomicLong(1);
    private final AtomicLong captured = new AtomicLong();
    private final AtomicLong fileLines = new AtomicLong();

    public ReconMetrics(MeterRegistry meters) {
        this.exceptions = MultiGauge.builder("switch.recon.exceptions")
                .description("Excepciones de la ultima conciliacion, por tipo").register(meters);
        Gauge.builder("switch.recon.chain_valid", chainValid, AtomicLong::get)
                .description("1 si la cadena de hash del ledger verifico en la ultima corrida").register(meters);
        Gauge.builder("switch.recon.captured_holds", captured, AtomicLong::get).register(meters);
        Gauge.builder("switch.recon.clearing_file_lines", fileLines, AtomicLong::get).register(meters);
    }

    public void record(Ports.RunSummary run, List<ReconException> found) {
        chainValid.set(run.chainValid() ? 1 : 0);
        captured.set(run.capture().captured());
        fileLines.set(run.fileLines());
        Map<String, Long> byKind = found.stream().collect(Collectors.groupingBy(ReconException::kind,
                Collectors.counting()));
        exceptions.register(byKind.entrySet().stream()
                .map(e -> MultiGauge.Row.of(Tags.of("kind", e.getKey()), e.getValue()))
                .collect(Collectors.toList()), true);
    }
}
