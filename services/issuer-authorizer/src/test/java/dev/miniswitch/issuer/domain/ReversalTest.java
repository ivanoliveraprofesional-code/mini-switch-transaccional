package dev.miniswitch.issuer.domain;

import dev.miniswitch.common.auth.AuthorizationRequest;
import dev.miniswitch.common.auth.AuthorizationResponse;
import dev.miniswitch.common.iso.ResponseCode;
import dev.miniswitch.common.money.Money;
import dev.miniswitch.common.pan.PanToken;
import dev.miniswitch.issuer.domain.AuthorizationEngine.ReversalEffect;
import dev.miniswitch.issuer.ledger.JournalKind;
import dev.miniswitch.issuer.ledger.SystemAccounts;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Criterios de aceptacion R1–R7 de docs/specs/M2-reversos.md. */
class ReversalTest {

    static final String TOKEN = "4111110000001112";
    static final String ACC = "ACC-0001";

    private final Clock clock = Clock.fixed(Instant.parse("2026-11-25T13:49:00Z"), ZoneId.of("America/Argentina/Buenos_Aires"));
    private InMemoryIssuerStore store;
    private AuthorizationEngine engine;

    @BeforeEach
    void setUp() {
        store = new InMemoryIssuerStore();
        engine = new AuthorizationEngine(store, store, clock);
        store.addCard(TOKEN, ACC, 20_000);
        new FundingService(store, store, clock).fund(ACC, 30_000, "alta");
    }

    static AuthorizationRequest withdrawal(String stan, long amount) {
        return new AuthorizationRequest("0200", "011000", new PanToken(TOKEN), Money.of(amount, "032"),
                "1125134900", stan, "104900", "1125", "533010" + stan, "ATM00001", null, null);
    }

    @Test
    void r1_reversoDeUnRetiroAprobadoLiberaElHoldYRestauraElDisponible() {
        AuthorizationRequest original = withdrawal("000001", 10_000);
        assertThat(engine.authorize(original).responseCode()).isEqualTo(ResponseCode.APPROVED);
        assertThat(store.balanceOf(ACC)).isEqualTo(20_000);

        var result = engine.reverse(original.asReversal());
        assertThat(result.response().responseCode()).isEqualTo(ResponseCode.APPROVED);
        assertThat(result.effect()).isEqualTo(ReversalEffect.RELEASED);
        assertThat(store.balanceOf(ACC)).isEqualTo(30_000);
        assertThat(store.heldFor(ACC)).isZero();
        assertThat(store.balanceOf(SystemAccounts.HOLDS)).isZero();
        assertThat(store.released()).singleElement().satisfies(h -> assertThat(h.amount()).isEqualTo(10_000));
        assertThat(store.journals()).extracting(j -> j.journal().kind())
                .containsExactly(JournalKind.FUNDING, JournalKind.HOLD, JournalKind.HOLD_RELEASE);
        assertThat(store.outbox()).extracting(OutboxEvent::type).containsExactly("HoldPlaced", "HoldReleased");
        assertThat(store.totalSum()).isZero();
    }

    @Test
    void r2_el0421RepetidoDevuelveElMismoAcuseConUnSoloEfecto() {
        AuthorizationRequest original = withdrawal("000002", 5_000);
        engine.authorize(original);
        AuthorizationRequest rev = original.asReversal();
        AuthorizationResponse first = engine.reverse(rev).response();
        AuthorizationRequest repeat = new AuthorizationRequest("0421", rev.processingCode(), rev.panToken(),
                rev.amount(), "1125135500", rev.stan(), rev.localTime(), rev.localDate(), rev.rrn(), rev.terminalId(),
                null, null);
        var second = engine.reverse(repeat);
        assertThat(second.response()).isEqualTo(first);
        assertThat(second.effect()).isEqualTo(ReversalEffect.DUPLICATE);
        assertThat(store.journals()).hasSize(3);
        assertThat(store.balanceOf(ACC)).isEqualTo(30_000);
    }

    @Test
    void r3_reversoAntesQueLaOriginalDejaLapidaYLaOriginalTardiaSeRechazaCon12() {
        AuthorizationRequest original = withdrawal("000003", 7_000);
        var result = engine.reverse(original.asReversal());
        assertThat(result.response().responseCode()).isEqualTo(ResponseCode.APPROVED);
        assertThat(result.effect()).isEqualTo(ReversalEffect.TOMBSTONE);
        assertThat(store.journals()).hasSize(1);

        AuthorizationResponse tardia = engine.authorize(original);
        assertThat(tardia.responseCode()).isEqualTo(ResponseCode.INVALID_TRANSACTION);
        assertThat(store.journals()).as("saldo intacto").hasSize(1);
        assertThat(store.holds()).isEmpty();
        assertThat(store.balanceOf(ACC)).isEqualTo(30_000);

        AuthorizationRequest otraHuella = withdrawal("000003", 8_000);
        assertThat(engine.authorize(otraHuella).responseCode()).isEqualTo(ResponseCode.DUPLICATE_TRANSMISSION);
    }

