package dev.miniswitch.issuer.domain;

import dev.miniswitch.common.auth.AuthorizationRequest;
import dev.miniswitch.common.auth.AuthorizationResponse;
import dev.miniswitch.common.auth.IdempotencyKey;
import dev.miniswitch.common.auth.TransactionType;
import dev.miniswitch.common.iso.ResponseCode;
import dev.miniswitch.issuer.ledger.Journal;
import dev.miniswitch.issuer.ledger.PostedJournal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Casos de uso del emisor: autorizacion (spec M1) y reverso (spec M2).
 *
 * <p>Se corresponde con {@code Switch.authorize} y {@code Switch.reverse} del modelo Lean
 * (formal/Switch/Authorizer.lean): mismo orden de chequeos y mismos efectos. Los tests basados en modelo comparan
 * ambos.
 *
 * <p>Autorizacion:
 * <ol>
 *   <li>Idempotencia: clave ya procesada → respuesta guardada (misma huella) o 94 (colision), sin efecto.</li>
 *   <li>13 importe invalido → 14 tarjeta inexistente → 57 tarjeta/cuenta bloqueada o moneda distinta
 *       → 61 limite diario → 51 fondos insuficientes → 00 con hold.</li>
 * </ol>
 * Reverso: idempotencia por su propia clave → lapida si la original no llego → liberacion del hold si la original
 * fue aprobada con la misma huella → si no, sin efecto. Siempre 00 (advice).
 */
public final class AuthorizationEngine {

    private static final Logger log = LoggerFactory.getLogger(AuthorizationEngine.class);
    private static final char[] AUTH_ID_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789".toCharArray();
    /** Campo 38 del acuse de un reverso (no es una autorizacion nueva). */
    static final String REVERSAL_ACK_ID = "000000";

    /** Que hizo un reverso: para metricas y conciliacion. */
    public enum ReversalEffect { RELEASED, TOMBSTONE, NO_EFFECT, DUPLICATE, COLLISION }

    public record ReversalResult(AuthorizationResponse response, ReversalEffect effect) {
    }

    private record Decision(AuthorizationResponse response, UUID holdId) {
        static Decision of(AuthorizationResponse response) {
            return new Decision(response, null);
        }
    }

    private final IssuerStore store;
    private final TransactionRunner tx;
    private final Clock clock;
    private final Supplier<String> authorizationIds;

    public AuthorizationEngine(IssuerStore store, TransactionRunner tx, Clock clock) {
        this(store, tx, clock, randomAuthorizationIds());
    }

    public AuthorizationEngine(IssuerStore store, TransactionRunner tx, Clock clock, Supplier<String> authorizationIds) {
        this.store = store;
        this.tx = tx;
        this.clock = clock;
        this.authorizationIds = authorizationIds;
    }

    // ------------------------------------------------------------------------------------------- autorizacion

    public AuthorizationResponse authorize(AuthorizationRequest req) {
        if (req.isReversal()) {
            throw new IllegalArgumentException("un reverso se procesa con reverse(): " + req.mti());
        }
        return tx.inTransaction(() -> process(req));
    }

    private AuthorizationResponse process(AuthorizationRequest req) {
        IdempotencyKey key = req.idempotencyKey();
        String fingerprint = req.fingerprint();
        IssuerStore.ClaimResult claim = store.claim(key, fingerprint, req.rrn());
        if (claim instanceof IssuerStore.AlreadyProcessed done) {
            if (done.fingerprint().equals(fingerprint)) {
                log.info("duplicado {}: se reenvia la respuesta original {}", key, done.response().responseCode().code());
                return done.response();
            }
            log.warn("colision de clave de idempotencia {} con distinto contenido: 94 sin efecto", key);
            return AuthorizationResponse.declined(ResponseCode.DUPLICATE_TRANSMISSION, req);
        }
        Decision decision = decide(req);
        store.complete(key, decision.response(), decision.holdId());
        log.info("autorizacion {} rrn={} -> {}", key, req.rrn(), decision.response().responseCode().code());
        return decision.response();
    }

    private Decision decide(AuthorizationRequest req) {
        TransactionType type = req.transactionType();
        long amount = req.amount().minorUnits();
        if (type != TransactionType.BALANCE_INQUIRY && amount <= 0) {
            return Decision.of(AuthorizationResponse.declined(ResponseCode.INVALID_AMOUNT, req));
        }
        var found = store.lockCardAccount(req.panToken().value());
        if (found.isEmpty()) {
            return Decision.of(AuthorizationResponse.declined(ResponseCode.INVALID_CARD, req));
        }
        CardAccount ca = found.get();
        if (!ca.cardActive() || !ca.accountActive() || !ca.currency().equals(req.amount().currency())) {
            return Decision.of(AuthorizationResponse.declined(ResponseCode.TRANSACTION_NOT_PERMITTED, req));
        }
        long available = store.availableBalance(ca.accountId());
        if (type == TransactionType.BALANCE_INQUIRY) {
            return Decision.of(approved(req, available));
        }

        LocalDate businessDate = LocalDate.now(clock);
        long used = store.usedToday(ca.accountId(), businessDate);
        if (Math.addExact(used, amount) > ca.dailyLimit()) {
            return Decision.of(AuthorizationResponse.declined(ResponseCode.EXCEEDS_WITHDRAWAL_LIMIT, req));
        }
        if (Math.addExact(available, ca.overdraftLimit()) < amount) {
            return Decision.of(AuthorizationResponse.declined(ResponseCode.INSUFFICIENT_FUNDS, req));
        }

        Instant now = clock.instant();
        PostedJournal posted = store.append(Journal.hold(ca.accountId(), amount, req.rrn(), businessDate, now));
        Hold hold = new Hold(UUID.randomUUID(), ca.accountId(), amount, businessDate, req.rrn(),
                req.terminalId(), req.stan(), posted.journal().journalId(), now);
        store.createHold(hold);

        AuthorizationResponse response = approved(req, available - amount);
        Map<String, Object> payload = holdPayload(hold, req, posted);
        payload.put("authorizationId", response.authorizationId());
        store.enqueue(new OutboxEvent(UUID.randomUUID(), ca.accountId(), "HoldPlaced", payload, now));
        return new Decision(response, hold.holdId());
    }

