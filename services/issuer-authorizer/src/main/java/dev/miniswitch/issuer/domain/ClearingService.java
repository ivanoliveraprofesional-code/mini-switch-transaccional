package dev.miniswitch.issuer.domain;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Clearing diario del emisor (spec M5): captura todos los holds activos con fecha de negocio hasta D. Cada hold va en
 * su propia transaccion (un fallo no deshace los demas) y la operacion es idempotente: correrla dos veces el mismo dia
 * no captura nada nuevo.
 */
public final class ClearingService {

    private static final Logger log = LoggerFactory.getLogger(ClearingService.class);
    /** Tope por corrida: lo que quede se captura en la proxima (es idempotente). */
    static final int MAX_PER_RUN = 100_000;

    public record Summary(LocalDate businessDate, int captured, long capturedAmount, int uncovered,
                          long uncoveredAmount, int alreadyCaptured) {
    }

    private final IssuerStore store;
    private final AuthorizationEngine engine;

    public ClearingService(IssuerStore store, AuthorizationEngine engine) {
        this.store = store;
        this.engine = engine;
    }

    public Summary captureDay(LocalDate businessDate) {
        List<UUID> ids = store.activeHoldsUpTo(businessDate, MAX_PER_RUN);
        int captured = 0;
        int uncovered = 0;
        int already = 0;
        long capturedAmount = 0;
        long uncoveredAmount = 0;
        for (UUID id : ids) {
            var r = engine.captureHold(id, businessDate);
            switch (r.effect()) {
                case CAPTURED -> {
                    captured++;
                    capturedAmount = Math.addExact(capturedAmount, r.amount());
                }
                case UNCOVERED -> {
                    uncovered++;
                    uncoveredAmount = Math.addExact(uncoveredAmount, r.amount());
                }
                case ALREADY_CAPTURED -> already++;
                case NOT_FOUND -> {
                    // liberado por un reverso entre la lectura y la captura: nada que hacer
                }
            }
        }
        log.info("clearing {}: {} holds capturados ({}), {} sin cobertura de STIP ({})", businessDate, captured,
                capturedAmount, uncovered, uncoveredAmount);
        return new Summary(businessDate, captured, capturedAmount, uncovered, uncoveredAmount, already);
    }

    /** Purga de registros de idempotencia viejos (la base impone el minimo de 300 dias). */
    public long purgeProcessed(int retentionDays) {
        long n = store.purgeProcessed(retentionDays);
        log.info("purga de idempotencia: {} registros de mas de {} dias", n, retentionDays);
        return n;
    }
}
