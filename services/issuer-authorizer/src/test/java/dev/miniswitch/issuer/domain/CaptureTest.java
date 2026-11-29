package dev.miniswitch.issuer.domain;

import dev.miniswitch.common.auth.AuthorizationRequest;
import dev.miniswitch.common.iso.ResponseCode;
import dev.miniswitch.common.money.Money;
import dev.miniswitch.common.pan.PanToken;
import dev.miniswitch.issuer.domain.AuthorizationEngine.CaptureEffect;
import dev.miniswitch.issuer.domain.AuthorizationEngine.ReversalEffect;
import dev.miniswitch.issuer.ledger.JournalKind;
import dev.miniswitch.issuer.ledger.SystemAccounts;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Aceptacion del clearing del emisor (spec M5, K1–K8; `Switch.capture` en Lean). */
class CaptureTest {

    static final String TOKEN = "4111110000001112";
    static final String ACC = "ACC-0001";
    static final LocalDate TODAY = LocalDate.of(2026, 11, 25);

    private final Clock clock = Clock.fixed(Instant.parse("2026-11-25T13:49:00Z"), ZoneId.of("America/Argentina/Buenos_Aires"));
    private InMemoryIssuerStore store;
    private AuthorizationEngine engine;
    private ClearingService clearing;
    private FundingService funding;

    @BeforeEach
    void setUp() {
        store = new InMemoryIssuerStore();
        engine = new AuthorizationEngine(store, store, clock, () -> "AUTH01");
        clearing = new ClearingService(store, engine);
        funding = new FundingService(store, store, clock);
        store.addCard(TOKEN, ACC, 50_000);
        funding.fund(ACC, 30_000, "alta");
    }

    static AuthorizationRequest withdrawal(String stan, long amount) {
        return new AuthorizationRequest("0200", "011000", new PanToken(TOKEN), Money.of(amount, "032"),
                "1125134900", stan, "104900", "1125", "533010" + stan, "ATM00001", null, null);
    }

    @Test
    void k1_laCapturaPasaElHoldALaLiquidacionSinTocarAlCliente() {
        engine.authorize(withdrawal("000001", 10_000));
        var summary = clearing.captureDay(TODAY);
        assertThat(summary.captured()).isEqualTo(1);
        assertThat(summary.capturedAmount()).isEqualTo(10_000);
        assertThat(store.balanceOf(ACC)).isEqualTo(20_000);
        assertThat(store.balanceOf(SystemAccounts.HOLDS)).isZero();
        assertThat(store.balanceOf(SystemAccounts.SETTLEMENT)).isEqualTo(10_000);
        assertThat(store.journals().getLast().journal().kind()).isEqualTo(JournalKind.CAPTURE);
        assertThat(store.holds()).isEmpty();
        assertThat(store.captured()).hasSize(1);
        assertThat(store.outbox()).anyMatch(e -> e.type().equals("HoldCaptured"));
        assertThat(store.totalSum()).isZero();
    }

    @Test
    void k2_correrElClearingDosVecesNoCapturaNadaNuevo() {
        engine.authorize(withdrawal("000001", 10_000));
        clearing.captureDay(TODAY);
        int journals = store.journals().size();
        assertThat(clearing.captureDay(TODAY).captured()).isZero();
        var again = engine.capture(withdrawal("000001", 10_000).idempotencyKey(), TODAY);
        assertThat(again.effect()).isEqualTo(CaptureEffect.ALREADY_CAPTURED);
        assertThat(again.code()).isEqualTo(ResponseCode.APPROVED);
        assertThat(store.journals()).hasSize(journals);
    }

    @Test
    void k3_unReversoDespuesDelClearingNoDevuelvePlata() {
        AuthorizationRequest original = withdrawal("000001", 10_000);
        engine.authorize(original);
        clearing.captureDay(TODAY);
        var rev = engine.reverse(original.asReversal());
        assertThat(rev.effect()).isEqualTo(ReversalEffect.NO_EFFECT);
        assertThat(rev.response().responseCode()).isEqualTo(ResponseCode.APPROVED);
        assertThat(store.balanceOf(ACC)).isEqualTo(20_000);
    }

    @Test
    void k4_unHoldLiberadoOInexistenteNoSeCaptura() {
        AuthorizationRequest original = withdrawal("000001", 10_000);
        engine.authorize(original);
        engine.reverse(original.asReversal());
        assertThat(engine.capture(original.idempotencyKey(), TODAY).code()).isEqualTo(ResponseCode.UNABLE_TO_LOCATE);
        assertThat(engine.capture(withdrawal("000099", 1).idempotencyKey(), TODAY).effect())
                .isEqualTo(CaptureEffect.NOT_FOUND);
        assertThat(clearing.captureDay(TODAY).captured()).isZero();
    }

    @Test
    void k5_trasUnReversoParcialSeCapturaSoloLoDispensado() {
        AuthorizationRequest original = withdrawal("000001", 10_000);
        engine.authorize(original);
        engine.reverse(original.asReversal().withReplacementAmount(4_000));
        assertThat(clearing.captureDay(TODAY).capturedAmount()).isEqualTo(4_000);
        assertThat(store.balanceOf(ACC)).isEqualTo(26_000);
        assertThat(store.balanceOf(SystemAccounts.SETTLEMENT)).isEqualTo(4_000);
    }

