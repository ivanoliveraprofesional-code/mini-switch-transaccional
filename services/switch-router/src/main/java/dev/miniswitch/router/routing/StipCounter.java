package dev.miniswitch.router.routing;

import java.time.LocalDate;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Acumulado diario de STIP por tarjeta (ADR 0027). En produccion es compartido entre instancias del router
 * ({@code JdbcStipCounter}); la version en memoria es solo para desarrollo y tests.
 *
 * <p>Una excepcion de cualquiera de los dos metodos significa "no se pudo registrar": quien llama falla cerrado.
 */
public interface StipCounter {

    /** Suma {@code amount} al acumulado del dia si el total no supera {@code dailyLimit}; si no, no cambia nada. */
    boolean tryReserve(String panToken, LocalDate day, long amount, long dailyLimit);

    /** Devuelve una reserva (el advice no se pudo guardar). Nunca deja el acumulado negativo. */
    void release(String panToken, LocalDate day, long amount);

    /** Solo una instancia: con varias, el limite efectivo se multiplica por la cantidad de instancias. */
    final class InMemory implements StipCounter {

        private final Map<String, Long> used = new ConcurrentHashMap<>();

        private static String key(String panToken, LocalDate day) {
            return panToken + "|" + day;
        }

        @Override
        public boolean tryReserve(String panToken, LocalDate day, long amount, long dailyLimit) {
            boolean[] ok = {false};
            used.compute(key(panToken, day), (k, current) -> {
                long c = current == null ? 0 : current;
                if (Math.addExact(c, amount) <= dailyLimit) {
                    ok[0] = true;
                    return c + amount;
                }
                return current;
            });
            return ok[0];
        }

        @Override
        public void release(String panToken, LocalDate day, long amount) {
            used.computeIfPresent(key(panToken, day), (k, c) -> Math.max(0, c - amount));
        }

        /** Para tests. */
        public long used(String panToken, LocalDate day) {
            return used.getOrDefault(key(panToken, day), 0L);
        }
    }
}
