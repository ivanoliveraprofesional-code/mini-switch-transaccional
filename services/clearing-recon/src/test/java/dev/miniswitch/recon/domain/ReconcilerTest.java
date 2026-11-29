package dev.miniswitch.recon.domain;

import dev.miniswitch.recon.domain.Model.HoldEvent;
import dev.miniswitch.recon.domain.Model.LedgerHold;
import dev.miniswitch.recon.domain.Model.QrDecision;
import dev.miniswitch.recon.domain.Model.QrSession;
import dev.miniswitch.recon.domain.Model.ReconException;
import dev.miniswitch.recon.domain.Model.TerminalReport;
import dev.miniswitch.recon.domain.Model.TerminalReport.Kind;
import dev.miniswitch.recon.domain.Model.TerminalReport.Line;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Reglas de conciliacion de la spec M5 (R1–R10). */
class ReconcilerTest {

    static final LocalDate D = LocalDate.of(2026, 11, 25);
    static final String ATM = "ATM00001";
    final Reconciler reconciler = new Reconciler("QRSRV001");

    static LedgerHold hold(String terminal, String stan, long amount, String status) {
        return new LedgerHold(UUID.nameUUIDFromBytes((terminal + stan).getBytes()), "ACC-1", amount, D, "RRN" + stan,
                terminal, stan, status, false, 1L);
    }

    static HoldEvent event(LedgerHold h) {
        return new HoldEvent(h.holdId(), "4111110000001112", "AUTH01", D);
    }

    static TerminalReport report(String terminal, Line... lines) {
        return new TerminalReport(terminal, D, List.of(lines));
    }

    static Line dispensed(String stan, long amount) {
        return new Line(Kind.WITHDRAWAL, stan, null, amount);
    }

    private Reconciler.Result run(List<LedgerHold> holds, Map<String, TerminalReport> reports, List<QrSession> qr) {
        List<HoldEvent> events = new ArrayList<>(holds.stream().map(ReconcilerTest::event).toList());
        return reconciler.reconcile(D, holds, events, reports, qr);
    }

    private static List<String> kinds(Reconciler.Result r) {
        return r.exceptions().stream().map(ReconException::kind).toList();
    }

    @Test
    void r1_loCapturadoYLoDispensadoCoincidenSinExcepciones() {
        var h = hold(ATM, "000001", 10_000, "CAPTURED");
        assertThat(run(List.of(h), Map.of(ATM, report(ATM, dispensed("000001", 10_000))), List.of()).exceptions())
                .isEmpty();
    }

    @Test
    void r2_debitoSinDispensado() {
        var h = hold(ATM, "000001", 10_000, "CAPTURED");
        var r = run(List.of(h), Map.of(ATM, report(ATM)), List.of());
        assertThat(r.exceptions()).singleElement().satisfies(e -> {
            assertThat(e.kind()).isEqualTo("DEBITO_SIN_DISPENSADO");
            assertThat(e.amountMinor()).isEqualTo(10_000);
            assertThat(e.stan()).isEqualTo("000001");
        });
    }

    @Test
    void r3_dispensadoParcialSinReversoParcial() {
        var h = hold(ATM, "000001", 10_000, "CAPTURED");
        var r = run(List.of(h), Map.of(ATM, report(ATM, dispensed("000001", 6_000))), List.of());
        assertThat(r.exceptions()).singleElement().satisfies(e -> {
            assertThat(e.kind()).isEqualTo("DISPENSADO_PARCIAL");
            assertThat(e.amountMinor()).isEqualTo(4_000);
        });
    }

    @Test
    void r4_dispensadoSinDebitoPorReversoTardioOOperacionDesconocida() {
        var released = hold(ATM, "000001", 10_000, "RELEASED");
        var r = run(List.of(released), Map.of(ATM, report(ATM, dispensed("000001", 10_000), dispensed("000009", 500))),
                List.of());
        assertThat(kinds(r)).containsExactly("DISPENSADO_SIN_DEBITO", "DISPENSADO_SIN_DEBITO");
        assertThat(r.exceptions()).extracting(ReconException::amountMinor).containsExactlyInAnyOrder(10_000L, 500L);
    }

    @Test
    void r5_terminalSinReporteSoloCuentaLoDebitado() {
        var r = run(List.of(hold(ATM, "000001", 10_000, "CAPTURED"), hold(ATM, "000002", 3_000, "RELEASED")), Map.of(),
                List.of());
        assertThat(r.exceptions()).singleElement().satisfies(e -> {
            assertThat(e.kind()).isEqualTo("TERMINAL_SIN_REPORTE");
            assertThat(e.amountMinor()).isEqualTo(10_000);
        });
    }

    @Test
    void r6_eventoFaltanteYEventoHuerfano() {
        var h = hold(ATM, "000001", 10_000, "CAPTURED");
        var orphan = new HoldEvent(UUID.randomUUID(), "4111110000001112", "X", D);
        var r = reconciler.reconcile(D, List.of(h), List.of(orphan), Map.of(ATM, report(ATM, dispensed("000001", 10_000))),
                List.of());
        assertThat(kinds(r)).containsExactlyInAnyOrder("EVENTO_FALTANTE", "EVENTO_HUERFANO");
    }

