package dev.miniswitch.qr.domain;

import dev.miniswitch.qr.domain.QrStateMachine.Event;
import dev.miniswitch.qr.domain.QrStateMachine.State;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Persistencia de sesiones QR. Toda transicion es un compare-and-set sobre el estado (spec M3). */
public interface QrStore {

    /** Tarjeta virtual (token) de la wallet, si esta enrolada. */
    Optional<String> walletCard(String walletId);

    void create(QrSession session);

    Optional<QrSession> find(UUID id);

    /** STAN propio de qr-service: secuencia ciclica 000001..999999. */
    String nextStan();

    /**
     * Compare-and-set: escribe {@code updated} solo si la sesion sigue en {@code from} (y, si {@code notExpiredAt} no es
     * null, si todavia no vencio en ese instante). Registra el evento en el historial append-only.
     *
     * @return true si se aplico; false si otro proceso la movio antes (o vencio)
     */
    boolean transition(QrSession updated, State from, Event event, Instant now, Instant notExpiredAt);

    /** Encola un comando para el emisor (idempotente por sesion y tipo). Va en la misma transaccion que la transicion. */
    void enqueue(UUID sessionId, IssuerCommand.Type type, Instant now);

    /** Toma hasta {@code max} comandos vencidos y les da un lease (nadie mas los toma hasta {@code leaseUntil}). */
    List<IssuerCommand> leaseDue(Instant now, Instant leaseUntil, int max);

    void markDone(UUID commandId, String responseCode, Instant now);

    void reschedule(UUID commandId, Instant nextAttempt);

    /** Sesiones CREATED vencidas y SCANNED vencidas antes de {@code scannedCutoff} (las que no tienen efecto). */
    List<QrSession> expirable(Instant now, Instant scannedCutoff, int max);

    /** Sesiones en un estado (para la conciliacion de M5). */
    List<QrSession> inState(State state, int max);

    /** Sesiones con un reverso encolado que el emisor todavia no acuso (sus holds no se pueden capturar). */
    List<QrSession> withPendingReversal(int max);

    record IssuerCommand(UUID id, UUID sessionId, Type type, int attempts) {
        public enum Type { REVERSE, CREDIT }
    }
}
