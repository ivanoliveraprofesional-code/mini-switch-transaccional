package dev.miniswitch.issuer.domain;

import dev.miniswitch.common.auth.AuthorizationRequest;
import dev.miniswitch.common.iso.ResponseCode;
import dev.miniswitch.common.money.Money;
import dev.miniswitch.common.pan.PanToken;
import dev.miniswitch.issuer.domain.AuthorizationEngine.AdviceEffect;
import dev.miniswitch.issuer.domain.AuthorizationEngine.ReversalEffect;
import dev.miniswitch.issuer.ledger.JournalKind;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Aceptacion de PIN (propuesta A), advices de STIP y reversos parciales (spec M2):
 * P1–P5, S1–S4, R8–R9.
 */
class PinStipPartialTest {

    static final String TOKEN = "4111110000001112";
    static final String ACC = "ACC-0001";
    static final String OK = "00000000000000AA";
    static final String BAD = "00000000000000BB";

    private final Clock clock = Clock.fixed(Instant.parse("2026-11-25T13:49:00Z"), ZoneId.of("America/Argentina/Buenos_Aires"));
    private final AtomicReference<PinVerification.Result> serviceDown = new AtomicReference<>();
    private InMemoryIssuerStore store;
    private AuthorizationEngine engine;

    @BeforeEach
    void setUp() {
        store = new InMemoryIssuerStore();
        PinVerification pins = (token, block, pvv, pvki) -> {
            if (serviceDown.get() != null) {
                return serviceDown.get();
            }
            assertThat(pvv).isEqualTo("4321");
            return OK.equals(block) ? PinVerification.Result.MATCH : PinVerification.Result.MISMATCH;
        };
        engine = new AuthorizationEngine(store, store, clock, () -> "AUTH01", pins);
        store.addCardWithPin(TOKEN, ACC, 50_000, "4321");
        new FundingService(store, store, clock).fund(ACC, 30_000, "alta");
    }

    static AuthorizationRequest withdrawal(String stan, long amount, String pinBlock) {
        return new AuthorizationRequest("0200", "011000", new PanToken(TOKEN), Money.of(amount, "032"),
                "1125134900", stan, "104900", "1125", "533010" + stan, "ATM00001", null, pinBlock);
    }

    // ------------------------------------------------------------------ PIN

    /**
     * Spec M4: el PIN se verifica contra el vault con la transaccion CERRADA (la llamada HTTP no retiene locks). Las
     * reglas no cambian: correcto aprueba, incorrecto 55 y suma un intento.
     */
    @Test
    void p0_elPinSeVerificaFueraDeLaTransaccionYLasReglasNoCambian() {
        java.util.concurrent.atomic.AtomicBoolean enTx = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicInteger llamadasEnTx = new java.util.concurrent.atomic.AtomicInteger();
        TransactionRunner tx = new TransactionRunner() {
            @Override
            public <T> T inTransaction(java.util.function.Supplier<T> work) {
                enTx.set(true);
                try {
                    return store.inTransaction(work);
                } finally {
                    enTx.set(false);
                }
            }
        };
        PinVerification pins = (token, block, pvv, pvki) -> {
            if (enTx.get()) {
                llamadasEnTx.incrementAndGet();
            }
            return OK.equals(block) ? PinVerification.Result.MATCH : PinVerification.Result.MISMATCH;
        };
        AuthorizationEngine e = new AuthorizationEngine(store, tx, clock, () -> "AUTH01", pins);
        assertThat(e.authorize(withdrawal("000901", 1_000, OK)).responseCode()).isEqualTo(ResponseCode.APPROVED);
        assertThat(e.authorize(withdrawal("000902", 1_000, BAD)).responseCode()).isEqualTo(ResponseCode.INCORRECT_PIN);
        assertThat(store.pinTries(TOKEN)).isEqualTo(1);
        assertThat(llamadasEnTx).as("ninguna llamada al vault con la transaccion abierta").hasValue(0);
    }

