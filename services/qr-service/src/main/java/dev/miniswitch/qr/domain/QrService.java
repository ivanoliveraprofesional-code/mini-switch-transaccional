package dev.miniswitch.qr.domain;

import dev.miniswitch.common.auth.AuthorizationRequest;
import dev.miniswitch.common.iso.ResponseCode;
import dev.miniswitch.common.money.Money;
import dev.miniswitch.common.pan.PanToken;
import dev.miniswitch.qr.domain.QrStateMachine.Event;
import dev.miniswitch.qr.domain.QrStateMachine.Kind;
import dev.miniswitch.qr.domain.QrStateMachine.State;
import dev.miniswitch.qr.domain.QrStore.IssuerCommand;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;

/**
 * Extraccion y deposito con QR (spec M3): sesiones de un solo uso y saga con el emisor. Sin Spring (puertos y
 * adaptadores). Reglas que no se negocian:
 * <ul>
 *   <li>Toda transicion pasa por {@link QrStateMachine} y se aplica con compare-and-set: dos escaneos concurrentes del
 *       mismo QR no pueden ganar los dos (teorema 4a).</li>
 *   <li>Lo que mueve dinero despues de la decision (reverso, credito) se encola en la misma transaccion que la
 *       transicion y lo entrega el relay; el emisor es idempotente.</li>
 *   <li>Sin confirmacion no se libera ni se acredita (ADR 0026).</li>
 * </ul>
 */
public final class QrService {

    private static final Logger log = LoggerFactory.getLogger(QrService.class);
    private static final DateTimeFormatter MMDD = DateTimeFormatter.ofPattern("MMdd");
    private static final DateTimeFormatter HHMMSS = DateTimeFormatter.ofPattern("HHmmss");
    private static final DateTimeFormatter TRANSMISSION = DateTimeFormatter.ofPattern("MMddHHmmss");
    private static final Duration LEASE = Duration.ofSeconds(30);

    /**
     * @param ttl               vida del QR (120 s)
     * @param acquirerTerminal  terminal ISO de qr-service ante el emisor (campo 41); la terminal real va en el 42
     * @param scanGrace         margen antes de expirar una sesion SCANNED (la autorizacion en vuelo tarda hasta 8 s)
     */
    public record Settings(Duration ttl, String acquirerTerminal, ZoneId businessZone, String country,
                           String merchantName, String city, Duration scanGrace, long maxAmountMinor) {
    }

    public record Created(UUID sessionId, String qr, Instant expiresAt) {
    }

    /** Lo que la terminal necesita despues de escanear. */
    public record ScanResult(UUID sessionId, Kind kind, State state, long amountMinor, String currency,
                             String responseCode, String authorizationId) {
    }

    public enum ReconciliationOutcome { DISPENSED, NOT_DISPENSED, VERIFIED, REJECTED }

    private final QrStore store;
    private final TransactionRunner tx;
    private final IssuerPort issuer;
    private final QrToken tokens;
    private final Clock clock;
    private final Settings settings;

    public QrService(QrStore store, TransactionRunner tx, IssuerPort issuer, QrToken tokens, Clock clock,
                     Settings settings) {
        this.store = store;
        this.tx = tx;
        this.issuer = issuer;
        this.tokens = tokens;
        this.clock = clock;
        this.settings = settings;
    }

    // ------------------------------------------------------------------------------------------ wallet

    public Created createWithdrawal(String walletId, long amountMinor, String currency) {
        return create(Kind.WITHDRAWAL, walletId, amountMinor, currency);
    }

    public Created createDeposit(String walletId, long amountMinor, String currency) {
        return create(Kind.DEPOSIT, walletId, amountMinor, currency);
    }

