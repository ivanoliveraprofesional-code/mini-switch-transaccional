package dev.miniswitch.common.terminal;

import dev.miniswitch.common.terminal.TerminalStatus.Event;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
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
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Test basado en modelo (T1): {@link TerminalStatus} contra {@code Switch.Terminal} (Lean, comando {@code TERM} del
 * ejecutable). Para cada secuencia de eventos tienen que coincidir el estado final y que eventos se aceptaron. Los
 * teoremas 9a–9d valen para el modelo; este test ata el Java al modelo.
 */
class TerminalLeanModelProperties {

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

    /** Caminos fijos a cada estado y a los rechazos clave, para no depender de la semilla. */
    static final List<List<Event>> ANCLAS = List.of(
            List.of(),
            List.of(Event.QUARANTINE),
            List.of(Event.QUARANTINE, Event.RELEASE),
            List.of(Event.REVOKE),
            List.of(Event.QUARANTINE, Event.REVOKE, Event.RELEASE),
            List.of(Event.RELEASE),
            List.of(Event.REVOKE, Event.QUARANTINE, Event.REVOKE));

    @Provide
    Arbitrary<List<List<Event>>> batches() {
        return Arbitraries.of(Event.values()).list().ofMaxSize(10).list().ofSize(30)
                .map(l -> Stream.concat(l.stream(), ANCLAS.stream()).toList());
    }

    @Property(tries = 50)
    void javaYLeanCoincidenEnEstadoYEventosAceptados(@ForAll("batches") List<List<Event>> batch) throws Exception {
        Assumptions.assumeTrue(modelExe != null, "modelo Lean no compilado: se omite");
        List<String> java = batch.stream().map(TerminalLeanModelProperties::runJava).toList();
        assertThat(java).as("Java vs Lean para %s", batch).isEqualTo(runLean(batch));
        java.forEach(l -> Statistics.label("estado final").collect(l.split(" ")[1]));
        Statistics.label("estado final").coverage(c -> {
            for (TerminalStatus s : TerminalStatus.values()) {
                c.check(s.name()).count((Integer n) -> n > 0);
            }
        });
    }

    /** Teorema 9a en Java, sin depender del modelo: de REVOKED no se sale con ningun evento. */
    @Property(tries = 200)
    void revokedEsAbsorbente(@ForAll("eventos") List<Event> eventos) {
        TerminalStatus s = TerminalStatus.REVOKED;
        for (Event e : eventos) {
            assertThat(s.next(e)).isEmpty();
        }
        assertThat(s.admits()).isFalse();
    }

    @Provide
    Arbitrary<List<Event>> eventos() {
        return Arbitraries.of(Event.values()).list().ofMaxSize(20);
    }

    static String runJava(List<Event> events) {
        TerminalStatus s = TerminalStatus.ACTIVE;
        StringBuilder bits = new StringBuilder();
        for (Event e : events) {
            var next = s.next(e);
            bits.append(next.isPresent() ? '1' : '0');
            s = next.orElse(s);
        }
        return "TRS " + s.name() + " " + (bits.isEmpty() ? "-" : bits);
    }

    static String leanEvent(Event e) {
        return switch (e) {
            case QUARANTINE -> "quarantine";
            case RELEASE -> "release";
            case REVOKE -> "revoke";
        };
    }

    private static List<String> runLean(List<List<Event>> batch) throws IOException, InterruptedException {
        Process p = new ProcessBuilder(modelExe.toString()).redirectErrorStream(true).start();
        try (Writer w = new OutputStreamWriter(p.getOutputStream(), StandardCharsets.US_ASCII)) {
            for (List<Event> s : batch) {
                StringBuilder line = new StringBuilder("TERM");
                s.forEach(e -> line.append(' ').append(leanEvent(e)));
                w.write(line.append('\n').toString());
            }
        }
        List<String> out = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.US_ASCII))) {
            String l;
            while ((l = r.readLine()) != null) {
                if (l.startsWith("TRS ")) {
                    out.add(l.trim());
                }
            }
        }
        assertThat(p.waitFor()).isZero();
        return out;
    }
}
