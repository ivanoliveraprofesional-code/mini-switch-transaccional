package dev.miniswitch.qr.domain;

import dev.miniswitch.common.iso.ResponseCode;
import dev.miniswitch.qr.domain.QrService.ReconciliationOutcome;
import dev.miniswitch.qr.domain.QrStateMachine.Kind;
import dev.miniswitch.qr.domain.QrStateMachine.State;
import dev.miniswitch.qr.domain.QrStore.IssuerCommand;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Aceptacion de M3 (spec docs/specs/M3-qr.md, Q1–Q12) con store en memoria y emisor falso. */
class QrServiceTest {

    static final String WALLET = "W-0001";
    static final String TOKEN = "4111110000001112";
    static final String ATM = "ATM00001";
    static final byte[] KEY = new byte[32];

    private final MutableClock clock = new MutableClock(Instant.parse("2026-11-25T13:00:00Z"));
    private InMemoryQrStore store;
    private FakeIssuer issuer;
    private QrService qr;

    @BeforeEach
    void setUp() {
        store = new InMemoryQrStore();
        store.addWallet(WALLET, TOKEN);
        issuer = new FakeIssuer();
        qr = new QrService(store, store, issuer, new QrToken(KEY), clock, settings());
    }

    static QrService.Settings settings() {
        return new QrService.Settings(Duration.ofSeconds(120), "QRSRV001", ZoneId.of("America/Argentina/Buenos_Aires"),
                "AR", "MINI SWITCH ATM", "BUENOS AIRES", Duration.ofSeconds(15), 1_000_000);
    }

    // ------------------------------------------------------------------ extraccion

    @Test
    void q1_extraccionFelizAutorizaConElEmisorYTerminaDispensada() {
        var created = qr.createWithdrawal(WALLET, 10_000, "032");
        var scan = qr.scan(ATM, created.qr());
        assertThat(scan.state()).isEqualTo(State.AUTHORIZED);
        assertThat(scan.authorizationId()).isEqualTo("AUTH01");
        var req = issuer.authorizations.getFirst();
        assertThat(req.mti()).isEqualTo("0200");
        assertThat(req.terminalId()).isEqualTo("QRSRV001");
        assertThat(req.cardAcceptorId()).isEqualTo(ATM);
        assertThat(req.panToken().value()).isEqualTo(TOKEN);
        assertThat(req.pinBlockUnderZpk()).isNull();
        assertThat(qr.dispense(ATM, created.sessionId(), true).state()).isEqualTo(State.DISPENSED);
        assertThat(issuer.reversals).isEmpty();
        assertThat(store.commands()).isEmpty();
    }

    @Test
    void q2_unQrSoloSePuedeEscanearUnaVezAunqueSeaConcurrente() throws Exception {
        var created = qr.createWithdrawal(WALLET, 10_000, "032");
        List<Object> results = runConcurrently(8, () -> {
            try {
                return qr.scan(ATM, created.qr());
            } catch (QrService.ConflictException e) {
                return e;
            }
        });
        assertThat(results).filteredOn(r -> r instanceof QrService.ScanResult).hasSize(1);
        assertThat(issuer.authorizations).hasSize(1);
        assertThatThrownBy(() -> qr.scan("ATM00002", created.qr())).isInstanceOf(QrService.ConflictException.class);
    }

    @Test
    void q3_unQrVencidoExpiraYNuncaLlegaAlEmisor() {
        var created = qr.createWithdrawal(WALLET, 10_000, "032");
        clock.advance(Duration.ofSeconds(120));
        assertThatThrownBy(() -> qr.scan(ATM, created.qr())).isInstanceOf(QrService.ConflictException.class);
        assertThat(store.find(created.sessionId()).orElseThrow().state()).isEqualTo(State.EXPIRED);
        assertThat(issuer.authorizations).isEmpty();
    }

    @Test
    void q4_unQrAdulteradoSeRechazaSinEfecto() {
        var created = qr.createWithdrawal(WALLET, 10_000, "032");
        String qrText = created.qr();
        // importe visible cambiado (el CRC deja de cerrar)
        String tamperedAmount = qrText.replace("5406100.00", "5406999.00");
        assertThatThrownBy(() -> qr.scan(ATM, tamperedAmount)).isInstanceOf(QrToken.InvalidTokenException.class);
        // token de otra clave: CRC valido pero tag invalido
        QrService other = new QrService(store, store, issuer, new QrToken(new byte[] {
                1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29,
                30, 31, 32}), clock, settings());
        var forged = other.createWithdrawal(WALLET, 10_000, "032");
        assertThatThrownBy(() -> qr.scan(ATM, forged.qr())).isInstanceOf(QrToken.InvalidTokenException.class);
        assertThat(store.find(created.sessionId()).orElseThrow().state()).isEqualTo(State.CREATED);
        assertThat(issuer.authorizations).isEmpty();
    }

