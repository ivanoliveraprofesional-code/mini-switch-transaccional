package dev.miniswitch.load;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Resultados de una corrida de carga: latencia de cada operacion vista por la terminal, codigos de respuesta y los RRN
 * que recibieron 91 (para el invariante I4). Seguro entre hilos.
 */
public final class LoadStats {

    /** Codigos que la carga no deberia ver sin una falla inyectada (spec M4: tope 0,1 %). */
    public static final java.util.Set<String> UNEXPECTED = java.util.Set.of("91", "96", "IO");

    private final ConcurrentLinkedQueue<long[]> chunks = new ConcurrentLinkedQueue<>();
    private final Map<String, LongAdder> codes = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<String> rrns91 = new ConcurrentLinkedQueue<>();
    private final AtomicLong first = new AtomicLong(Long.MAX_VALUE);
    private final AtomicLong last = new AtomicLong();

    /** Buffer de latencias por hilo (sin contencion); se vuelca al cerrar. */
    public final class Recorder implements AutoCloseable {
        private long[] buf = new long[4096];
        private int n;

        public void record(String code, long millis, String rrn, long endNanos) {
            if (n == buf.length) {
                buf = Arrays.copyOf(buf, n * 2);
            }
            buf[n++] = millis;
            codes.computeIfAbsent(code, k -> new LongAdder()).increment();
            if ("91".equals(code) && rrn != null) {
                rrns91.add(rrn);
            }
            first.accumulateAndGet(endNanos, Math::min);
            last.accumulateAndGet(endNanos, Math::max);
        }

        @Override
        public void close() {
            chunks.add(Arrays.copyOf(buf, n));
        }
    }

    public Recorder recorder() {
        return new Recorder();
    }

    public record Summary(long operations, double seconds, double tps, long p50, long p95, long p99, long max,
                          Map<String, Long> codes, long unexpected, double unexpectedRate, List<String> rrnsWith91) {
    }

    public Summary summary() {
        long total = chunks.stream().mapToLong(c -> c.length).sum();
        long[] all = new long[(int) total];
        int i = 0;
        for (long[] c : chunks) {
            System.arraycopy(c, 0, all, i, c.length);
            i += c.length;
        }
        Arrays.sort(all);
        double seconds = total < 2 ? 0 : (last.get() - first.get()) / 1e9;
        Map<String, Long> byCode = new TreeMap<>();
        codes.forEach((k, v) -> byCode.put(k, v.sum()));
        long unexpected = byCode.entrySet().stream().filter(e -> UNEXPECTED.contains(e.getKey()))
                .mapToLong(Map.Entry::getValue).sum();
        List<String> rrns = new ArrayList<>(rrns91);
        Collections.sort(rrns);
        return new Summary(total, seconds, seconds == 0 ? 0 : total / seconds, pct(all, 50), pct(all, 95),
                pct(all, 99), all.length == 0 ? 0 : all[all.length - 1], byCode, unexpected,
                total == 0 ? 0 : (double) unexpected / total, rrns);
    }

    static long pct(long[] sorted, int p) {
        if (sorted.length == 0) {
            return 0;
        }
        int idx = (int) Math.ceil(p / 100.0 * sorted.length) - 1;
        return sorted[Math.max(0, Math.min(idx, sorted.length - 1))];
    }
}
