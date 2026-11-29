package dev.miniswitch.qr.domain;

import dev.miniswitch.qr.domain.QrStateMachine.Event;
import dev.miniswitch.qr.domain.QrStateMachine.Kind;
import dev.miniswitch.qr.domain.QrStateMachine.State;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.Tuple;
import net.jqwik.api.lifecycle.BeforeContainer;
import net.jqwik.api.statistics.Statistics;
import org.junit.jupiter.api.Assumptions;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Test basado en modelo (Q13): {@link QrStateMachine} contra {@code Switch.Qr} (Lean, comando {@code QR} del
 * ejecutable). Para cada secuencia de eventos tienen que coincidir el estado final, que eventos se aceptaron y cuantas
 * veces se consumio el token. Los teoremas valen para el modelo; este test ata el Java al modelo.
 */
class QrLeanModelProperties {

    record Scenario(Kind kind, List<Event> events) {
    }

    private static Path modelExe;

    @BeforeContainer
    static void locateModel() {
        String dir = System.getProperty("lean.model.dir", "../../formal/.lake/build/bin");
        boolean windows = System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win");
        Path exe = Path.of(dir, windows ? "switch-model.exe" : "switch-model");
        if (!Files.isExecutable(exe) && Boolean.getBoolean("lean.model.required")) {
            throw new IllegalStateException("falta el modelo Lean: correr 'lake build' en formal/ (" + exe + ")");
        }
        modelExe = Files.isExecutable(exe) ? exe : null;
    }

    @Provide
    Arbitrary<List<Scenario>> batches() {
        Arbitrary<Event> any = Arbitraries.of(Event.values());
        // Sesgo hacia caminos validos: sin esto casi nunca se llega a DISPENSED o CREDITED.
        Arbitrary<Event> withdrawalPath = Arbitraries.of(Event.SCAN, Event.SCAN, Event.APPROVE, Event.DECLINE,
                Event.UNKNOWN, Event.DISPENSED, Event.NOT_DISPENSED, Event.PARTIALLY_DISPENSED, Event.EXPIRE);
        Arbitrary<Event> depositPath = Arbitraries.of(Event.SCAN, Event.SCAN, Event.COUNT, Event.VERIFY,
                Event.REJECT, Event.EXPIRE);
        Arbitrary<Scenario> withdrawal = Arbitraries.frequencyOf(Tuple.of(3, withdrawalPath), Tuple.of(1, any))
                .list().ofMaxSize(8).map(l -> new Scenario(Kind.WITHDRAWAL, l));
        Arbitrary<Scenario> deposit = Arbitraries.frequencyOf(Tuple.of(3, depositPath), Tuple.of(1, any))
                .list().ofMaxSize(8).map(l -> new Scenario(Kind.DEPOSIT, l));
        // Los estados profundos salen poco al azar (DISPENSED ~0,5 % de los escenarios): con una semilla mala la
        // corrida no llegaba a alguno y el chequeo de cobertura fallaba. Cada lote lleva ademas un camino fijo a cada
        // uno, asi Java y Lean se comparan en todos los estados en cada corrida, sin depender de la semilla.
        return Combinators.combine(withdrawal, deposit).as(List::of).list().ofSize(10)
                .map(pairs -> java.util.stream.Stream.concat(pairs.stream().flatMap(List::stream), ANCLAS.stream())
                        .toList());
    }

    static final List<Scenario> ANCLAS = List.of(
            new Scenario(Kind.WITHDRAWAL, List.of(Event.SCAN, Event.APPROVE)),
            new Scenario(Kind.WITHDRAWAL, List.of(Event.SCAN, Event.APPROVE, Event.DISPENSED)),
            new Scenario(Kind.WITHDRAWAL, List.of(Event.SCAN, Event.APPROVE, Event.NOT_DISPENSED)),
            new Scenario(Kind.WITHDRAWAL, List.of(Event.SCAN, Event.APPROVE, Event.PARTIALLY_DISPENSED)),
            new Scenario(Kind.WITHDRAWAL, List.of(Event.SCAN, Event.APPROVE, Event.PARTIALLY_DISPENSED,
                    Event.NOT_DISPENSED)),
            new Scenario(Kind.DEPOSIT, List.of(Event.SCAN, Event.COUNT, Event.PARTIALLY_DISPENSED)),
            new Scenario(Kind.WITHDRAWAL, List.of(Event.SCAN, Event.DECLINE)),
            new Scenario(Kind.DEPOSIT, List.of(Event.SCAN, Event.COUNT)),
            new Scenario(Kind.DEPOSIT, List.of(Event.SCAN, Event.COUNT, Event.VERIFY)),
            new Scenario(Kind.DEPOSIT, List.of(Event.SCAN, Event.COUNT, Event.REJECT)));

    @Property(tries = 50)
    void javaYLeanCoincidenEnEstadoEventosAceptadosYConsumoDelToken(@ForAll("batches") List<Scenario> batch)
            throws Exception {
        Assumptions.assumeTrue(modelExe != null, "modelo Lean no compilado: se omite");
        List<String> java = batch.stream().map(QrLeanModelProperties::runJava).toList();
        List<String> lean = runLean(batch);
        assertThat(java).as("Java vs Lean para %s", batch).isEqualTo(lean);
        for (String line : java) {
            Statistics.label("estado final").collect(line.split(" ")[1]);
        }
        Statistics.label("estado final").coverage(c -> {
            for (State s : State.values()) {
                c.check(s.name()).count((Integer n) -> n > 0);
            }
        });
    }

    static String runJava(Scenario s) {
        State state = State.CREATED;
        StringBuilder bits = new StringBuilder();
        int scans = 0;
        for (Event e : s.events()) {
            var next = QrStateMachine.next(s.kind(), state, e);
            bits.append(next.isPresent() ? '1' : '0');
            if (next.isPresent() && e == Event.SCAN) {
                scans++;
            }
            state = next.orElse(state);
        }
        assertThat(scans).as("teorema 4a en Java").isLessThanOrEqualTo(1);
        return "QRS " + state.name() + " " + (bits.isEmpty() ? "-" : bits) + " " + scans;
    }

    static String leanEvent(Event e) {
        return switch (e) {
            case SCAN -> "scan";
            case APPROVE -> "approve";
            case DECLINE -> "decline";
            case UNKNOWN -> "unknown";
            case DISPENSED -> "dispensed";
            case NOT_DISPENSED -> "notDispensed";
            case PARTIALLY_DISPENSED -> "partialDispensed";
            case COUNT -> "count";
            case VERIFY -> "verify";
            case REJECT -> "reject";
            case EXPIRE -> "expire";
        };
    }

    private static List<String> runLean(List<Scenario> batch) throws IOException, InterruptedException {
        Process p = new ProcessBuilder(modelExe.toString()).redirectErrorStream(true).start();
        try (Writer w = new OutputStreamWriter(p.getOutputStream(), StandardCharsets.US_ASCII)) {
            for (Scenario s : batch) {
                StringBuilder line = new StringBuilder("QR ").append(s.kind() == Kind.WITHDRAWAL ? "w" : "d");
                s.events().forEach(e -> line.append(' ').append(leanEvent(e)));
                w.write(line.append('\n').toString());
            }
        }
        List<String> out = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.US_ASCII))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.startsWith("QRS ")) {
                    out.add(line);
                } else if (line.startsWith("ERR")) {
                    throw new IllegalStateException("el modelo no entendio: " + line);
                }
            }
        }
        p.waitFor();
        return out;
    }
}