    @Test
    void q5_rechazoDelEmisorDejaLaSesionDeclinedConSuCodigo() {
        issuer.onAuthorize = r -> FakeIssuer.decline(r, ResponseCode.INSUFFICIENT_FUNDS);
        var created = qr.createWithdrawal(WALLET, 10_000, "032");
        var scan = qr.scan(ATM, created.qr());
        assertThat(scan.state()).isEqualTo(State.DECLINED);
        assertThat(scan.responseCode()).isEqualTo("51");
        assertThat(store.commands()).isEmpty();
    }

    @Test
    void q6_sinRespuestaDelEmisorSeCompensaConUnReversoQueElRelayEntregaAunqueFalle() {
        issuer.onAuthorize = r -> new IssuerPort.Unknown("DEADLINE_EXCEEDED");
        var created = qr.createWithdrawal(WALLET, 10_000, "032");
        var scan = qr.scan(ATM, created.qr());
        assertThat(scan.state()).isEqualTo(State.REVERSED);
        assertThat(scan.responseCode()).isEqualTo("91");

        issuer.onReverse = r -> new IssuerPort.Unknown("UNAVAILABLE");
        assertThat(qr.relay(10)).isZero();
        assertThat(store.commands().getFirst().done()).isFalse();
        issuer.onReverse = r -> FakeIssuer.approve(r, "000000");
        clock.advance(Duration.ofSeconds(5));
        assertThat(qr.relay(10)).isEqualTo(1);
        var reversal = issuer.reversals.getLast();
        assertThat(reversal.mti()).isEqualTo("0420");
        assertThat(reversal.asOriginal().fingerprint()).isEqualTo(issuer.authorizations.getFirst().fingerprint());
        assertThat(qr.relay(10)).isZero();
    }

    @Test
    void q7_siLaTerminalNoDispensoSeReversaElHold() {
        var created = qr.createWithdrawal(WALLET, 10_000, "032");
        qr.scan(ATM, created.qr());
        assertThat(qr.dispense(ATM, created.sessionId(), false).state()).isEqualTo(State.REVERSED);
        assertThat(qr.relay(10)).isEqualTo(1);
        assertThat(issuer.reversals).hasSize(1);
    }

    @Test
    void q8_otraTerminalNoPuedeConfirmarNiContarUnaSesionAjena() {
        var created = qr.createWithdrawal(WALLET, 10_000, "032");
        qr.scan(ATM, created.qr());
        assertThatThrownBy(() -> qr.dispense("ATM00002", created.sessionId(), true))
                .isInstanceOf(QrService.ForbiddenException.class);
        assertThatThrownBy(() -> qr.get("W-OTRA", created.sessionId())).isInstanceOf(QrService.NotFoundException.class);
    }

    @Test
    void q12_repetirLaMismaConfirmacionEsIdempotentePeroContradecirlaNo() {
        var created = qr.createWithdrawal(WALLET, 10_000, "032");
        qr.scan(ATM, created.qr());
        qr.dispense(ATM, created.sessionId(), true);
        assertThat(qr.dispense(ATM, created.sessionId(), true).state()).isEqualTo(State.DISPENSED);
        assertThatThrownBy(() -> qr.dispense(ATM, created.sessionId(), false))
                .isInstanceOf(QrService.ConflictException.class);
        assertThat(store.history()).hasSize(3); // SCAN, APPROVE, DISPENSED: nada mas
    }

    // ------------------------------------------------------------------ reverso parcial (spec qr-reverso-parcial)

    private UUID authorized(long amountMinor) {
        var created = qr.createWithdrawal(WALLET, amountMinor, "032");
        qr.scan(ATM, created.qr());
        return created.sessionId();
    }