    private Created create(Kind kind, String walletId, long amountMinor, String currency) {
        if (amountMinor <= 0 || amountMinor > settings.maxAmountMinor()) {
            throw new IllegalArgumentException("importe fuera de rango");
        }
        if (currency == null || !currency.matches("\\d{3}")) {
            throw new IllegalArgumentException("moneda invalida (ISO 4217 numerica)");
        }
        String panToken = store.walletCard(walletId).orElseThrow(NotFoundException::new);
        Instant now = clock.instant().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        QrSession s = new QrSession(UUID.randomUUID(), kind, walletId, panToken, amountMinor, currency, State.CREATED,
                now, now.plus(settings.ttl()), null, null, null, null, null, null, null, null, null, null, null);
        tx.inTransaction(() -> {
            store.create(s);
            return null;
        });
        String qr = EmvQr.encode(new EmvQr.Payload(tokens.issue(s), amountMinor, currency, settings.country(),
                settings.merchantName(), settings.city()));
        log.info("sesion QR {} creada ({}, vence {})", s.id(), kind, s.expiresAt());
        return new Created(s.id(), qr, s.expiresAt());
    }

    public QrSession get(String walletId, UUID id) {
        QrSession s = store.find(id).orElseThrow(NotFoundException::new);
        if (!s.walletId().equals(walletId)) {
            throw new NotFoundException(); // no revelar que existe
        }
        return s;
    }

    // ------------------------------------------------------------------------------------------ terminal

    /** La terminal presenta el QR. Consumo del token (CAS) y, si es extraccion, autorizacion con el emisor. */
    public ScanResult scan(String terminalId, String qr) {
        requireTerminal(terminalId);
        QrToken.Parsed parsed = QrToken.parse(EmvQr.extractToken(qr));
        QrSession s = store.find(parsed.sessionId()).orElseThrow(QrToken.InvalidTokenException::new);
        if (!tokens.verify(parsed, s)) {
            log.warn("QR adulterado o de otra sesion presentado por {}", terminalId);
            throw new QrToken.InvalidTokenException();
        }
        Instant now = clock.instant();
        if (s.state() == State.CREATED && s.expiredAt(now)) {
            apply(s, Event.EXPIRE, withState(s, State.EXPIRED), now, null);
            throw new ConflictException("QR vencido");
        }
        ZonedDateTime local = now.atZone(settings.businessZone());
        String stan = store.nextStan();
        QrSession scanned = with(s, State.SCANNED, terminalId, stan, local.format(MMDD), local.format(HHMMSS),
                now.atZone(ZoneOffset.UTC).format(TRANSMISSION), rrn(local, stan));
        boolean consumed = tx.inTransaction(() -> store.transition(scanned, State.CREATED, Event.SCAN, now, now));
        if (!consumed) {
            log.warn("QR {} ya consumido o vencido: escaneo rechazado ({})", s.id(), terminalId);
            throw new ConflictException("QR ya usado o vencido");
        }
        if (s.kind() == Kind.DEPOSIT) {
            return result(scanned, null);
        }
        return authorizeWithdrawal(scanned);
    }

    private ScanResult authorizeWithdrawal(QrSession s) {
        AuthorizationRequest req = original(s);
        IssuerPort.Outcome outcome = issuer.authorize(req);
        Instant now = clock.instant();
        return switch (outcome) {
            case IssuerPort.Answered a when a.response().responseCode() == ResponseCode.APPROVED -> {
                QrSession next = withAuth(s, State.AUTHORIZED, a.response().authorizationId(), "00");
                boolean ok = tx.inTransaction(() -> {
                    boolean applied = store.transition(next, State.SCANNED, Event.APPROVE, now, null);
                    if (!applied) {
                        // La sesion vencio mientras el emisor aprobaba: el hold no tiene que quedar.
                        store.enqueue(s.id(), IssuerCommand.Type.REVERSE, now);
                    }
                    return applied;
                });
                if (!ok) {
                    log.warn("aprobacion tardia de la sesion {}: se encola el reverso", s.id());
                    yield result(store.find(s.id()).orElseThrow(), ResponseCode.ISSUER_UNAVAILABLE.code());
                }
                yield result(next, null);
            }
            case IssuerPort.Answered a -> {
                String code = a.response().responseCode().code();
                QrSession next = withAuth(s, State.DECLINED, null, code);
                tx.inTransaction(() -> store.transition(next, State.SCANNED, Event.DECLINE, now, null));
                yield result(next, code);
            }
            case IssuerPort.Rejected r -> {
                log.error("el emisor rechazo por invalida la autorizacion de la sesion {}: {}", s.id(), r.reason());
                QrSession next = withAuth(s, State.DECLINED, null, ResponseCode.SYSTEM_MALFUNCTION.code());
                tx.inTransaction(() -> store.transition(next, State.SCANNED, Event.DECLINE, now, null));
                yield result(next, ResponseCode.SYSTEM_MALFUNCTION.code());
            }
            case IssuerPort.Unknown u -> {
                log.error("sin respuesta del emisor para la sesion {} ({}): se compensa con un reverso", s.id(),
                        u.reason());
                QrSession next = withAuth(s, State.REVERSED, null, ResponseCode.ISSUER_UNAVAILABLE.code());
                tx.inTransaction(() -> {
                    store.transition(next, State.SCANNED, Event.UNKNOWN, now, null);
                    store.enqueue(s.id(), IssuerCommand.Type.REVERSE, now); // aunque haya vencido: efecto incierto
                    return null;
                });
                yield result(next, ResponseCode.ISSUER_UNAVAILABLE.code());
            }
        };
    }

