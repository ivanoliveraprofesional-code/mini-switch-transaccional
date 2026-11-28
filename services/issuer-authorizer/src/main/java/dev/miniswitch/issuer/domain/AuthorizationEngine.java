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
 * Casos de uso del emisor: autorizacion (spec M1 + PIN), reverso total/parcial y advice de STIP (spec M2).
 *
 * <p>Se corresponde con {@code Switch.authorize}, {@code Switch.reverse} y {@code Switch.advise} del modelo Lean
 * (formal/Switch/Authorizer.lean): mismo orden de chequeos y mismos efectos. Los tests basados en modelo comparan
 * ambos.
 *
 * <p>Autorizacion: idempotencia → 13 importe → 14 tarjeta → 57 bloqueada/moneda → PIN (75 bloqueada por intentos,
 * 55 incorrecto, 96 si no se pudo verificar) → consulta de saldo → 61 limite → 51 fondos → 00 con hold.
 * <br>Reverso: idempotencia propia → lapida si la original no llego → liberacion (total o de la diferencia con lo
 * dispensado) si la original tiene hold activo y la misma huella → si no, sin efecto. Siempre 00.
 * <br>Advice 0120: idempotencia propia → hold forzado salvo que la original ya este aprobada o reversada. Siempre 00.
 */
public final class AuthorizationEngine {

    private static final Logger log = LoggerFactory.getLogger(AuthorizationEngine.class);
    private static final char[] AUTH_ID_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789".toCharArray(); // gitleaks:allow (alfabeto)
    /** Campo 38 del acuse de un reverso o advice (no es una autorizacion nueva). */
    static final String ACK_ID = "000000";

    /** Que hizo un reverso: para metricas y conciliacion. */
    public enum ReversalEffect { RELEASED, PARTIAL, TOMBSTONE, NO_EFFECT, DUPLICATE, COLLISION }

    /**
     * Por que un reverso no tuvo efecto (spec preparacion-m4). Solo observabilidad: el efecto (y el modelo Lean) es el
     * mismo {@code NO_EFFECT}; {@code FINGERPRINT_MISMATCH} es la senal de fraude o de terminal defectuosa.
     */
    public enum NoEffectCause { NONE, FINGERPRINT_MISMATCH, ORIGINAL_DECLINED, HOLD_NOT_ACTIVE, INVALID_REPLACEMENT }

    public record ReversalResult(AuthorizationResponse response, ReversalEffect effect, NoEffectCause cause) {
        public ReversalResult(AuthorizationResponse response, ReversalEffect effect) {
            this(response, effect, NoEffectCause.NONE);
        }
    }

    /** Que hizo un advice de STIP. */
    public enum AdviceEffect { FORCED_HOLD, ALREADY_DECIDED, NO_EFFECT, DUPLICATE, COLLISION }

    public record AdviceResult(AuthorizationResponse response, AdviceEffect effect) {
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
    private final PinVerification pins;

    public AuthorizationEngine(IssuerStore store, TransactionRunner tx, Clock clock) {
        this(store, tx, clock, randomAuthorizationIds(), PinVerification.UNAVAILABLE);
    }

    public AuthorizationEngine(IssuerStore store, TransactionRunner tx, Clock clock, Supplier<String> authorizationIds) {
        this(store, tx, clock, authorizationIds, PinVerification.UNAVAILABLE);
    }

    public AuthorizationEngine(IssuerStore store, TransactionRunner tx, Clock clock, Supplier<String> authorizationIds,
                               PinVerification pins) {
        this.store = store;
        this.tx = tx;
        this.clock = clock;
        this.authorizationIds = authorizationIds;
        this.pins = pins;
    }

    public AuthorizationEngine(IssuerStore store, TransactionRunner tx, Clock clock, PinVerification pins) {
        this(store, tx, clock, randomAuthorizationIds(), pins);
    }

    // ------------------------------------------------------------------------------------------- autorizacion