    @Test
    void p1_dispensadoParcialCierraDispensadaYReversaLaDiferenciaConCampo95() {
        UUID id = authorized(10_000);
        var s = qr.dispense(ATM, id, true, 4_000L);
        assertThat(s.state()).isEqualTo(State.DISPENSED);
        assertThat(s.dispensedMinor()).isEqualTo(4_000L);
        assertThat(store.history().getLast().event()).isEqualTo(QrStateMachine.Event.PARTIALLY_DISPENSED);
        assertThat(qr.relay(10)).isEqualTo(1);
        var reversal = issuer.reversals.getFirst();
        assertThat(reversal.mti()).isEqualTo("0420");
        assertThat(reversal.replacementAmountMinor()).isEqualTo(4_000L);
        assertThat(reversal.amount().minorUnits()).isEqualTo(10_000L);
        assertThat(reversal.stan()).isEqualTo(issuer.authorizations.getFirst().stan());
        // misma huella que la original: el emisor lo reconoce como su reverso (y un reintento no libera dos veces)
        assertThat(reversal.asOriginal().fingerprint()).isEqualTo(issuer.authorizations.getFirst().fingerprint());
    }

    @Test
    void p2_repetirLaConfirmacionParcialEsIdempotenteYHayUnSoloReverso() {
        UUID id = authorized(10_000);
        qr.dispense(ATM, id, true, 4_000L);
        assertThat(qr.dispense(ATM, id, true, 4_000L).dispensedMinor()).isEqualTo(4_000L);
        assertThat(store.commands()).hasSize(1);
        assertThat(store.history()).hasSize(3);
    }

    @Test
    void p3_otraConfirmacionDespuesDeCerrarEsUnConflictoSinEfecto() {
        UUID id = authorized(10_000);
        qr.dispense(ATM, id, true, 4_000L);
        assertThatThrownBy(() -> qr.dispense(ATM, id, true, 5_000L)).isInstanceOf(QrService.ConflictException.class);
        assertThatThrownBy(() -> qr.dispense(ATM, id, true)).isInstanceOf(QrService.ConflictException.class);
        assertThatThrownBy(() -> qr.dispense(ATM, id, false)).isInstanceOf(QrService.ConflictException.class);
        UUID full = authorized(10_000);
        qr.dispense(ATM, full, true);
        assertThatThrownBy(() -> qr.dispense(ATM, full, true, 4_000L)).isInstanceOf(QrService.ConflictException.class);
        assertThat(store.find(id).orElseThrow().dispensedMinor()).isEqualTo(4_000L);
        assertThat(store.commands()).hasSize(1);
    }

    @Test
    void p4_dispensarTodoEsElCierreNormalSinReverso() {
        UUID id = authorized(10_000);
        var s = qr.dispense(ATM, id, true, 10_000L);
        assertThat(s.state()).isEqualTo(State.DISPENSED);
        assertThat(s.dispensedMinor()).isNull();
        assertThat(store.commands()).isEmpty();
        assertThat(qr.dispense(ATM, id, true).state()).isEqualTo(State.DISPENSED); // idempotente con la forma corta
    }

    @Test
    void p5_dispensarCeroEsUnReversoTotal() {
        UUID id = authorized(10_000);
        var s = qr.dispense(ATM, id, true, 0L);
        assertThat(s.state()).isEqualTo(State.REVERSED);
        assertThat(s.dispensedMinor()).isNull();
        qr.relay(10);
        assertThat(issuer.reversals).singleElement().satisfies(r -> assertThat(r.replacementAmountMinor()).isNull());
        assertThat(qr.dispense(ATM, id, false, 0L).state()).isEqualTo(State.REVERSED);
    }