    /** La terminal confirma si dispenso (todo). Repetir la misma confirmacion es idempotente. */
    public QrSession dispense(String terminalId, UUID id, boolean dispensed) {
        return dispense(terminalId, id, dispensed, null);
    }

    /**
     * La terminal confirma cuanto dispenso (spec qr-reverso-parcial). {@code dispensedMinor} null = todo si
     * {@code dispensed}; 0 = nada (reverso total); {@code 0 < d < importe} = en parte: la sesion cierra DISPENSED y se
     * encola el reverso de la diferencia (campo 95 = d). Repetir la misma confirmacion es idempotente; otra distinta
     * despues de cerrar es un conflicto.
     */
    public QrSession dispense(String terminalId, UUID id, boolean dispensed, Long dispensedMinor) {
        QrSession s = owned(terminalId, id);
        return closeWithdrawal(s, dispensedAmount(s, dispensed, dispensedMinor));
    }

    /** La terminal informa el conteo de billetes del deposito. No hay efecto en el ledger hasta verificarlo. */
    public QrSession count(String terminalId, UUID id, long countedMinor) {
        if (countedMinor <= 0) {
            throw new IllegalArgumentException("conteo invalido");
        }
        QrSession s = owned(terminalId, id);
        if (s.state() == State.PENDING_VERIFICATION && Long.valueOf(countedMinor).equals(s.countedMinor())) {
            return s;
        }
        QrSession next = new QrSession(s.id(), s.kind(), s.walletId(), s.panToken(), s.amountMinor(), s.currency(),
                State.PENDING_VERIFICATION, s.createdAt(), s.expiresAt(), s.terminalId(), s.stan(), s.localDate(),
                s.localTime(), s.transmissionDateTime(), s.rrn(), s.authorizationId(), countedMinor, null, null,
                null);
        apply(s, Event.COUNT, next, clock.instant(), null);
        return next;
    }

    // ------------------------------------------------------------------------------------------ conciliacion (M5)

    /** Decision con evidencia (journal y arqueo de la terminal) sobre una sesion abierta. */
    public QrSession reconcile(UUID id, ReconciliationOutcome outcome, Long verifiedMinor) {
        return reconcile(id, outcome, verifiedMinor, null);
    }

