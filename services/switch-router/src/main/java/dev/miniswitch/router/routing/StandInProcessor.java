package dev.miniswitch.router.routing;

import dev.miniswitch.common.auth.AuthorizationRequest;
import dev.miniswitch.common.auth.TransactionType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.LocalDate;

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
 * El acumulado diario es un {@link StipCounter}: en produccion compartido entre instancias (ADR 0027). Si no se puede
 * registrar el consumo, no se aprueba (falla cerrada).
 */
public final class StandInProcessor {

    private static final Logger log = LoggerFactory.getLogger(StandInProcessor.class);

    public enum Decision {
        APPROVED, DECLINED_PIN, DECLINED_TYPE, DECLINED_LIMIT, DECLINED_COUNTER_UNAVAILABLE, DISABLED
    }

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
    private final StipCounter counter;
    private final SecureRandom random = new SecureRandom();

    public StandInProcessor(boolean enabled, long perTransactionLimit, long dailyLimit, Clock clock,
                            StipCounter counter) {
        this.enabled = enabled;
        this.perTransactionLimit = perTransactionLimit;
        this.dailyLimit = dailyLimit;
        this.clock = clock;
        this.counter = counter;
    }

    /** Acumulado en memoria: una sola instancia (tests y desarrollo). */
    public StandInProcessor(boolean enabled, long perTransactionLimit, long dailyLimit, Clock clock) {
        this(enabled, perTransactionLimit, dailyLimit, clock, new StipCounter.InMemory());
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
        boolean reserved;
        try {
            reserved = counter.tryReserve(req.panToken().value(), LocalDate.now(clock), amount, dailyLimit);
        } catch (RuntimeException e) {
            log.error("STIP: no se pudo registrar el acumulado diario ({}): no se aprueba", e.getClass().getSimpleName());
            return new Result(Decision.DECLINED_COUNTER_UNAVAILABLE, null);
        }
        if (!reserved) {
            return new Result(Decision.DECLINED_LIMIT, null);
        }
        return new Result(Decision.APPROVED, authorizationId());
    }

    /** Devuelve el importe al acumulado (el advice no se pudo guardar y la aprobacion se anula). */
    public void undo(AuthorizationRequest req) {
        try {
            counter.release(req.panToken().value(), LocalDate.now(clock), req.amount().minorUnits());
        } catch (RuntimeException e) {
            // Del lado conservador: el importe queda consumido hasta el dia siguiente.
            log.error("STIP: no se pudo devolver la reserva ({}): queda consumida", e.getClass().getSimpleName());
        }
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
}