    public AuthorizationResponse authorize(AuthorizationRequest req) {
        if (req.isReversal() || req.isAdvice() || req.isCredit()) {
            throw new IllegalArgumentException("un reverso, advice o credito no se autoriza: " + req.mti());
        }
        // El PIN se verifica contra el vault ANTES de abrir la transaccion (spec M4): la llamada HTTP (~230 ms en el
        // Compose) no retiene la fila de idempotencia ni el lock de la cuenta. La decision se toma adentro, igual que
        // antes (orden de reglas, intentos, 75, 96): el resultado del vault es un dato, como en el modelo Lean.
        PinPrecheck pre = precheckPin(req);
        return tx.inTransaction(() -> process(req, pre));
    }

    /** Resultado del vault para el PVV vigente al verificar ({@code null}: no hubo verificacion previa). */
    private record PinPrecheck(String pvv, int pvki, PinVerification.Result result) {
    }

    private PinPrecheck precheckPin(AuthorizationRequest req) {
        if (req.pinBlockUnderZpk() == null) {
            return null;
        }
        return store.pinReference(req.panToken().value())
                .filter(ref -> !ref.blocked())
                .map(ref -> new PinPrecheck(ref.pvv(), ref.pvki(),
                        pins.verify(req.panToken().value(), req.pinBlockUnderZpk(), ref.pvv(), ref.pvki())))
                .orElse(null);
    }

    private AuthorizationResponse process(AuthorizationRequest req, PinPrecheck pre) {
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
        Decision decision = decide(req, pre);
        store.complete(key, decision.response(), decision.holdId());
        log.info("autorizacion {} rrn={} -> {}", key, req.rrn(), decision.response().responseCode().code());
        return decision.response();
    }