    /**
     * Como {@link #reconcile(UUID, ReconciliationOutcome, Long)}; con DISPENSED, {@code dispensedMinor} es lo que el
     * journal de la terminal dice que entrego (null = todo): con menos que lo autorizado se reversa la diferencia.
     */
    public QrSession reconcile(UUID id, ReconciliationOutcome outcome, Long verifiedMinor, Long dispensedMinor) {
        QrSession s = store.find(id).orElseThrow(NotFoundException::new);
        if (dispensedMinor != null && (outcome != ReconciliationOutcome.DISPENSED || dispensedMinor <= 0)) {
            throw new IllegalArgumentException("importe dispensado invalido");
        }
        return switch (outcome) {
            case DISPENSED -> closeWithdrawal(s, dispensedAmount(s, true, dispensedMinor));
            case NOT_DISPENSED -> closeWithdrawal(s, 0);
            case REJECTED -> s.state() == State.REJECTED ? s : close(s, Event.REJECT);
            case VERIFIED -> {
                if (verifiedMinor == null || verifiedMinor <= 0) {
                    throw new IllegalArgumentException("importe verificado invalido");
                }
                if (s.state() == State.CREDITED && verifiedMinor.equals(s.verifiedMinor())) {
                    yield s;
                }
                QrSession next = new QrSession(s.id(), s.kind(), s.walletId(), s.panToken(), s.amountMinor(),
                        s.currency(), State.CREDITED, s.createdAt(), s.expiresAt(), s.terminalId(), s.stan(),
                        s.localDate(), s.localTime(), s.transmissionDateTime(), s.rrn(), s.authorizationId(),
                        s.countedMinor(), verifiedMinor, null, null);
                if (s.countedMinor() != null && !verifiedMinor.equals(s.countedMinor())) {
                    log.warn("deposito {}: verificado {} distinto del conteo de la terminal {}", s.id(), verifiedMinor,
                            s.countedMinor());
                }
                apply(s, Event.VERIFY, next, clock.instant(), IssuerCommand.Type.CREDIT);
                yield next;
            }
        };
    }

    /** Terminal ISO de qr-service ante el emisor (la clave de sus holds). */
    public String acquirerTerminal() {
        return settings.acquirerTerminal();
    }

    /** Sesiones que esperan evidencia de la terminal: extracciones AUTHORIZED y depositos PENDING_VERIFICATION. */
    public List<QrSession> openForReconciliation(int max) {
        List<QrSession> out = new java.util.ArrayList<>(store.inState(State.AUTHORIZED, max));
        out.addAll(store.inState(State.PENDING_VERIFICATION, max));
        return out;
    }

    /**
     * Extracciones cuyo hold el clearing NO puede capturar: sin confirmar (AUTHORIZED) o con un reverso que el emisor
     * todavia no acuso. Si se capturaran, el reverso ya no devolveria la plata (teorema 8c).
     */
    public List<QrSession> notCapturable(int max) {
        List<QrSession> out = new java.util.ArrayList<>(store.inState(State.AUTHORIZED, max));
        store.withPendingReversal(max).stream().filter(s -> s.kind() == Kind.WITHDRAWAL).forEach(out::add);
        return out;
    }

    private QrSession close(QrSession s, Event event) {
        State target = QrStateMachine.next(s.kind(), s.state(), event)
                .orElseThrow(() -> new ConflictException("transicion no permitida desde " + s.state()));
        QrSession next = withState(s, target);
        apply(s, event, next, clock.instant(), null);
        return next;
    }

    /** Lo que entrego la terminal, validado contra lo autorizado: 0 = nada, el importe = todo. */
    private static long dispensedAmount(QrSession s, boolean dispensed, Long dispensedMinor) {
        if (dispensedMinor == null) {
            return dispensed ? s.amountMinor() : 0;
        }
        if (dispensedMinor < 0 || dispensedMinor > s.amountMinor() || (!dispensed && dispensedMinor > 0)) {
            throw new IllegalArgumentException("importe dispensado invalido");
        }
        return dispensedMinor;
    }

    /**
     * Cierra una extraccion autorizada con lo que entrego la terminal. Nada: REVERSED y reverso total. En parte:
     * DISPENSED con {@code dispensedMinor} y reverso de la diferencia. Todo: DISPENSED. El reverso se encola en la
     * misma transaccion que la transicion (el relay lo entrega; el hold no es capturable hasta el acuse).
     */
    private QrSession closeWithdrawal(QrSession s, long dispensed) {
        Long partial = dispensed > 0 && dispensed < s.amountMinor() ? dispensed : null;
        Event event;
        if (dispensed == 0) {
            event = Event.NOT_DISPENSED;
        } else {
            event = partial == null ? Event.DISPENSED : Event.PARTIALLY_DISPENSED;
        }
        State target = dispensed == 0 ? State.REVERSED : State.DISPENSED;
        if (s.state() == target && java.util.Objects.equals(partial, s.dispensedMinor())) {
            return s; // la misma confirmacion repetida
        }
        State to = QrStateMachine.next(s.kind(), s.state(), event)
                .orElseThrow(() -> new ConflictException("transicion no permitida desde " + s.state()));
        QrSession next = withDispensed(withState(s, to), partial);
        IssuerCommand.Type command = event == Event.DISPENSED ? null : IssuerCommand.Type.REVERSE;
        apply(s, event, next, clock.instant(), command);
        if (partial != null) {
            log.info("sesion {} dispensada en parte ({} de {}): se encola el reverso de la diferencia", s.id(),
                    partial, s.amountMinor());
        }
        return next;
    }