    @Test
    void r7_holdDeStipSinCapturarEsExposicion() {
        var stip = new LedgerHold(UUID.randomUUID(), "ACC-2", 5_000, D, "RRN000007", ATM, "000007", "ACTIVE", true, null);
        var r = run(List.of(stip), Map.of(ATM, report(ATM, dispensed("000007", 5_000))), List.of());
        assertThat(kinds(r)).containsExactly("STIP_SIN_COBERTURA");
    }

    @Test
    void r8_extraccionesQrSeCierranConLaEvidenciaDelReporte() {
        var dispensedQr = qr("WITHDRAWAL", "AUTHORIZED", ATM, 5_000);
        var notDispensed = qr("WITHDRAWAL", "AUTHORIZED", ATM, 7_000);
        var partial = qr("WITHDRAWAL", "AUTHORIZED", ATM, 9_000);
        var unknownTerminal = qr("WITHDRAWAL", "AUTHORIZED", "ATM00009", 1_000);
        var rep = report(ATM, new Line(Kind.QR_WITHDRAWAL, null, dispensedQr.sessionId(), 5_000),
                new Line(Kind.QR_WITHDRAWAL, null, partial.sessionId(), 4_000));
        var r = run(List.of(), Map.of(ATM, rep), List.of(dispensedQr, notDispensed, partial, unknownTerminal));
        assertThat(r.qrDecisions()).containsExactlyInAnyOrder(
                new QrDecision(dispensedQr.sessionId(), "DISPENSED", null),
                new QrDecision(notDispensed.sessionId(), "NOT_DISPENSED", null),
                new QrDecision(partial.sessionId(), "DISPENSED", null, 4_000L));
        // El dispensado parcial lo corrige el reverso parcial de qr-service (spec qr-reverso-parcial, P8): no es excepcion.
        assertThat(kinds(r)).containsExactly("QR_SIN_CONFIRMAR");
    }

    @Test
    void r8b_extraccionQrDispensadaDeMasEsPerdida() {
        var over = qr("WITHDRAWAL", "AUTHORIZED", ATM, 5_000);
        var rep = report(ATM, new Line(Kind.QR_WITHDRAWAL, null, over.sessionId(), 6_000));
        var r = run(List.of(), Map.of(ATM, rep), List.of(over));
        assertThat(r.qrDecisions()).containsExactly(new QrDecision(over.sessionId(), "DISPENSED", null));
        assertThat(r.exceptions()).singleElement().satisfies(e -> {
            assertThat(e.kind()).isEqualTo("DISPENSADO_SIN_DEBITO");
            assertThat(e.amountMinor()).isEqualTo(1_000L);
        });
    }

    @Test
    void r9_depositosQrSeAcreditanPorElArqueoOSeRechazan() {
        var counted = qr("DEPOSIT", "PENDING_VERIFICATION", ATM, 20_000);
        var missing = qr("DEPOSIT", "PENDING_VERIFICATION", ATM, 8_000);
        var rep = report(ATM, new Line(Kind.QR_DEPOSIT, null, counted.sessionId(), 19_500));
        var r = run(List.of(), Map.of(ATM, rep), List.of(counted, missing));
        assertThat(r.qrDecisions()).containsExactlyInAnyOrder(
                new QrDecision(counted.sessionId(), "VERIFIED", 19_500L),
                new QrDecision(missing.sessionId(), "REJECTED", null));
    }

    @Test
    void r10_losHoldsDeQrNoSeConcilianComoRetirosConTarjetaYElResultadoEsDeterminista() {
        var qrHold = hold("QRSRV001", "000123", 5_000, "CAPTURED");
        var card = hold(ATM, "000001", 10_000, "CAPTURED");
        var reports = Map.of(ATM, report(ATM, dispensed("000001", 10_000)));
        var first = run(List.of(qrHold, card), reports, List.of());
        assertThat(first.exceptions()).isEmpty();
        assertThat(run(List.of(qrHold, card), reports, List.of())).isEqualTo(first);
    }

    @Test
    void unReporteEsInmutableYSuHuellaNoDependeDelOrden() {
        var a = report(ATM, dispensed("000001", 1), dispensed("000002", 2));
        var b = report(ATM, dispensed("000002", 2), dispensed("000001", 1));
        assertThat(a.fingerprint()).isEqualTo(b.fingerprint());
        assertThat(report(ATM, dispensed("000001", 9)).fingerprint()).isNotEqualTo(a.fingerprint());
        assertThatThrownBy(() -> report(ATM, dispensed("000001", -1))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> report(ATM, new Line(Kind.WITHDRAWAL, "12", null, 1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> report(ATM, new Line(Kind.QR_DEPOSIT, null, null, 1)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    static QrSession qr(String kind, String state, String terminal, long amount) {
        return new QrSession(UUID.randomUUID(), kind, state, terminal, "QRSRV001", "000500", "RRN000000500", amount,
                null);
    }
}