    @Test
    void r4_reversoDeUnaOriginalRechazadaEsAcuseSinEfecto() {
        AuthorizationRequest original = withdrawal("000004", 25_000); // limite diario 20 000 -> 61
        assertThat(engine.authorize(original).responseCode()).isEqualTo(ResponseCode.EXCEEDS_WITHDRAWAL_LIMIT);
        var result = engine.reverse(original.asReversal());
        assertThat(result.response().responseCode()).isEqualTo(ResponseCode.APPROVED);
        assertThat(result.effect()).isEqualTo(ReversalEffect.NO_EFFECT);
        assertThat(result.cause()).isEqualTo(AuthorizationEngine.NoEffectCause.ORIGINAL_DECLINED);
        assertThat(store.journals()).hasSize(1);
    }

    @Test
    void r5_reversoConImporteDistintoAlDeLaOriginalNoLiberaNada() {
        AuthorizationRequest original = withdrawal("000005", 6_000);
        engine.authorize(original);
        var result = engine.reverse(withdrawal("000005", 9_999).asReversal());
        assertThat(result.effect()).isEqualTo(ReversalEffect.NO_EFFECT);
        // R1 (spec preparacion-m4): otra huella que la original aprobada = posible fraude o terminal defectuosa
        assertThat(result.cause()).isEqualTo(AuthorizationEngine.NoEffectCause.FINGERPRINT_MISMATCH);
        assertThat(store.heldFor(ACC)).isEqualTo(6_000);
        assertThat(store.balanceOf(ACC)).isEqualTo(24_000);
    }

    @Test
    void r5b_unSegundoReversoConOtraClaveSobreUnHoldYaLiberadoNoTieneEfecto() {
        AuthorizationRequest original = withdrawal("000015", 2_000);
        engine.authorize(original);
        assertThat(engine.reverse(original.asReversal()).effect()).isEqualTo(ReversalEffect.RELEASED);
        var r = original.asReversal();
        var otro = engine.reverse(new AuthorizationRequest("0400", r.processingCode(), r.panToken(), r.amount(),
                r.transmissionDateTime(), r.stan(), r.localTime(), r.localDate(), r.rrn(), r.terminalId(),
                r.cardAcceptorId(), null)); // 0400: otra clave de idempotencia, misma original
        assertThat(otro.effect()).isEqualTo(ReversalEffect.NO_EFFECT);
        assertThat(otro.cause()).isEqualTo(AuthorizationEngine.NoEffectCause.HOLD_NOT_ACTIVE);
        assertThat(engine.reverse(original.asReversal()).cause())
                .as("un duplicado no es un sin efecto").isEqualTo(AuthorizationEngine.NoEffectCause.NONE);
    }

    @Test
    void r6_mismoReversoConOtraHuellaEs94SinEfecto() {
        AuthorizationRequest original = withdrawal("000006", 3_000);
        engine.authorize(original);
        engine.reverse(original.asReversal());
        var colision = engine.reverse(withdrawal("000006", 3_001).asReversal());
        assertThat(colision.response().responseCode()).isEqualTo(ResponseCode.DUPLICATE_TRANSMISSION);
        assertThat(colision.effect()).isEqualTo(ReversalEffect.COLLISION);
        assertThat(store.journals()).hasSize(3);
    }

    @Test
    void r7_unHoldLiberadoDejaDeContarParaElLimiteDiario() {
        AuthorizationRequest primero = withdrawal("000007", 15_000);
        engine.authorize(primero);
        assertThat(engine.authorize(withdrawal("000008", 10_000)).responseCode())
                .isEqualTo(ResponseCode.EXCEEDS_WITHDRAWAL_LIMIT);
        engine.reverse(primero.asReversal());
        assertThat(engine.authorize(withdrawal("000009", 10_000)).responseCode()).isEqualTo(ResponseCode.APPROVED);
    }

    @Test
    void reversoDeUnaConsultaDeSaldoNoTieneEfecto() {
        AuthorizationRequest consulta = new AuthorizationRequest("0200", "311000", new PanToken(TOKEN),
                Money.of(0, "032"), "1125134900", "000010", "104900", "1125", "533010000010", "ATM00001", null, null);
        engine.authorize(consulta);
        assertThat(engine.reverse(consulta.asReversal()).effect()).isEqualTo(ReversalEffect.NO_EFFECT);
    }

    @Test
    void losMtiSeValidan() {
        assertThatThrownBy(() -> engine.reverse(withdrawal("000011", 1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> engine.authorize(withdrawal("000011", 1).asReversal()))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