    // ------------------------------------------------------------------------------------------- reverso (M2)

    /** Procesa un 0400/0420 (spec M2). Siempre en su propia transaccion. */
    public ReversalResult reverse(AuthorizationRequest rev) {
        if (!rev.isReversal()) {
            throw new IllegalArgumentException("no es un reverso: " + rev.mti());
        }
        return tx.inTransaction(() -> processReversal(rev));
    }

    private ReversalResult processReversal(AuthorizationRequest rev) {
        AuthorizationRequest original = rev.asOriginal();
        String fingerprint = original.fingerprint();
        IdempotencyKey key = rev.idempotencyKey();

        // 1. Idempotencia del propio reverso (los reintentos 0421 del SAF llegan aca).
        IssuerStore.ClaimResult claim = store.claim(key, fingerprint, rev.rrn());
        if (claim instanceof IssuerStore.AlreadyProcessed done) {
            if (done.fingerprint().equals(fingerprint)) {
                log.info("reverso duplicado {}: se reenvia el acuse", key);
                return new ReversalResult(done.response(), ReversalEffect.DUPLICATE);
            }
            log.warn("colision de clave de reverso {} con distinto contenido: 94 sin efecto", key);
            return new ReversalResult(AuthorizationResponse.declined(ResponseCode.DUPLICATE_TRANSMISSION, rev),
                    ReversalEffect.COLLISION);
        }

        // 2. Original no procesada -> lapida. 3. Aprobada, misma huella, hold activo -> liberar. 4. Si no, nada.
        IdempotencyKey originalKey = original.idempotencyKey();
        IssuerStore.OriginalLookup lookup = store.tombstoneOrFind(originalKey, fingerprint, rev.rrn(),
                AuthorizationResponse.declined(ResponseCode.INVALID_TRANSACTION, original));
        ReversalEffect effect = switch (lookup) {
            case IssuerStore.Tombstoned t -> {
                log.warn("reverso {} antes que su original: lapida, la original tardia se rechaza con 12", key);
                yield ReversalEffect.TOMBSTONE;
            }
            case IssuerStore.OriginalFound o -> {
                if (o.responseCode().isApproved() && o.fingerprint().equals(fingerprint) && o.holdId().isPresent()) {
                    Optional<Hold> hold = store.lockActiveHold(o.holdId().get());
                    if (hold.isPresent()) {
                        release(hold.get(), rev);
                        yield ReversalEffect.RELEASED;
                    }
                }
                if (!o.fingerprint().equals(fingerprint)) {
                    log.warn("reverso {} con datos distintos a la original: sin efecto (conciliacion)", key);
                }
                yield ReversalEffect.NO_EFFECT;
            }
        };
        AuthorizationResponse ack = new AuthorizationResponse(ResponseCode.APPROVED, REVERSAL_ACK_ID, rev.rrn(),
                rev.stan(), null, false);
        store.complete(key, ack);
        log.info("reverso {} rrn={} -> {}", key, rev.rrn(), effect);
        return new ReversalResult(ack, effect);
    }

    private void release(Hold hold, AuthorizationRequest rev) {
        Instant now = clock.instant();
        PostedJournal posted = store.append(Journal.holdRelease(hold.accountId(), hold.amount(), rev.rrn(),
                LocalDate.now(clock), now));
        store.markHoldReleased(hold.holdId());
        Map<String, Object> payload = holdPayload(hold, rev, posted);
        store.enqueue(new OutboxEvent(UUID.randomUUID(), hold.accountId(), "HoldReleased", payload, now));
    }

    private static Map<String, Object> holdPayload(Hold hold, AuthorizationRequest req, PostedJournal posted) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("holdId", hold.holdId().toString());
        payload.put("accountId", hold.accountId());
        payload.put("panToken", req.panToken().value());
        payload.put("amount", hold.amount());
        payload.put("currency", req.amount().currency());
        payload.put("rrn", req.rrn());
        payload.put("terminalId", req.terminalId());
        payload.put("stan", req.stan());
        payload.put("journalSeq", posted.seq());
        payload.put("businessDate", hold.businessDate().toString());
        return payload;
    }

    private AuthorizationResponse approved(AuthorizationRequest req, long availableAfter) {
        return new AuthorizationResponse(ResponseCode.APPROVED, authorizationIds.get(), req.rrn(), req.stan(),
                availableAfter, false);
    }

    private static Supplier<String> randomAuthorizationIds() {
        SecureRandom random = new SecureRandom();
        return () -> {
            char[] id = new char[6];
            for (int i = 0; i < id.length; i++) {
                id[i] = AUTH_ID_ALPHABET[random.nextInt(AUTH_ID_ALPHABET.length)];
            }
            return new String(id);
        };
    }
}