    // ------------------------------------------------------------------------------------------ tareas

    /** Barrido por TTL: solo sesiones sin efecto economico (CREATED, SCANNED). Devuelve cuantas expiro. */
    public int expireDue(int max) {
        Instant now = clock.instant();
        int n = 0;
        for (QrSession s : store.expirable(now, now.minus(settings.scanGrace()), max)) {
            boolean applied = tx.inTransaction(
                    () -> store.transition(withState(s, State.EXPIRED), s.state(), Event.EXPIRE, now, null));
            if (applied) {
                n++;
            }
        }
        return n;
    }

    /** Entrega los reversos y creditos encolados. Devuelve cuantos quedaron acusados. */
    public int relay(int max) {
        Instant now = clock.instant();
        List<IssuerCommand> due = tx.inTransaction(() -> store.leaseDue(now, now.plus(LEASE), max));
        int done = 0;
        for (IssuerCommand c : due) {
            QrSession s = store.find(c.sessionId()).orElseThrow();
            IssuerPort.Outcome outcome = switch (c.type()) {
                case REVERSE -> issuer.reverse(reversal(s));
                case CREDIT -> issuer.credit(credit(s));
            };
            switch (outcome) {
                case IssuerPort.Answered a -> {
                    String code = a.response().responseCode().code();
                    if (a.response().responseCode() != ResponseCode.APPROVED) {
                        // Un credito rechazado (tarjeta cerrada, colision) es una excepcion de conciliacion (M5).
                        log.error("el emisor respondio {} al {} de la sesion {}: excepcion para conciliacion", code,
                                c.type(), s.id());
                    }
                    tx.inTransaction(() -> {
                        store.markDone(c.id(), code, clock.instant());
                        return null;
                    });
                    done++;
                }
                case IssuerPort.Rejected r -> {
                    log.error("el emisor rechazo por invalido el {} de la sesion {}: {}", c.type(), s.id(), r.reason());
                    tx.inTransaction(() -> {
                        store.markDone(c.id(), ResponseCode.SYSTEM_MALFUNCTION.code(), clock.instant());
                        return null;
                    });
                }
                case IssuerPort.Unknown u -> {
                    Instant next = clock.instant().plus(backoff(c.attempts()));
                    tx.inTransaction(() -> {
                        store.reschedule(c.id(), next);
                        return null;
                    });
                }
            }
        }
        return done;
    }

    static Duration backoff(int attempts) {
        long seconds = Math.min(300, 1L << Math.min(attempts, 8));
        return Duration.ofSeconds(seconds);
    }

    // ------------------------------------------------------------------------------------------ mensajes al emisor

    /** 0200 de la extraccion (la wallet usa una tarjeta virtual sin PIN). */
    AuthorizationRequest original(QrSession s) {
        return new AuthorizationRequest("0200", "011000", new PanToken(s.panToken()),
                Money.of(s.amountMinor(), s.currency()), s.transmissionDateTime(), s.stan(), s.localTime(),
                s.localDate(), s.rrn(), settings.acquirerTerminal(), s.terminalId(), null);
    }

    /**
     * 0420 de la extraccion. Dispensada en parte: con campo 95 = lo entregado, y el emisor libera solo la diferencia
     * (spec M2, regla 3b). Mismo STAN y misma huella que la original: un reintento no libera dos veces.
     */
    AuthorizationRequest reversal(QrSession s) {
        AuthorizationRequest r = original(s).asReversal();
        return s.dispensedMinor() == null ? r : r.withReplacementAmount(s.dispensedMinor());
    }