    private Decision decide(AuthorizationRequest req, PinPrecheck pre) {
        TransactionType type = req.transactionType();
        long amount = req.amount().minorUnits();
        if (type == TransactionType.DEPOSIT) {
            // Un deposito nunca se autoriza como 0200: el dinero entra solo verificado, por credit() (spec M3).
            return Decision.of(AuthorizationResponse.declined(ResponseCode.INVALID_TRANSACTION, req));
        }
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
        Optional<ResponseCode> pinFailure = checkPin(ca, req, pre);
        if (pinFailure.isPresent()) {
            return Decision.of(AuthorizationResponse.declined(pinFailure.get(), req));
        }
        long available = store.availableBalance(ca.accountId());
        if (type == TransactionType.BALANCE_INQUIRY) {
            return Decision.of(approved(req, available));
        }

        LocalDate businessDate = LocalDate.now(clock);
        long used = store.usedToday(ca.accountId(), businessDate);
        // used + amount > limite, sin desbordar (Lean usa Int: un importe enorme es 61, no una excepcion).
        // used y el limite son >= 0 y chicos; amount viene del mensaje y puede ser Long.MAX_VALUE.
        if (amount > Math.subtractExact(ca.dailyLimit(), used)) {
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

    /**
     * PIN (propuesta A). Solo si la tarjeta tiene PVV: bloqueada por intentos → 75; PIN ausente o incorrecto → suma un
     * intento (55, o 75 si llega al maximo); correcto → resetea el contador. Si el servicio del CDE no responde → 96:
     * nunca se aprueba sin verificar (seguridad antes que disponibilidad).
     */
    private Optional<ResponseCode> checkPin(CardAccount ca, AuthorizationRequest req, PinPrecheck pre) {
        PinReference ref = ca.pin().orElse(null);
        if (ref == null) {
            return Optional.empty();
        }
        if (ref.blocked()) {
            return Optional.of(ResponseCode.PIN_TRIES_EXCEEDED);
        }
        PinVerification.Result result;
        if (req.pinBlockUnderZpk() == null) {
            result = PinVerification.Result.MISMATCH;
        } else if (pre != null && pre.pvv().equals(ref.pvv()) && pre.pvki() == ref.pvki()) {
            result = pre.result(); // verificado afuera contra este mismo PVV
        } else {
            // sin verificacion previa o el PVV cambio en el medio (re-PIN): se verifica aca, como antes
            result = pins.verify(ca.panToken(), req.pinBlockUnderZpk(), ref.pvv(), ref.pvki());
        }
        return switch (result) {
            case MATCH -> {
                if (ref.failedTries() > 0) {
                    store.recordPinResult(ca.panToken(), true);
                }
                yield Optional.empty();
            }
            case MISMATCH -> {
                store.recordPinResult(ca.panToken(), false);
                boolean nowBlocked = ref.failedTries() + 1 >= PinReference.MAX_TRIES;
                log.warn("PIN incorrecto token={} intento {}{}", ca.panToken(), ref.failedTries() + 1,
                        nowBlocked ? ": tarjeta bloqueada para PIN" : "");
                yield Optional.of(nowBlocked ? ResponseCode.PIN_TRIES_EXCEEDED : ResponseCode.INCORRECT_PIN);
            }
            case UNAVAILABLE -> {
                log.error("verificacion de PIN no disponible: se rechaza con 96 (nunca se aprueba sin verificar)");
                yield Optional.of(ResponseCode.SYSTEM_MALFUNCTION);
            }
        };
    }

    // ------------------------------------------------------------------------------------------- reverso (M2)

    /** Procesa un 0400/0420 (spec M2), total o parcial (campo 95). Siempre en su propia transaccion. */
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

        // 2. Original no procesada -> lapida. 3. Misma huella y hold activo -> liberar (o la diferencia). 4. Nada.
        long keep = rev.replacementAmountMinor() == null ? 0 : rev.replacementAmountMinor();
        IssuerStore.OriginalLookup lookup = store.insertOriginalOrFind(original.idempotencyKey(), fingerprint,
                rev.rrn(), AuthorizationResponse.declined(ResponseCode.INVALID_TRANSACTION, original));
        NoEffectCause cause = NoEffectCause.NONE;
        ReversalEffect effect;
        switch (lookup) {
            case IssuerStore.Inserted t -> {
                log.warn("reverso {} antes que su original: lapida, la original tardia se rechaza con 12", key);
                effect = ReversalEffect.TOMBSTONE;
            }
            case IssuerStore.OriginalFound o -> {
                boolean sameData = o.fingerprint().equals(fingerprint);
                Optional<Hold> hold = sameData ? o.holdId().flatMap(store::lockActiveHold) : Optional.empty();
                if (hold.isPresent() && keep >= 0 && keep < hold.get().amount()) {
                    release(hold.get(), keep, rev);
                    effect = keep == 0 ? ReversalEffect.RELEASED : ReversalEffect.PARTIAL;
                } else {
                    effect = ReversalEffect.NO_EFFECT;
                    if (!sameData) {
                        cause = NoEffectCause.FINGERPRINT_MISMATCH;
                        log.warn("reverso {} con datos distintos a la original: sin efecto (conciliacion)", key);
                    } else if (o.holdId().isEmpty()) {
                        cause = NoEffectCause.ORIGINAL_DECLINED;
                    } else if (hold.isEmpty()) {
                        cause = NoEffectCause.HOLD_NOT_ACTIVE;
                    } else {
                        cause = NoEffectCause.INVALID_REPLACEMENT;
                    }
                }
            }
        }
        AuthorizationResponse ack = ack(rev);
        store.complete(key, ack);
        log.info("reverso {} rrn={} -> {}{}", key, rev.rrn(), effect,
                cause == NoEffectCause.NONE ? "" : " (" + cause + ")");
        return new ReversalResult(ack, effect, cause);
    }

    /** Libera {@code hold.amount - keep}: total si keep = 0, parcial si se dispenso una parte. */
    private void release(Hold hold, long keep, AuthorizationRequest rev) {
        Instant now = clock.instant();
        long released = hold.amount() - keep;
        PostedJournal posted = store.append(Journal.holdRelease(hold.accountId(), released, rev.rrn(),
                LocalDate.now(clock), now));
        if (keep == 0) {
            store.markHoldReleased(hold.holdId());
        } else {
            store.reduceHold(hold.holdId(), keep);
        }
        Map<String, Object> payload = holdPayload(hold, rev, posted);
        payload.put("releasedAmount", released);
        payload.put("remainingAmount", keep);
        store.enqueue(new OutboxEvent(UUID.randomUUID(), hold.accountId(), "HoldReleased", payload, now));
    }

    // ------------------------------------------------------------------------------------------- advice STIP (M2)

    /**
     * Advice 0120 (spec M2): el router aprobo en STIP con {@code standInAuthorizationId}. La red ya entrego el dinero,
     * asi que el emisor registra un hold <b>forzado</b> (sin limite ni fondos), salvo que la original ya este aprobada o
     * reversada. Si la original no llego, queda registrada como aprobada por STIP: un 0200 tardio recibe esa
     * respuesta sin un segundo debito.
     */
    public AdviceResult advise(AuthorizationRequest original, String standInAuthorizationId) {
        if (original.isReversal() || original.isAdvice()) {
            throw new IllegalArgumentException("el advice repite los datos del 0200: " + original.mti());
        }
        return tx.inTransaction(() -> processAdvice(original, standInAuthorizationId));
    }

    private AdviceResult processAdvice(AuthorizationRequest original, String standInAuthorizationId) {
        AuthorizationRequest advice = original.asAdvice();
        String fingerprint = original.fingerprint();
        IdempotencyKey key = advice.idempotencyKey();
        IssuerStore.ClaimResult claim = store.claim(key, fingerprint, advice.rrn());
        if (claim instanceof IssuerStore.AlreadyProcessed done) {
            if (done.fingerprint().equals(fingerprint)) {
                return new AdviceResult(done.response(), AdviceEffect.DUPLICATE);
            }
            log.warn("colision de clave de advice {} con distinto contenido: 94 sin efecto", key);
            return new AdviceResult(AuthorizationResponse.declined(ResponseCode.DUPLICATE_TRANSMISSION, advice),
                    AdviceEffect.COLLISION);
        }
        AdviceEffect effect = AdviceEffect.NO_EFFECT;
        long amount = original.amount().minorUnits();
        Optional<CardAccount> card = store.lockCardAccount(original.panToken().value());
        if (card.isPresent() && amount > 0) {
            AuthorizationResponse standIn = new AuthorizationResponse(ResponseCode.APPROVED, standInAuthorizationId,
                    original.rrn(), original.stan(), null, true);
            IssuerStore.OriginalLookup lookup = store.insertOriginalOrFind(original.idempotencyKey(), fingerprint,
                    original.rrn(), standIn);
            switch (lookup) {
                case IssuerStore.Inserted i -> {
                    forcedHold(card.get(), original);
                    effect = AdviceEffect.FORCED_HOLD;
                }
                case IssuerStore.OriginalFound o -> {
                    if (o.responseCode().isApproved() || o.responseCode() == ResponseCode.INVALID_TRANSACTION) {
                        effect = AdviceEffect.ALREADY_DECIDED; // ya aprobada por el emisor o reversada
                    } else {
                        // el emisor la habia rechazado tarde, pero la red ya entrego el dinero: hold forzado
                        forcedHold(card.get(), original);
                        effect = AdviceEffect.FORCED_HOLD;
                    }
                }
            }
        }
        AuthorizationResponse ack = ack(advice);
        store.complete(key, ack);
        log.info("advice STIP {} rrn={} -> {}", key, original.rrn(), effect);
        return new AdviceResult(ack, effect);
    }

    private void forcedHold(CardAccount ca, AuthorizationRequest original) {
        Instant now = clock.instant();
        LocalDate businessDate = LocalDate.now(clock);
        long amount = original.amount().minorUnits();
        PostedJournal posted = store.append(Journal.hold(ca.accountId(), amount, original.rrn(), businessDate, now));
        Hold hold = new Hold(UUID.randomUUID(), ca.accountId(), amount, businessDate, original.rrn(),
                original.terminalId(), original.stan(), posted.journal().journalId(), now, true);
        store.createHold(hold);
        store.linkHold(original.idempotencyKey(), hold.holdId());
        Map<String, Object> payload = holdPayload(hold, original, posted);
        payload.put("standIn", true);
        store.enqueue(new OutboxEvent(UUID.randomUUID(), ca.accountId(), "HoldPlaced", payload, now));
    }

    // ------------------------------------------------------------------------------------------- credito (M3)

    /**
     * 0220 / codigo 21: credito de un deposito QR ya verificado (spec M3; {@code Switch.credit} en Lean). Misma
     * idempotencia que el 0200 (misma clave y huella ⇒ misma respuesta; distinta huella ⇒ 94 sin efecto) y mismo orden
     * de locks. Decision: 13 → 14 → 57 → asiento DEPOSIT (cliente +x, SYS-ATM-CASH −x). Sin limite ni fondos: entra
     * dinero, y ya verificado por qr-service.
     */
    public AuthorizationResponse credit(AuthorizationRequest req) {
        if (!req.isCredit()) {
            throw new IllegalArgumentException("no es un credito 0220 de deposito: " + req.mti());
        }
        return tx.inTransaction(() -> processCredit(req));
    }

    private AuthorizationResponse processCredit(AuthorizationRequest req) {
        IdempotencyKey key = req.idempotencyKey();
        String fingerprint = req.fingerprint();
        IssuerStore.ClaimResult claim = store.claim(key, fingerprint, req.rrn());
        if (claim instanceof IssuerStore.AlreadyProcessed done) {
            if (done.fingerprint().equals(fingerprint)) {
                log.info("credito duplicado {}: se reenvia la respuesta original", key);
                return done.response();
            }
            log.warn("colision de clave de idempotencia {} en un credito: 94 sin efecto", key);
            return AuthorizationResponse.declined(ResponseCode.DUPLICATE_TRANSMISSION, req);
        }
        AuthorizationResponse response = decideCredit(req);
        store.complete(key, response, null);
        log.info("credito {} rrn={} -> {}", key, req.rrn(), response.responseCode().code());
        return response;
    }

    private AuthorizationResponse decideCredit(AuthorizationRequest req) {
        long amount = req.amount().minorUnits();
        if (amount <= 0) {
            return AuthorizationResponse.declined(ResponseCode.INVALID_AMOUNT, req);
        }
        var found = store.lockCardAccount(req.panToken().value());
        if (found.isEmpty()) {
            return AuthorizationResponse.declined(ResponseCode.INVALID_CARD, req);
        }
        CardAccount ca = found.get();
        if (!ca.cardActive() || !ca.accountActive() || !ca.currency().equals(req.amount().currency())) {
            return AuthorizationResponse.declined(ResponseCode.TRANSACTION_NOT_PERMITTED, req);
        }
        Instant now = clock.instant();
        LocalDate businessDate = LocalDate.now(clock);
        long available = store.availableBalance(ca.accountId());
        PostedJournal posted = store.append(Journal.deposit(ca.accountId(), amount, req.rrn(), businessDate, now));
        AuthorizationResponse response = approved(req, Math.addExact(available, amount));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("accountId", ca.accountId());
        payload.put("panToken", req.panToken().value());
        payload.put("amount", amount);
        payload.put("currency", req.amount().currency());
        payload.put("rrn", req.rrn());
        payload.put("terminalId", req.terminalId());
        payload.put("stan", req.stan());
        payload.put("journalSeq", posted.seq());
        payload.put("businessDate", businessDate.toString());
        payload.put("authorizationId", response.authorizationId());
        store.enqueue(new OutboxEvent(UUID.randomUUID(), ca.accountId(), "DepositCredited", payload, now));
        return response;
    }

    // ------------------------------------------------------------------------------------------- captura (M5)

    public enum CaptureEffect { CAPTURED, ALREADY_CAPTURED, NOT_FOUND, UNCOVERED }

    public record CaptureResult(CaptureEffect effect, ResponseCode code, long amount) {
    }

    /** Captura del hold de la original con esa clave ({@code Switch.capture} en Lean). */
    public CaptureResult capture(IdempotencyKey originalKey, LocalDate businessDate) {
        return store.holdIdOf(originalKey).map(id -> captureHold(id, businessDate))
                .orElse(new CaptureResult(CaptureEffect.NOT_FOUND, ResponseCode.UNABLE_TO_LOCATE, 0));
    }

    /**
     * Clearing de un hold: la transitoria paga a la liquidacion con la red (journal CAPTURE) y el hold queda CAPTURED.
     * El cliente no cambia (teorema 8b). Idempotente (8a): un hold ya capturado responde 00 sin efecto; uno liberado o
     * inexistente, 25. Un hold de STIP que la cuenta no cubre no se captura (51): queda como exposicion para la
     * conciliacion y se reintenta en el proximo clearing. Locks: cuenta → hold → cabeza (mismo orden que el reverso).
     */
    public CaptureResult captureHold(UUID holdId, LocalDate businessDate) {
        return tx.inTransaction(() -> {
            Optional<Hold> active = store.lockActiveHold(holdId);
            if (active.isEmpty()) {
                return "CAPTURED".equals(store.holdStatus(holdId).orElse(null))
                        ? new CaptureResult(CaptureEffect.ALREADY_CAPTURED, ResponseCode.APPROVED, 0)
                        : new CaptureResult(CaptureEffect.NOT_FOUND, ResponseCode.UNABLE_TO_LOCATE, 0);
            }
            Hold h = active.get();
            if (h.standIn() && store.availableBalance(h.accountId()) + store.forcedExposure(h.accountId())
                    - h.amount() < 0) {
                log.warn("hold de STIP {} sin cobertura en la cuenta: no se captura (exposicion)", holdId);
                return new CaptureResult(CaptureEffect.UNCOVERED, ResponseCode.INSUFFICIENT_FUNDS, h.amount());
            }
            Instant now = clock.instant();
            PostedJournal posted = store.append(Journal.capture(h.amount(), h.rrn(), businessDate, now));
            store.markHoldCaptured(h.holdId(), posted.journal().journalId());
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("holdId", h.holdId().toString());
            payload.put("accountId", h.accountId());
            payload.put("amount", h.amount());
            payload.put("rrn", h.rrn());
            payload.put("terminalId", h.terminalId());
            payload.put("stan", h.stan());
            payload.put("holdBusinessDate", h.businessDate().toString());
            payload.put("businessDate", businessDate.toString());
            payload.put("journalSeq", posted.seq());
            payload.put("standIn", h.standIn());
            store.enqueue(new OutboxEvent(UUID.randomUUID(), h.accountId(), "HoldCaptured", payload, now));
            return new CaptureResult(CaptureEffect.CAPTURED, ResponseCode.APPROVED, h.amount());
        });
    }

    // ------------------------------------------------------------------------------------------- utilidades

    private static AuthorizationResponse ack(AuthorizationRequest req) {
        return new AuthorizationResponse(ResponseCode.APPROVED, ACK_ID, req.rrn(), req.stan(), null, false);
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

    private static final SecureRandom RANDOM = new SecureRandom();

    private static Supplier<String> randomAuthorizationIds() {
        SecureRandom random = RANDOM;
        return () -> {
            char[] id = new char[6];
            for (int i = 0; i < id.length; i++) {
                id[i] = AUTH_ID_ALPHABET[random.nextInt(AUTH_ID_ALPHABET.length)];
            }
            return new String(id);
        };
    }
}