    @Test
    void p6_importesDispensadosInvalidosSeRechazanSinEfecto() {
        UUID id = authorized(10_000);
        assertThatThrownBy(() -> qr.dispense(ATM, id, true, 10_001L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> qr.dispense(ATM, id, true, -1L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> qr.dispense(ATM, id, false, 1L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> qr.reconcile(id, ReconciliationOutcome.NOT_DISPENSED, null, 1L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> qr.reconcile(id, ReconciliationOutcome.DISPENSED, null, 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(store.find(id).orElseThrow().state()).isEqualTo(State.AUTHORIZED);
        assertThat(store.commands()).isEmpty();
    }

    @Test
    void p7_sinAcuseDelReversoParcialElHoldNoEsCapturableYSeReintenta() {
        UUID id = authorized(10_000);
        issuer.onReverse = r -> new IssuerPort.Unknown("UNAVAILABLE");
        qr.dispense(ATM, id, true, 4_000L);
        assertThat(qr.relay(10)).isZero();
        assertThat(qr.notCapturable(100)).extracting(QrSession::id).containsExactly(id);
        issuer.onReverse = r -> FakeIssuer.approve(r, "000000");
        clock.advance(Duration.ofMinutes(10));
        assertThat(qr.relay(10)).isEqualTo(1);
        assertThat(qr.notCapturable(100)).isEmpty();
        assertThat(issuer.reversals).hasSize(2)
                .allSatisfy(r -> assertThat(r.replacementAmountMinor()).isEqualTo(4_000L));
    }

    @Test
    void p8_laConciliacionCierraConElImporteDelJournalDeLaTerminal() {
        UUID id = authorized(10_000);
        var s = qr.reconcile(id, ReconciliationOutcome.DISPENSED, null, 6_000L);
        assertThat(s.state()).isEqualTo(State.DISPENSED);
        assertThat(s.dispensedMinor()).isEqualTo(6_000L);
        assertThat(qr.reconcile(id, ReconciliationOutcome.DISPENSED, null, 6_000L)).isEqualTo(s);
        qr.relay(10);
        assertThat(issuer.reversals.getFirst().replacementAmountMinor()).isEqualTo(6_000L);
    }

    @Test
    void unDepositoNoSeDispensaEnParte() {
        var created = qr.createDeposit(WALLET, 10_000, "032");
        qr.scan(ATM, created.qr());
        assertThatThrownBy(() -> qr.dispense(ATM, created.sessionId(), true, 4_000L))
                .isInstanceOf(QrService.ConflictException.class);
    }

    @Test
    void unaAprobacionQueLlegaDespuesDeQueLaSesionVencioSeReversa() {
        var created = qr.createWithdrawal(WALLET, 10_000, "032");
        issuer.onAuthorize = r -> {
            // el barrido la expira mientras el emisor decide
            clock.advance(Duration.ofSeconds(200));
            qr.expireDue(10);
            return FakeIssuer.approve(r, "AUTH01");
        };
        var scan = qr.scan(ATM, created.qr());
        assertThat(scan.state()).isEqualTo(State.EXPIRED);
        assertThat(store.commands()).singleElement().extracting(InMemoryQrStore.Command::type)
                .isEqualTo(IssuerCommand.Type.REVERSE);
    }

    @Test
    void elBarridoNoTocaUnaExtraccionAutorizadaSinConfirmar() {
        var created = qr.createWithdrawal(WALLET, 10_000, "032");
        var pending = qr.createWithdrawal(WALLET, 5_000, "032");
        qr.scan(ATM, created.qr());
        clock.advance(Duration.ofHours(2));
        assertThat(qr.expireDue(10)).isEqualTo(1); // solo la CREATED
        assertThat(store.find(created.sessionId()).orElseThrow().state()).isEqualTo(State.AUTHORIZED);
        assertThat(store.find(pending.sessionId()).orElseThrow().state()).isEqualTo(State.EXPIRED);
        assertThat(qr.reconcile(created.sessionId(), ReconciliationOutcome.DISPENSED, null).state())
                .isEqualTo(State.DISPENSED);
    }

    @Test
    void elClearingNoPuedeCapturarExtraccionesSinConfirmarNiConReversoPendiente() {
        var open = qr.createWithdrawal(WALLET, 10_000, "032");
        var notDispensed = qr.createWithdrawal(WALLET, 7_000, "032");
        var deposit = qr.createDeposit(WALLET, 3_000, "032");
        qr.scan(ATM, open.qr());
        qr.scan(ATM, notDispensed.qr());
        qr.scan(ATM, deposit.qr());
        qr.count(ATM, deposit.sessionId(), 3_000);
        issuer.onReverse = r -> new IssuerPort.Unknown("UNAVAILABLE");
        qr.dispense(ATM, notDispensed.sessionId(), false);
        qr.relay(10);
        assertThat(qr.notCapturable(100)).extracting(QrSession::id)
                .containsExactlyInAnyOrder(open.sessionId(), notDispensed.sessionId());
        assertThat(qr.openForReconciliation(100)).extracting(QrSession::id)
                .containsExactlyInAnyOrder(open.sessionId(), deposit.sessionId());
        issuer.onReverse = r -> FakeIssuer.approve(r, "000000");
        clock.advance(Duration.ofMinutes(10));
        qr.relay(10);
        assertThat(qr.notCapturable(100)).extracting(QrSession::id).containsExactly(open.sessionId());
        assertThat(qr.acquirerTerminal()).isEqualTo("QRSRV001");
    }

    // ------------------------------------------------------------------ deposito

    @Test
    void q9_depositoEscaneadoYContadoQuedaPendienteSinTocarAlEmisor() {
        var created = qr.createDeposit(WALLET, 50_000, "032");
        var scan = qr.scan(ATM, created.qr());
        assertThat(scan.kind()).isEqualTo(Kind.DEPOSIT);
        assertThat(scan.state()).isEqualTo(State.SCANNED);
        assertThat(qr.count(ATM, created.sessionId(), 48_000).state()).isEqualTo(State.PENDING_VERIFICATION);
        assertThat(qr.count(ATM, created.sessionId(), 48_000).state()).isEqualTo(State.PENDING_VERIFICATION);
        clock.advance(Duration.ofHours(3));
        qr.expireDue(10);
        assertThat(store.find(created.sessionId()).orElseThrow().state()).isEqualTo(State.PENDING_VERIFICATION);
        assertThat(issuer.authorizations).isEmpty();
        assertThat(issuer.credits).isEmpty();
    }

    @Test
    void q10_laConciliacionVerificaYSeAcreditaElImporteVerificadoUnaSolaVez() {
        var created = qr.createDeposit(WALLET, 50_000, "032");
        qr.scan(ATM, created.qr());
        qr.count(ATM, created.sessionId(), 48_000);
        var credited = qr.reconcile(created.sessionId(), ReconciliationOutcome.VERIFIED, 47_500L);
        assertThat(credited.state()).isEqualTo(State.CREDITED);
        assertThat(qr.reconcile(created.sessionId(), ReconciliationOutcome.VERIFIED, 47_500L).state())
                .isEqualTo(State.CREDITED);
        assertThatThrownBy(() -> qr.reconcile(created.sessionId(), ReconciliationOutcome.VERIFIED, 50_000L))
                .isInstanceOf(QrService.ConflictException.class);
        assertThat(qr.relay(10)).isEqualTo(1);
        assertThat(qr.relay(10)).isZero();
        var credit = issuer.credits.getFirst();
        assertThat(credit.mti()).isEqualTo("0220");
        assertThat(credit.processingCode()).startsWith("21");
        assertThat(credit.amount().minorUnits()).isEqualTo(47_500);
        assertThat(credit.isCredit()).isTrue();
    }

    @Test
    void q11_laConciliacionRechazaYNoSeAcredita() {
        var created = qr.createDeposit(WALLET, 50_000, "032");
        qr.scan(ATM, created.qr());
        qr.count(ATM, created.sessionId(), 48_000);
        assertThat(qr.reconcile(created.sessionId(), ReconciliationOutcome.REJECTED, null).state())
                .isEqualTo(State.REJECTED);
        assertThat(qr.relay(10)).isZero();
        assertThat(issuer.credits).isEmpty();
    }

    // ------------------------------------------------------------------ validaciones

    @Test
    void validaImporteMonedaWalletYTerminal() {
        assertThatThrownBy(() -> qr.createWithdrawal(WALLET, 0, "032")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> qr.createWithdrawal(WALLET, 2_000_000, "032"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> qr.createWithdrawal(WALLET, 100, "ARS")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> qr.createWithdrawal("W-NO", 100, "032")).isInstanceOf(QrService.NotFoundException.class);
        var created = qr.createWithdrawal(WALLET, 100, "032");
        assertThatThrownBy(() -> qr.scan("ATM 0001; DROP", created.qr())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> qr.count(ATM, created.sessionId(), 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> qr.reconcile(UUID.randomUUID(), ReconciliationOutcome.REJECTED, null))
                .isInstanceOf(QrService.NotFoundException.class);
    }

    @Test
    void elBackoffDelRelayCreceYTieneTope() {
        assertThat(QrService.backoff(1)).isEqualTo(Duration.ofSeconds(2));
        assertThat(QrService.backoff(5)).isEqualTo(Duration.ofSeconds(32));
        assertThat(QrService.backoff(50)).isEqualTo(Duration.ofSeconds(256));
    }

    private static <T> List<T> runConcurrently(int n, Callable<T> task) throws Exception {
        try (ExecutorService pool = Executors.newFixedThreadPool(n)) {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return task.call();
                }));
            }
            start.countDown();
            List<T> out = new ArrayList<>();
            for (Future<T> f : futures) {
                out.add(f.get());
            }
            return out;
        }
    }

    static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant start) {
            this.now = start;
        }

        synchronized void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public synchronized Instant instant() {
            return now;
        }
    }
}
