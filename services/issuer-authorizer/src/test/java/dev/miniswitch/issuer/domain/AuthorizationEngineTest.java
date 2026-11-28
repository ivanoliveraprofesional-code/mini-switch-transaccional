package dev.miniswitch.issuer.domain;

import dev.miniswitch.common.auth.AuthorizationRequest;
import dev.miniswitch.common.auth.AuthorizationResponse;
import dev.miniswitch.common.iso.ResponseCode;
import dev.miniswitch.common.money.Money;
import dev.miniswitch.common.pan.PanToken;
import dev.miniswitch.issuer.ledger.JournalKind;
import dev.miniswitch.issuer.ledger.SystemAccounts;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;

/** Tests de aceptacion de docs/specs/M1-autorizacion-0200.md (criterios A1..A9). */
class AuthorizationEngineTest {

    static final String TOKEN = "4111110000001112";
    static final String ACC = "ACC-0001";

    private final Clock clock = Clock.fixed(Instant.parse("2026-11-25T13:49:00Z"), ZoneId.of("America/Argentina/Buenos_Aires"));
    private InMemoryIssuerStore store;
    private AuthorizationEngine engine;

    @BeforeEach
    void setUp() {
        store = new InMemoryIssuerStore();
        engine = new AuthorizationEngine(store, store, clock);
        store.addCard(TOKEN, ACC, 50_000);
        new FundingService(store, store, clock).fund(ACC, 30_000, "alta");
    }

    static AuthorizationRequest withdrawal(String stan, long amount) {
        return withdrawal(TOKEN, stan, amount);
    }

    static AuthorizationRequest withdrawal(String token, String stan, long amount) {
        return new AuthorizationRequest("0200", "011000", new PanToken(token), Money.of(amount, "032"),
                "1125134900", stan, "104900", "1125", "5330100" + stan.substring(1), "ATM00001", null, null);
    }

    @Test
    void a1_retiroAprobadoCreaHoldYDescuentaDisponible() {
        AuthorizationResponse r = engine.authorize(withdrawal("000001", 10_000));
        assertThat(r.responseCode()).isEqualTo(ResponseCode.APPROVED);
        assertThat(r.authorizationId()).hasSize(6);
        assertThat(r.availableBalance()).isEqualTo(20_000);
        assertThat(store.balanceOf(ACC)).isEqualTo(20_000);
        assertThat(store.heldFor(ACC)).isEqualTo(10_000);
        assertThat(store.balanceOf(SystemAccounts.HOLDS)).isEqualTo(10_000);
        assertThat(store.journals()).extracting(j -> j.journal().kind())
                .containsExactly(JournalKind.FUNDING, JournalKind.HOLD);
        assertThat(store.outbox()).singleElement().satisfies(e -> {
            assertThat(e.type()).isEqualTo("HoldPlaced");
            assertThat(e.aggregateId()).isEqualTo(ACC);
        });
        assertThat(store.totalSum()).isZero();
    }

    @Test
    void a2_duplicadoDevuelveLaMismaRespuestaSinSegundoEfecto() {
        AuthorizationResponse first = engine.authorize(withdrawal("000001", 10_000));
        AuthorizationRequest repeat = new AuthorizationRequest("0201", "011000", new PanToken(TOKEN),
                Money.of(10_000, "032"), "1125134930", "000001", "104900", "1125", "533010000001", "ATM00001", null, null);
        AuthorizationResponse second = engine.authorize(repeat);
        assertThat(second).isEqualTo(first);
        assertThat(store.journals()).hasSize(2);
        assertThat(store.holds()).hasSize(1);
    }

    @Test
    void a3_mismaClaveConDistintoContenidoEs94SinEfecto() {
        engine.authorize(withdrawal("000001", 10_000));
        AuthorizationResponse collision = engine.authorize(withdrawal("000001", 5_000));
        assertThat(collision.responseCode()).isEqualTo(ResponseCode.DUPLICATE_TRANSMISSION);
        assertThat(store.holds()).hasSize(1);
        // y la respuesta original sigue disponible para el duplicado legitimo
        assertThat(engine.authorize(withdrawal("000001", 10_000)).responseCode()).isEqualTo(ResponseCode.APPROVED);
    }

