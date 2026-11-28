package dev.miniswitch.load;

import dev.miniswitch.common.pan.Pan;
import dev.miniswitch.simulator.Terminal;
import dev.miniswitch.tls.TlsMaterial;
import tools.jackson.databind.ObjectMapper;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Generador de carga (spec M4, ADR 0031): {@code terminales} conexiones ISO 8583 sobre TLS 1.3, cada una con el
 * certificado de su terminal CARGAnnn y sus 10 tarjetas, en virtual threads. Lazo cerrado (cada terminal manda la
 * siguiente cuando recibe la respuesta); con {@code tps} > 0 se reparte ese ritmo entre las terminales.
 *
 * <pre>java ... LoadGenerator host puerto terminales segundos rampa_segundos dir_pki tps salida.json</pre>
 *
 * Mezcla: 85 % retiros con PIN de 1 a 20 pesos, 15 % consultas de saldo. Escribe el resumen (TPS, p50/p95/p99/max,
 * codigos, errores inesperados y los RRN con 91) y la meta del diseno al lado. No decide si pasa: eso lo hace la
 * etapa {@code carga} del pipeline junto con el verificador de invariantes.
 */
public final class LoadGenerator {

    /** Meta del diseno (arquitectura §1): se reporta, no corta (decision del humano). */
    static final double TARGET_TPS = 500;
    static final long TARGET_P99_MS = 300;

    private LoadGenerator() {
    }

    public static void main(String[] args) throws Exception {
        String host = arg(args, 0, "localhost");
        int port = Integer.parseInt(arg(args, 1, "8583"));
        int terminals = Integer.parseInt(arg(args, 2, "50"));
        Duration duration = Duration.ofSeconds(Long.parseLong(arg(args, 3, "120")));
        Duration ramp = Duration.ofSeconds(Long.parseLong(arg(args, 4, "20")));
        Path pki = Path.of(arg(args, 5, "deploy/compose/pki"));
        double tps = Double.parseDouble(arg(args, 6, "0"));
        Path out = Path.of(arg(args, 7, "target/pipeline/carga.json"));

        LoadStats stats = run(host, port, terminals, duration, ramp, id -> tls(pki, id), tps);
        LoadStats.Summary s = stats.summary();
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("terminales", terminals);
        report.put("duracionSegundos", duration.toSeconds());
        report.put("resumen", s);
        report.put("meta", Map.of("tps", TARGET_TPS, "p99Ms", TARGET_P99_MS,
                "tpsAlcanzado", s.tps() >= TARGET_TPS, "p99Alcanzado", s.p99() <= TARGET_P99_MS));
        Files.createDirectories(out.toAbsolutePath().getParent());
        new ObjectMapper().writerWithDefaultPrettyPrinter().writeValue(out.toFile(), report);
        System.out.printf("carga: %d operaciones en %.0f s = %.1f TPS (meta %.0f); p50 %d ms, p95 %d ms, p99 %d ms "
                        + "(meta %d), max %d ms; inesperados %d (%.3f %%); codigos %s%n",
                s.operations(), s.seconds(), s.tps(), TARGET_TPS, s.p50(), s.p95(), s.p99(), TARGET_P99_MS, s.max(),
                s.unexpected(), s.unexpectedRate() * 100, s.codes());
    }

    interface TlsFor {
        SSLContext of(String terminalId);
    }

    /** Corre la carga y devuelve las estadisticas (tambien lo usan los tests contra un gateway real). */
    public static LoadStats run(String host, int port, int terminals, Duration duration, Duration ramp, TlsFor tls,
                                double tps) throws InterruptedException {
        LoadStats stats = new LoadStats();
        long start = System.nanoTime();
        long end = start + ramp.toNanos() + duration.toNanos();
        long perTerminalIntervalNanos = tps > 0 ? (long) (terminals / tps * 1e9) : 0;
        List<Thread> threads = new ArrayList<>();
        for (int t = 1; t <= terminals; t++) {
            int terminal = t;
            long delay = terminals <= 1 ? 0 : ramp.toNanos() * (t - 1) / (terminals - 1);
            threads.add(Thread.ofVirtual().name("carga-" + t).start(() ->
                    drive(host, port, terminal, start + delay, end, tls, perTerminalIntervalNanos, stats)));
        }
        for (Thread th : threads) {
            th.join();
        }
        return stats;
    }

    private static void drive(String host, int port, int t, long startAt, long end, TlsFor tls, long interval,
                              LoadStats stats) {
        sleepUntil(startAt);
        String id = LoadCards.terminal(t);
        int stan = (int) (System.currentTimeMillis() / 1000 % 800_000) + 1 + t * 120;
        Clock clock = Clock.system(ZoneId.of("America/Argentina/Buenos_Aires"));
        int k = 0;
        try (LoadStats.Recorder rec = stats.recorder()) {
            Terminal term = null;
            while (System.nanoTime() < end) {
                long next = System.nanoTime() + interval;
                try {
                    if (term == null) {
                        term = new Terminal(id, host, port, 30_000, stan, clock, tls.of(id));
                    }
                    Pan pan = Pan.of(LoadCards.pan(LoadCards.cardOf(t, k++ % LoadCards.CARDS_PER_TERMINAL)));
                    Terminal.Result r = ThreadLocalRandom.current().nextInt(100) < 85
                            ? term.withdraw(pan, LoadCards.PIN.toCharArray(),
                                    100L * ThreadLocalRandom.current().nextInt(1, 21), "032")
                            : term.balanceInquiry(pan, LoadCards.PIN.toCharArray(), "032");
                    rec.record(r.responseCode(), r.millis(), r.rrn(), System.nanoTime());
                } catch (IOException e) {
                    rec.record("IO", 0, null, System.nanoTime());
                    closeQuietly(term);
                    term = null;
                    stan += 1_000; // nueva conexion, STAN nuevo: no se repite una clave de idempotencia
                }
                if (interval > 0) {
                    sleepUntil(next);
                }
            }
            closeQuietly(term);
        }
    }

    static SSLContext tls(Path pki, String terminalId) {
        Path dir = pki.resolve(terminalId);
        return TlsMaterial.load(dir.resolve("cert.pem"), dir.resolve("key.pem"), pki.resolve("ca/services-ca.crt"),
                null).sslContext(TlsMaterial.Trust.SERVICES);
    }

    private static void sleepUntil(long nanos) {
        long left;
        while ((left = nanos - System.nanoTime()) > 0) {
            try {
                Thread.sleep(Duration.ofNanos(left));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static void closeQuietly(Terminal t) {
        if (t != null) {
            try {
                t.close();
            } catch (IOException ignored) {
                // la conexion ya estaba rota
            }
        }
    }

    private static String arg(String[] a, int i, String def) {
        return a.length > i ? a[i] : def;
    }
}