    /** 0220 del deposito: por el importe verificado, no el declarado ni el contado. */
    AuthorizationRequest credit(QrSession s) {
        return new AuthorizationRequest("0220", "210000", new PanToken(s.panToken()),
                Money.of(s.verifiedMinor(), s.currency()), s.transmissionDateTime(), s.stan(), s.localTime(),
                s.localDate(), s.rrn(), settings.acquirerTerminal(), s.terminalId(), null);
    }

    // ------------------------------------------------------------------------------------------ utilidades

    private void apply(QrSession from, Event event, QrSession next, Instant now, IssuerCommand.Type command) {
        if (QrStateMachine.next(from.kind(), from.state(), event).filter(t -> t == next.state()).isEmpty()) {
            throw new ConflictException("transicion no permitida desde " + from.state());
        }
        boolean applied = tx.inTransaction(() -> {
            boolean ok = store.transition(next, from.state(), event, now, null);
            if (ok && command != null) {
                store.enqueue(from.id(), command, now);
            }
            return ok;
        });
        if (!applied) {
            throw new ConflictException("la sesion cambio de estado");
        }
    }

    private QrSession owned(String terminalId, UUID id) {
        requireTerminal(terminalId);
        QrSession s = store.find(id).orElseThrow(NotFoundException::new);
        if (!terminalId.equals(s.terminalId())) {
            throw new ForbiddenException();
        }
        return s;
    }

    private static void requireTerminal(String terminalId) {
        if (terminalId == null || !terminalId.matches("[A-Za-z0-9]{1,8}")) {
            throw new IllegalArgumentException("terminal invalida");
        }
    }

    private static String rrn(ZonedDateTime local, String stan) {
        return String.format("%d%03d%02d", local.getYear() % 10, local.getDayOfYear(), local.getHour()) + stan;
    }

    private static ScanResult result(QrSession s, String code) {
        return new ScanResult(s.id(), s.kind(), s.state(), s.amountMinor(), s.currency(), code, s.authorizationId());
    }

    private static QrSession with(QrSession s, State state, String terminal, String stan, String date, String time,
                                  String tdt, String rrn) {
        return new QrSession(s.id(), s.kind(), s.walletId(), s.panToken(), s.amountMinor(), s.currency(), state,
                s.createdAt(), s.expiresAt(), terminal, stan, date, time, tdt, rrn, null, null, null, null, null);
    }

    private static QrSession withAuth(QrSession s, State state, String authId, String code) {
        return new QrSession(s.id(), s.kind(), s.walletId(), s.panToken(), s.amountMinor(), s.currency(), state,
                s.createdAt(), s.expiresAt(), s.terminalId(), s.stan(), s.localDate(), s.localTime(),
                s.transmissionDateTime(), s.rrn(), authId, s.countedMinor(), s.verifiedMinor(), code,
                s.dispensedMinor());
    }

    private static QrSession withDispensed(QrSession s, Long dispensedMinor) {
        return new QrSession(s.id(), s.kind(), s.walletId(), s.panToken(), s.amountMinor(), s.currency(), s.state(),
                s.createdAt(), s.expiresAt(), s.terminalId(), s.stan(), s.localDate(), s.localTime(),
                s.transmissionDateTime(), s.rrn(), s.authorizationId(), s.countedMinor(), s.verifiedMinor(),
                s.responseCode(), dispensedMinor);
    }

    private static QrSession withState(QrSession s, State state) {
        return withAuth(s, state, s.authorizationId(), s.responseCode());
    }

    public static final class NotFoundException extends RuntimeException {
        public NotFoundException() {
            super("sesion no encontrada");
        }
    }

    public static final class ForbiddenException extends RuntimeException {
        public ForbiddenException() {
            super("la sesion pertenece a otra terminal");
        }
    }

    public static final class ConflictException extends RuntimeException {
        public ConflictException(String message) {
            super(message);
        }
    }
}