    @Test
    void k6_unHoldDeStipSinCoberturaQuedaComoExposicionHastaQueLaCuentaLoCubre() {
        store.addCard("5500000000000005", "ACC-0002", 1_000_000);
        funding.fund("ACC-0002", 1_000, "alta");
        AuthorizationRequest stip = new AuthorizationRequest("0200", "011000", new PanToken("5500000000000005"),
                Money.of(5_000, "032"), "1125134900", "000007", "104900", "1125", "533010000007", "ATM00001", null,
                null);
        engine.advise(stip, "S00001");
        var first = clearing.captureDay(TODAY);
        assertThat(first.uncovered()).isEqualTo(1);
        assertThat(first.uncoveredAmount()).isEqualTo(5_000);
        assertThat(engine.capture(stip.idempotencyKey(), TODAY).code()).isEqualTo(ResponseCode.INSUFFICIENT_FUNDS);
        funding.fund("ACC-0002", 4_000, "cobranza");
        assertThat(clearing.captureDay(TODAY).captured()).isEqualTo(1);
        assertThat(store.balanceOf("ACC-0002")).isZero();
    }

    @Test
    void k7_loCapturadoHoySigueContandoParaElLimiteDiario() {
        store.addCard("4111110000002227", "ACC-0003", 15_000);
        funding.fund("ACC-0003", 100_000, "alta");
        AuthorizationRequest first = new AuthorizationRequest("0200", "011000", new PanToken("4111110000002227"),
                Money.of(10_000, "032"), "1125134900", "000011", "104900", "1125", "533010000011", "ATM00001", null,
                null);
        engine.authorize(first);
        clearing.captureDay(TODAY);
        AuthorizationRequest second = new AuthorizationRequest("0200", "011000", new PanToken("4111110000002227"),
                Money.of(10_000, "032"), "1125134900", "000012", "104900", "1125", "533010000012", "ATM00001", null,
                null);
        assertThat(engine.authorize(second).responseCode()).isEqualTo(ResponseCode.EXCEEDS_WITHDRAWAL_LIMIT);
    }

    /** Una falla de la base que el adaptador marca transitoria. */
    static final class Transitoria extends RuntimeException {
        Transitoria() {
            super("lock de la cabeza de la cadena pasado el timeout");
        }
    }

    /** Store que falla las primeras {@code n} veces que se pide el lock de un hold (antes de cualquier efecto). */
    static final class LockLento extends InMemoryIssuerStore {
        int fallas;

        LockLento(int fallas) {
            this.fallas = fallas;
        }

        @Override
        public java.util.Optional<Hold> lockActiveHold(java.util.UUID holdId) {
            if (fallas > 0) {
                fallas--;
                throw new Transitoria();
            }
            return super.lockActiveHold(holdId);
        }
    }

    @Test
    void k9_unaFallaTransitoriaDeLaBaseSeReintentaYNoTiraLaCorrida() {
        LockLento lento = new LockLento(ClearingService.ATTEMPTS - 1);
        var e = new AuthorizationEngine(lento, lento, clock, () -> "AUTH01");
        lento.addCard(TOKEN, ACC, 50_000);
        new FundingService(lento, lento, clock).fund(ACC, 30_000, "alta");
        assertThat(e.authorize(withdrawal("000001", 10_000)).responseCode()).isEqualTo(ResponseCode.APPROVED);
        var reintenta = new ClearingService(lento, e, 1, x -> x instanceof Transitoria);
        assertThat(reintenta.captureDay(TODAY).captured()).isEqualTo(1);
        assertThat(lento.fallas).isZero();

        // una que no es transitoria, o que sigue fallando despues de los intentos, si corta (y se repite la corrida)
        LockLento siempre = new LockLento(ClearingService.ATTEMPTS);
        var e2 = new AuthorizationEngine(siempre, siempre, clock, () -> "AUTH01");
        siempre.addCard(TOKEN, ACC, 50_000);
        new FundingService(siempre, siempre, clock).fund(ACC, 30_000, "alta");
        e2.authorize(withdrawal("000001", 10_000));
        assertThatThrownBy(() -> new ClearingService(siempre, e2, 1, x -> x instanceof Transitoria).captureDay(TODAY))
                .isInstanceOf(Transitoria.class);
        siempre.fallas = 1;
        assertThatThrownBy(() -> new ClearingService(siempre, e2, 1).captureDay(TODAY))
                .as("sin predicado nada es transitorio").isInstanceOf(Transitoria.class);
        assertThat(new ClearingService(siempre, e2, 1).captureDay(TODAY).captured()).as("la corrida se repite")
                .isEqualTo(1);
    }

    @Test
    void k8_elClearingDeUnDiaNoCapturaHoldsDeDiasPosteriores() {
        engine.authorize(withdrawal("000001", 10_000));
        assertThat(clearing.captureDay(TODAY.minusDays(1)).captured()).isZero();
        assertThat(store.holds()).hasSize(1);
        assertThat(clearing.purgeProcessed(330)).isZero();
        var withHold = engine.authorize(withdrawal("000002", 1_000));
        assertThat(withHold.responseCode()).isEqualTo(ResponseCode.APPROVED);
        assertThat(clearing.captureDay(TODAY, java.util.Set.of(ClearingService.ref("ATM00001", "000002"))).captured())
                .as("excluido por qr-service").isEqualTo(1);
        assertThat(store.holds()).singleElement().extracting(Hold::stan).isEqualTo("000002");
    }
}