    @Test
    void a4_fondosInsuficientes51() {
        AuthorizationResponse r = engine.authorize(withdrawal("000001", 30_001));
        assertThat(r.responseCode()).isEqualTo(ResponseCode.INSUFFICIENT_FUNDS);
        assertThat(store.holds()).isEmpty();
        assertThat(store.balanceOf(ACC)).isEqualTo(30_000);
    }

    @Test
    void a5_limiteDiarioExcedido61() {
        new FundingService(store, store, clock).fund(ACC, 100_000, "mas fondos");
        assertThat(engine.authorize(withdrawal("000001", 40_000)).responseCode()).isEqualTo(ResponseCode.APPROVED);
        assertThat(engine.authorize(withdrawal("000002", 10_001)).responseCode())
                .isEqualTo(ResponseCode.EXCEEDS_WITHDRAWAL_LIMIT);
        assertThat(engine.authorize(withdrawal("000003", 10_000)).responseCode()).isEqualTo(ResponseCode.APPROVED);
    }

    /** Regresion (jqwik, IssuerGrpcRobustezProperties): Long.MAX_VALUE desbordaba used + amount y daba INTERNAL. */
    @Test
    void a5b_importeMaximoEsLimiteExcedidoSinEfecto() {
        int antes = store.journals().size();
        assertThat(engine.authorize(withdrawal("000001", Long.MAX_VALUE)).responseCode())
                .isEqualTo(ResponseCode.EXCEEDS_WITHDRAWAL_LIMIT);
        assertThat(store.journals()).hasSize(antes);
    }

    @Test
    void a6_tarjetaInexistente14() {
        assertThat(engine.authorize(withdrawal("4999990000009998", "000001", 100)).responseCode())
                .isEqualTo(ResponseCode.INVALID_CARD);
    }

    @Test
    void a7_importeCero13() {
        assertThat(engine.authorize(withdrawal("000001", 0)).responseCode()).isEqualTo(ResponseCode.INVALID_AMOUNT);
    }

    @Test
    void a8_tarjetaBloqueadaOMonedaDistinta57() {
        store.putCard(new CardAccount(TOKEN, false, ACC, true, "032", 50_000, 0));
        assertThat(engine.authorize(withdrawal("000001", 100)).responseCode())
                .isEqualTo(ResponseCode.TRANSACTION_NOT_PERMITTED);
        store.putCard(new CardAccount(TOKEN, true, ACC, true, "840", 50_000, 0));
        assertThat(engine.authorize(withdrawal("000002", 100)).responseCode())
                .isEqualTo(ResponseCode.TRANSACTION_NOT_PERMITTED);
    }

    @Test
    void a9_consultaDeSaldoNoTocaElLedger() {
        AuthorizationRequest inquiry = new AuthorizationRequest("0200", "311000", new PanToken(TOKEN),
                Money.of(0, "032"), "1125134900", "000009", "104900", "1125", "533010000009", "ATM00001", null, null);
        AuthorizationResponse r = engine.authorize(inquiry);
        assertThat(r.responseCode()).isEqualTo(ResponseCode.APPROVED);
        assertThat(r.availableBalance()).isEqualTo(30_000);
        assertThat(store.journals()).hasSize(1);
    }

    @Test
    void unErrorAMitadDeLaTransaccionNoDejaEfectos() {
        InMemoryIssuerStore failing = new InMemoryIssuerStore() {
            @Override
            public void createHold(Hold hold) {
                throw new IllegalStateException("falla simulada de base");
            }
        };
        failing.addCard(TOKEN, ACC, 50_000);
        new FundingService(failing, failing, clock).fund(ACC, 30_000, "alta");
        AuthorizationEngine e = new AuthorizationEngine(failing, failing, clock);
        try {
            e.authorize(withdrawal("000001", 10_000));
        } catch (IllegalStateException expected) {
            // ok
        }
        assertThat(failing.journals()).hasSize(1);
        assertThat(failing.balanceOf(ACC)).isEqualTo(30_000);
        // y como la clave no quedo registrada, el reintento se procesa normalmente
        assertThat(failing.outbox()).isEmpty();
    }
}