    @Test
    void p0b_siElPvvCambiaEntreLaVerificacionYLaTransaccionSeVuelveAVerificarAdentro() {
        java.util.concurrent.atomic.AtomicInteger llamadas = new java.util.concurrent.atomic.AtomicInteger();
        PinVerification pins = (token, block, pvv, pvki) -> {
            if (llamadas.incrementAndGet() == 1) {
                store.addCardWithPin(TOKEN, ACC, 50_000, "9999"); // re-PIN en el medio
            }
            return "9999".equals(pvv) && OK.equals(block) ? PinVerification.Result.MATCH
                    : PinVerification.Result.MISMATCH;
        };
        AuthorizationEngine e = new AuthorizationEngine(store, store, clock, () -> "AUTH01", pins);
        assertThat(e.authorize(withdrawal("000903", 1_000, OK)).responseCode())
                .as("se decide con el PVV vigente en la transaccion").isEqualTo(ResponseCode.APPROVED);
        assertThat(llamadas).hasValue(2);
    }

    @Test
    void p1_pinCorrectoApruebaYPinIncorrectoResponde55SinMoverDinero() {
        assertThat(engine.authorize(withdrawal("000001", 1_000, OK)).responseCode()).isEqualTo(ResponseCode.APPROVED);
        assertThat(engine.authorize(withdrawal("000002", 1_000, BAD)).responseCode())
                .isEqualTo(ResponseCode.INCORRECT_PIN);
        assertThat(store.balanceOf(ACC)).isEqualTo(29_000);
        assertThat(store.pinTries(TOKEN)).isEqualTo(1);
    }

    @Test
    void p2_alTercerFalloSeBloqueaCon75YNiElPinCorrectoAutoriza() {
        engine.authorize(withdrawal("000001", 1_000, BAD));
        engine.authorize(withdrawal("000002", 1_000, BAD));
        assertThat(engine.authorize(withdrawal("000003", 1_000, BAD)).responseCode())
                .isEqualTo(ResponseCode.PIN_TRIES_EXCEEDED);
        assertThat(engine.authorize(withdrawal("000004", 1_000, OK)).responseCode())
                .isEqualTo(ResponseCode.PIN_TRIES_EXCEEDED);
        assertThat(store.journals()).hasSize(1);
        assertThat(store.pinTries(TOKEN)).isEqualTo(3);
    }

    @Test
    void p3_unPinCorrectoReseteaElContador() {
        engine.authorize(withdrawal("000001", 1_000, BAD));
        engine.authorize(withdrawal("000002", 1_000, BAD));
        assertThat(engine.authorize(withdrawal("000003", 1_000, OK)).responseCode()).isEqualTo(ResponseCode.APPROVED);
        assertThat(store.pinTries(TOKEN)).isZero();
    }

    @Test
    void p4_sinPinBlockEsUnIntentoFallidoYElReintentoNoSumaOtro() {
        AuthorizationRequest sinPin = withdrawal("000001", 1_000, null);
        assertThat(engine.authorize(sinPin).responseCode()).isEqualTo(ResponseCode.INCORRECT_PIN);
        assertThat(engine.authorize(sinPin).responseCode()).as("idempotente").isEqualTo(ResponseCode.INCORRECT_PIN);
        assertThat(store.pinTries(TOKEN)).isEqualTo(1);
    }

    @Test
    void p5_siElServicioDePinNoRespondeSeRechazaCon96YNoSeCuentaIntento() {
        serviceDown.set(PinVerification.Result.UNAVAILABLE);
        assertThat(engine.authorize(withdrawal("000001", 1_000, OK)).responseCode())
                .isEqualTo(ResponseCode.SYSTEM_MALFUNCTION);
        assertThat(store.pinTries(TOKEN)).isZero();
        assertThat(store.journals()).hasSize(1);
        // sin servicio configurado (default seguro) tampoco se aprueba
        AuthorizationEngine sinServicio = new AuthorizationEngine(store, store, clock);
        serviceDown.set(null);
        assertThat(sinServicio.authorize(withdrawal("000002", 1_000, OK)).responseCode())
                .isEqualTo(ResponseCode.SYSTEM_MALFUNCTION);
    }

    // ------------------------------------------------------------------ STIP

    @Test
    void s1_adviceSinOriginalCreaHoldForzadoAunqueNoAlcanceElSaldo() {
        AuthorizationRequest stip = withdrawal("000010", 45_000, null);
        var r = engine.advise(stip, "S12345");
        assertThat(r.effect()).isEqualTo(AdviceEffect.FORCED_HOLD);
        assertThat(r.response().responseCode()).isEqualTo(ResponseCode.APPROVED);
        assertThat(store.balanceOf(ACC)).as("la red ya entrego el dinero").isEqualTo(-15_000);
        assertThat(store.holds()).singleElement().satisfies(h -> assertThat(h.standIn()).isTrue());
        assertThat(store.totalSum()).isZero();
    }

