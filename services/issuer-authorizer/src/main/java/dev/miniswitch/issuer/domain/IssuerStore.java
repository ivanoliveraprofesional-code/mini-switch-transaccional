package dev.miniswitch.issuer.domain;

import dev.miniswitch.common.auth.AuthorizationResponse;
import dev.miniswitch.common.auth.IdempotencyKey;
import dev.miniswitch.common.iso.ResponseCode;
import dev.miniswitch.issuer.ledger.Journal;
import dev.miniswitch.issuer.ledger.PostedJournal;

import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;

/**
 * Puerto de persistencia del emisor. Todas las operaciones se ejecutan dentro de la transaccion
 * abierta por {@link TransactionRunner}. Orden de locks (evita deadlocks):
 * fila de idempotencia del reverso -> fila de idempotencia de la original -> cuenta -> cabeza de la cadena de hash.
 */
public interface IssuerStore {

    sealed interface ClaimResult permits Claimed, AlreadyProcessed {
    }

    /** La clave no existia: queda reservada por esta transaccion. */
    record Claimed() implements ClaimResult {
    }

    /** La clave ya fue procesada (y comprometida) por otra transaccion. */
    record AlreadyProcessed(String fingerprint, AuthorizationResponse response) implements ClaimResult {
    }

    /** Lo que encuentra un reverso al buscar su original. */
    sealed interface OriginalLookup permits Inserted, OriginalFound {
    }

    /** La original no se habia procesado: quedo registrada con 12 (lapida) y la huella del reverso. */
    record Inserted() implements OriginalLookup {
    }

    /** La original ya estaba procesada (si estaba en vuelo, se espero a que termine). */
    record OriginalFound(String fingerprint, ResponseCode responseCode, Optional<UUID> holdId)
            implements OriginalLookup {
    }

    /**
     * Reserva la clave de idempotencia. Si otra transaccion concurrente la reservo, espera a que
     * termine (unique constraint) y devuelve lo que guardo.
     */
    ClaimResult claim(IdempotencyKey key, String fingerprint, String rrn);

    /** Guarda la respuesta definitiva de una clave reservada y, si la hubo, el hold que genero. */
    void complete(IdempotencyKey key, AuthorizationResponse response, UUID holdId);

    default void complete(IdempotencyKey key, AuthorizationResponse response) {
        complete(key, response, null);
    }

    /**
     * Para un reverso o un advice: si la original no existe, la registra ya completada con {@code tombstone} (12 para
     * la lapida de un reverso, la aprobacion de STIP para un advice) y la huella dada; si existe (o estaba en vuelo y
     * termino), devuelve lo que se guardo.
     */
    OriginalLookup insertOriginalOrFind(IdempotencyKey originalKey, String fingerprint, String rrn,
                                   AuthorizationResponse tombstone);

    /** Bloquea la cuenta del hold y lo devuelve solo si sigue activo. */
    Optional<Hold> lockActiveHold(UUID holdId);

    /** ACTIVE -> RELEASED. Falla si el hold no estaba activo. */
    void markHoldReleased(UUID holdId);

    /** Reverso parcial: el hold queda activo con el importe dispensado (menor al actual). */
    void reduceHold(UUID holdId, long newAmount);

    /** Vincula a la fila de idempotencia de {@code key} el hold que se creo por ella (advice de STIP). */
    void linkHold(IdempotencyKey key, UUID holdId);

    /** Resultado de la verificacion de PIN: exito resetea el contador, fallo lo incrementa. */
    void recordPinResult(String panToken, boolean success);

    /**
     * PVV de la tarjeta SIN lock (fuera de la transaccion): para verificar el PIN contra el vault antes de abrirla
     * (spec M4). La decision se toma igual adentro, con la fila lockeada.
     */
    Optional<PinReference> pinReference(String panToken);

    /** Busca tarjeta + cuenta de cliente y bloquea la cuenta hasta el fin de la transaccion. */
    Optional<CardAccount> lockCardAccount(String panToken);

    /** Saldo disponible = suma de asientos de la cuenta (los holds ya estan descontados). */
    long availableBalance(String accountId);

    /** Consumo del dia de negocio: holds activos o capturados (los liberados no cuentan). */
    long usedToday(String accountId, LocalDate businessDate);

    /** Encadena y agrega el journal (append-only). */
    PostedJournal append(Journal journal);

    void createHold(Hold hold);

    void enqueue(OutboxEvent event);

    // ---------------------------------------------------------------- clearing (M5)

    /** Estado del hold (ACTIVE, RELEASED, CAPTURED) sin bloquear nada. */
    Optional<String> holdStatus(UUID holdId);

    /** Hold creado por la original con esa clave (via processed_message.hold_id). */
    Optional<UUID> holdIdOf(IdempotencyKey originalKey);

    /** Holds activos con fecha de negocio hasta {@code businessDate}, en orden de creacion (sin bloquear). */
    java.util.List<Hold> activeHoldsUpTo(LocalDate businessDate, int max);

    /** Exposicion por STIP de la cuenta: suma de holds forzados activos ({@code forcedFor} en Lean). */
    long forcedExposure(String accountId);

    /** ACTIVE -> CAPTURED, con el journal CAPTURE que lo liquida. Falla si el hold no estaba activo. */
    void markHoldCaptured(UUID holdId, UUID captureJournalId);

    /** Borra registros de idempotencia mas viejos que la retencion (minimo 300 dias: la clave usa MMDD). */
    long purgeProcessed(int retentionDays);
}
