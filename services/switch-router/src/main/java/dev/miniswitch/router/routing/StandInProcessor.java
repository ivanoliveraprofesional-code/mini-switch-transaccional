package dev.miniswitch.router.routing;

import dev.miniswitch.common.auth.AuthorizationRequest;
import dev.miniswitch.common.auth.TransactionType;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.LocalDate;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Stand-in processing (STIP, arquitectura §3.7, spec M2): el router aprueba en nombre de un emisor que no responde,
 * con limites reducidos, y despues le manda un advice 0120.
 *
 * <p>Politica (seguridad antes que disponibilidad):
 * <ul>
 *   <li>Nunca con PIN: sin el emisor no hay PVV para verificarlo (propuesta A). Un retiro con PIN y el emisor caido
 *       recibe 91 (y el gateway reversa).</li>
 *   <li>Nunca consultas de saldo (no hay saldo que informar) ni importes no positivos.</li>
 *   <li>Por operacion: hasta {@code perTransactionLimit}; por tarjeta y dia: hasta {@code dailyLimit}.</li>
 * </ul>
 * El acumulado diario vive en memoria de la instancia: con varias instancias del router el limite efectivo es
 * {@code dailyLimit x instancias} (pendiente: contador compartido).
 */
public final class StandInProcessor {

    public enum Decision { APPROVED, DECLINED_PIN, DECLINED_TYPE, DECLINED_LIMIT, DISABLED }

    public record Result(Decision decision, String authorizationId) {
        public boolean approved() {
            return decision == Decision.APPROVED;
        }
    }

    private static final char[] ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789".toCharArray();

    private final boolean enabled;
    private final long perTransactionLimit;
    private final long dailyLimit;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Long> usedToday = new ConcurrentHashMap<>();

    public StandInProcessor(boolean enabled, long perTransactionLimit, long dailyLimit, Clock clock) {
        this.enabled = enabled;
        this.perTransactionLimit = perTransactionLimit;
        this.dailyLimit = dailyLimit;
        this.clock = clock;
    }

    public static StandInProcessor disabled() {
        return new StandInProcessor(false, 0, 0, Clock.systemUTC());
    }

    /** Decide y, si aprueba, reserva el importe en el acumulado diario de la tarjeta. */
    public Result decide(AuthorizationRequest req) {
        if (!enabled) {
            return new Result(Decision.DISABLED, null);
        }
        if (req.pinBlockUnderZpk() != null) {
            return new Result(Decision.DECLINED_PIN, null);
        }
        long amount = req.amount().minorUnits();
        if (req.transactionType() == TransactionType.BALANCE_INQUIRY || amount <= 0) {
            return new Result(Decision.DECLINED_TYPE, null);
        }
        if (amount > perTransactionLimit) {
            return new Result(Decision.DECLINED_LIMIT, null);
        }
        String key = req.panToken().value() + "|" + LocalDate.now(clock);
        boolean[] ok = {false};
        usedToday.compute(key, (k, used) -> {
            long current = used == null ? 0 : used;
            if (Math.addExact(current, amount) <= dailyLimit) {
                ok[0] = true;
                return current + amount;
            }
            return current;
        });
        if (!ok[0]) {
            return new Result(Decision.DECLINED_LIMIT, null);
        }
        return new Result(Decision.APPROVED, authorizationId());
    }

    /** Devuelve el importe al acumulado (el advice no se pudo guardar y la aprobacion se anula). */
    public void undo(AuthorizationRequest req) {
        usedToday.computeIfPresent(req.panToken().value() + "|" + LocalDate.now(clock),
                (k, used) -> Math.max(0, used - req.amount().minorUnits()));
    }

    /** Codigo de autorizacion de STIP: empieza con S para distinguirlo en conciliacion. */
    private String authorizationId() {
        char[] id = new char[6];
        id[0] = 'S';
        for (int i = 1; i < id.length; i++) {
            id[i] = ALPHABET[random.nextInt(ALPHABET.length)];
        }
        return new String(id);
    }

    Optional<Long> used(String token) {
        return Optional.ofNullable(usedToday.get(token + "|" + LocalDate.now(clock)));
    }
}