    @Test
    void s2_laOriginalTardiaRecibeLaAprobacionDeStipSinSegundoDebito() {
        AuthorizationRequest stip = withdrawal("000011", 5_000, OK);
        engine.advise(stip, "S12345");
        var tardia = engine.authorize(stip);
        assertThat(tardia.responseCode()).isEqualTo(ResponseCode.APPROVED);
        assertThat(tardia.authorizationId()).isEqualTo("S12345");
        assertThat(store.holds()).hasSize(1);
        assertThat(store.balanceOf(ACC)).isEqualTo(25_000);
    }

    @Test
    void s3_siElEmisorYaAproboOReversoElAdviceNoDuplica() {
        AuthorizationRequest aprobada = withdrawal("000012", 2_000, OK);
        engine.authorize(aprobada);
        assertThat(engine.advise(aprobada, "S1").effect()).isEqualTo(AdviceEffect.ALREADY_DECIDED);
        AuthorizationRequest reversada = withdrawal("000013", 2_000, OK);
        engine.reverse(reversada.asReversal());
        assertThat(engine.advise(reversada, "S2").effect()).isEqualTo(AdviceEffect.ALREADY_DECIDED);
        assertThat(store.holds()).hasSize(1);
        assertThat(engine.advise(aprobada, "S1").effect()).isEqualTo(AdviceEffect.DUPLICATE);
    }

    @Test
    void s4_siElEmisorLaRechazoTardeElAdviceIgualRetieneYElReversoLaLibera() {
        AuthorizationRequest rechazada = withdrawal("000014", 99_000, OK); // excede el limite: 61
        assertThat(engine.authorize(rechazada).responseCode()).isEqualTo(ResponseCode.EXCEEDS_WITHDRAWAL_LIMIT);
        assertThat(engine.advise(rechazada, "S3").effect()).isEqualTo(AdviceEffect.FORCED_HOLD);
        assertThat(store.balanceOf(ACC)).isEqualTo(-69_000);
        assertThat(engine.reverse(rechazada.asReversal()).effect()).isEqualTo(ReversalEffect.RELEASED);
        assertThat(store.balanceOf(ACC)).isEqualTo(30_000);
        assertThat(engine.advise(withdrawal("000015", 0, null), "S4").effect()).isEqualTo(AdviceEffect.NO_EFFECT);
        assertThatThrownBy(() -> engine.advise(rechazada.asReversal(), "S5")).isInstanceOf(IllegalArgumentException.class);
    }

    // ------------------------------------------------------------------ reverso parcial

    @Test
    void r8_reversoParcialLiberaSoloLoNoDispensado() {
        AuthorizationRequest original = withdrawal("000020", 10_000, OK);
        engine.authorize(original);
        var r = engine.reverse(original.asReversal().withReplacementAmount(4_000));
        assertThat(r.effect()).isEqualTo(ReversalEffect.PARTIAL);
        assertThat(store.balanceOf(ACC)).isEqualTo(26_000);
        assertThat(store.heldFor(ACC)).isEqualTo(4_000);
        assertThat(store.journals()).extracting(j -> j.journal().kind())
                .containsExactly(JournalKind.FUNDING, JournalKind.HOLD, JournalKind.HOLD_RELEASE);
        assertThat(store.outbox().get(1).payload()).containsEntry("releasedAmount", 6_000L)
                .containsEntry("remainingAmount", 4_000L);
        assertThat(store.totalSum()).isZero();
    }

    @Test
    void r9_unDispensadoMayorOIgualAlImporteNoTieneEfecto() {
        AuthorizationRequest original = withdrawal("000021", 10_000, OK);
        engine.authorize(original);
        assertThat(engine.reverse(original.asReversal().withReplacementAmount(10_000)).effect())
                .isEqualTo(ReversalEffect.NO_EFFECT);
        assertThat(store.heldFor(ACC)).isEqualTo(10_000);
        assertThatThrownBy(() -> original.asReversal().withReplacementAmount(-1))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
