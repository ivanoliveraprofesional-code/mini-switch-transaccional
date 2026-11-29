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

    /**
     * Capturas simultaneas (spec M4): cada hold se captura en su propia transaccion, como siempre; las de cuentas
     * distintas van a cadenas distintas (ADR 0033) y sus commits se agrupan. Las de una misma cuenta se serializan por
     * el lock de la cuenta. En serie, 3 900 holds tardaban mas que el deadline de la conciliacion (lo midio la carga).
     */
    public static final int DEFAULT_PARALLELISM = 16;

    /** Intentos por hold ante una falla transitoria de la base (lock o timeout). */
    static final int ATTEMPTS = 3;

    private final IssuerStore store;
    private final AuthorizationEngine engine;
    private final int parallelism;
    private final java.util.function.Predicate<RuntimeException> transientFailure;

    /** En serie (el store en memoria de los tests no es concurrente). */
    public ClearingService(IssuerStore store, AuthorizationEngine engine) {
        this(store, engine, 1);
    }

    public ClearingService(IssuerStore store, AuthorizationEngine engine, int parallelism) {
        this(store, engine, parallelism, e -> false);
    }

    /**
     * {@code transientFailure}: que falla de la base es transitoria (la decide el adaptador; el dominio no conoce
     * Spring). Un hold cuya transaccion falla asi se reintenta (la transaccion se deshizo entera y la captura es
     * idempotente, 8a): con el disco cargado, un commit lento (el lock de la cabeza de una cadena pasado el timeout de
     * la transaccion) tiraba la corrida entera (lo midio la carga despues de la saturacion).
     */
    public ClearingService(IssuerStore store, AuthorizationEngine engine, int parallelism,
                           java.util.function.Predicate<RuntimeException> transientFailure) {
        this.parallelism = Math.max(1, parallelism);
        this.store = store;
        this.engine = engine;
        this.transientFailure = transientFailure;
    }

    AuthorizationEngine.CaptureResult captureWithRetry(UUID id, LocalDate businessDate) throws InterruptedException {
        for (int attempt = 1; ; attempt++) {
            try {
                return engine.captureHold(id, businessDate);
            } catch (RuntimeException e) {
                if (attempt >= ATTEMPTS || !transientFailure.test(e)) {
                    throw e;
                }
                log.warn("captura del hold {}: falla transitoria (intento {} de {}), se reintenta: {}", id, attempt,
                        ATTEMPTS, e.getClass().getSimpleName());
                Thread.sleep(200L * attempt);
            }
        }
    }

    public Summary captureDay(LocalDate businessDate) {
        return captureDay(businessDate, java.util.Set.of());
    }

    /**
     * @param excluded "terminal/stan" de holds que no se capturan en esta corrida: extracciones QR sin confirmar o con
     *                 reverso pendiente (las informa qr-service). Capturarlas haria que su reverso ya no devuelva plata
     *                 (teorema 8c).
     */
    public Summary captureDay(LocalDate businessDate, java.util.Set<String> excluded) {
        List<UUID> ids = store.activeHoldsUpTo(businessDate, MAX_PER_RUN).stream()
                .filter(h -> !excluded.contains(ref(h.terminalId(), h.stan())))
                .map(Hold::holdId).toList();
        int captured = 0;
        int uncovered = 0;
        int already = 0;
        long capturedAmount = 0;
        long uncoveredAmount = 0;
        List<AuthorizationEngine.CaptureResult> results = new java.util.ArrayList<>(ids.size());
        java.util.concurrent.Semaphore slots = new java.util.concurrent.Semaphore(parallelism);
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            List<java.util.concurrent.Future<AuthorizationEngine.CaptureResult>> pending = new java.util.ArrayList<>();
            for (UUID id : ids) {
                pending.add(pool.submit(() -> {
                    slots.acquire();
                    try {
                        return captureWithRetry(id, businessDate);
                    } finally {
                        slots.release();
                    }
                }));
            }
            for (var f : pending) {
                results.add(f.get());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("captura interrumpida (lo capturado queda: se reanuda)", e);
        } catch (java.util.concurrent.ExecutionException e) {
            // lo capturado hasta aca queda (cada hold en su transaccion): la corrida se repite y sigue (idempotente)
            throw e.getCause() instanceof RuntimeException re ? re : new IllegalStateException(e.getCause());
        }
        for (var r : results) {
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

    public static String ref(String terminalId, String stan) {
        return terminalId.trim() + "/" + stan;
    }

    /** Purga de registros de idempotencia viejos (la base impone el minimo de 300 dias). */
    public long purgeProcessed(int retentionDays) {
        long n = store.purgeProcessed(retentionDays);
        log.info("purga de idempotencia: {} registros de mas de {} dias", n, retentionDays);
        return n;
    }
}
