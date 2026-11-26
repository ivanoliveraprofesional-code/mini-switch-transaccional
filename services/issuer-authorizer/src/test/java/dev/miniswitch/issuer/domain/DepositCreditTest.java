package dev.miniswitch.issuer.domain;

import dev.miniswitch.common.auth.AuthorizationRequest;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Aceptacion del credito 0220 de depositos QR verificados (spec M3, C1–C6; `Switch.credit` en Lean). */
class DepositCreditTest {

    static final String TOKEN = "4111110000001112";
    static final String ACC = "ACC-0001";

    private final Clock clock = Clock.fixed(Instant.parse("2026-11-25T13:49:00Z"), ZoneId.of("America/Argentina/Buenos_Aires"));
    private InMemoryIssuerStore store;
    private AuthorizationEngine engine;

    @BeforeEach
    void setUp() {
        store = new InMemoryIssuerStore();
        engine = new AuthorizationEngine(store, store, clock, () -> "AUTH01");
        store.addCard(TOKEN, ACC, 50_000);
        new FundingService(store, store, clock).fund(ACC, 1_000, "alta");
    }

    static AuthorizationRequest credit(String stan, String token, long amount) {
        return new AuthorizationRequest("0220", "210000", new PanToken(token), Money.of(amount, "032"),
                "1125134900", stan, "104900", "1125", "533010" + stan, "QRSRV001", "ATM00001", null);
    }

    @Test
    void c1_unDepositoVerificadoAcreditaContraLaCajaDeTerminalesYQuedaDisponible() {
        var resp = engine.credit(credit("000001", TOKEN, 25_000));
        assertThat(resp.responseCode()).isEqualTo(ResponseCode.APPROVED);
        assertThat(resp.availableBalance()).isEqualTo(26_000L);
        assertThat(store.balanceOf(ACC)).isEqualTo(26_000);
        assertThat(store.balanceOf(SystemAccounts.ATM_CASH)).isEqualTo(-25_000);
        assertThat(store.journals().getLast().journal().kind()).isEqualTo(JournalKind.DEPOSIT);
        assertThat(store.totalSum()).isZero();
        assertThat(store.outbox()).anyMatch(e -> e.type().equals("DepositCredited"));
    }

    @Test
    void c2_reintentarElMismoCreditoNoAcreditaDosVeces() {
        var first = engine.credit(credit("000001", TOKEN, 25_000));
        var again = engine.credit(credit("000001", TOKEN, 25_000));
        assertThat(again).isEqualTo(first);
        assertThat(store.balanceOf(ACC)).isEqualTo(26_000);
    }

    @Test
    void c3_mismaClaveConOtroImporteEs94SinEfecto() {
        engine.credit(credit("000001", TOKEN, 25_000));
        assertThat(engine.credit(credit("000001", TOKEN, 99_000)).responseCode())
                .isEqualTo(ResponseCode.DUPLICATE_TRANSMISSION);
        assertThat(store.balanceOf(ACC)).isEqualTo(26_000);
    }

    @Test
    void c4_importeCeroEs13YTarjetaDesconocidaEs14SinTocarElLedger() {
        assertThat(engine.credit(credit("000001", TOKEN, 0)).responseCode()).isEqualTo(ResponseCode.INVALID_AMOUNT);
        assertThat(engine.credit(credit("000002", "4111119999999999", 5_000)).responseCode())
                .isEqualTo(ResponseCode.INVALID_CARD);
        assertThat(store.journals()).hasSize(1); // solo el fondeo inicial
    }

    @Test
    void c5_unDepositoNuncaSeAutorizaComo0200() {
        var deposit0200 = new AuthorizationRequest("0200", "210000", new PanToken(TOKEN), Money.of(5_000, "032"),
                "1125134900", "000003", "104900", "1125", "533010000003", "ATM00001", null, null);
        assertThat(engine.authorize(deposit0200).responseCode()).isEqualTo(ResponseCode.INVALID_TRANSACTION);
        assertThat(store.balanceOf(ACC)).isEqualTo(1_000);
        assertThat(store.holds()).isEmpty();
    }

    @Test
    void c6_unRetiroNoEntraPorLaViaDelCreditoNiUnCreditoPorLaDeAutorizacion() {
        var withdrawal = new AuthorizationRequest("0220", "011000", new PanToken(TOKEN), Money.of(5_000, "032"),
                "1125134900", "000004", "104900", "1125", "533010000004", "ATM00001", null, null);
        assertThatThrownBy(() -> engine.credit(withdrawal)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> engine.authorize(credit("000005", TOKEN, 1))).isInstanceOf(IllegalArgumentException.class);
    }
}
