package dev.miniswitch.router.routing;

import dev.miniswitch.common.auth.AuthorizationRequest;
import dev.miniswitch.common.auth.AuthorizationResponse;
import dev.miniswitch.common.iso.ResponseCode;
import dev.miniswitch.common.money.Money;
import dev.miniswitch.common.pan.PanToken;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** STIP en el router (spec M2): limites, nunca con PIN, advice durable antes de aprobar. */
class StandInTest {

    static final String TOKEN = "4111110000001112";
    final Clock clock = Clock.fixed(Instant.parse("2026-11-25T13:00:00Z"), ZoneOffset.UTC);
    final List<AdviceSink.Advice> stored = new ArrayList<>();
    boolean kafkaDown;
    final AdviceSink sink = advice -> {
        if (kafkaDown) {
            return false;
        }
        stored.add(advice);
        return true;
    };

    final IssuerGateway caido = new IssuerGateway() {
        @Override
        public AuthorizationResponse authorize(String issuerId, AuthorizationRequest request, Duration deadline)
                throws IssuerUnavailableException {
            throw new IssuerUnavailableException("DEADLINE_EXCEEDED");
        }

        @Override
        public AuthorizationResponse reverse(String issuerId, AuthorizationRequest reversal, Duration deadline) {
            throw new UnsupportedOperationException();
        }

        @Override
        public AuthorizationResponse advise(String issuerId, AuthorizationRequest original, String auth,
                                            Duration deadline) {
            return new AuthorizationResponse(ResponseCode.APPROVED, "000000", original.rrn(), original.stan(), null,
                    false);
        }
    };

    RouterService router(StandInProcessor stip) {
        return new RouterService(() -> new RoutingTable("t1", List.of(new RoutingTable.Route("411111", "issuer-a"))),
                caido, Duration.ofSeconds(8), stip, sink);
    }

    static AuthorizationRequest req(String pc, String stan, long amount, String pin) {
        return new AuthorizationRequest("0200", pc, new PanToken(TOKEN), Money.of(amount, "032"), "1125130000", stan,
                "100000", "1125", "RRN" + stan, "POS00001", null, pin);
    }

    @Test
    void compraSinPinDentroDelLimiteSeApruebaEnStipConAdviceGuardado() throws Exception {
        RouterService r = router(new StandInProcessor(true, 20_000, 50_000, clock));
        AuthorizationResponse resp = r.route(req("000000", "000001", 10_000, null));
        assertThat(resp.responseCode()).isEqualTo(ResponseCode.APPROVED);
        assertThat(resp.stoodIn()).isTrue();
        assertThat(resp.authorizationId()).startsWith("S").hasSize(6);
        assertThat(RouterService.lastStandInDecision()).contains(StandInProcessor.Decision.APPROVED);
        assertThat(stored).singleElement().satisfies(a -> {
            assertThat(a.authorizationId()).isEqualTo(resp.authorizationId());
            assertThat(a.original().rrn()).isEqualTo("RRN000001");
        });
        // el forward del advice llega al emisor
        assertThat(r.advise(stored.get(0))).get().satisfies(ack ->
                assertThat(ack.responseCode()).isEqualTo(ResponseCode.APPROVED));
    }

    @Test
    void conPinConsultaOFueraDeLimiteResponde91SinAdvice() {
        RouterService r = router(new StandInProcessor(true, 20_000, 25_000, clock));
        assertThat(r.route(req("011000", "000001", 1_000, "AB12")).responseCode())
                .as("sin emisor no se puede verificar el PIN").isEqualTo(ResponseCode.ISSUER_UNAVAILABLE);
        assertThat(RouterService.lastStandInDecision()).contains(StandInProcessor.Decision.DECLINED_PIN);
        assertThat(r.route(req("311000", "000002", 0, null)).responseCode()).isEqualTo(ResponseCode.ISSUER_UNAVAILABLE);
        assertThat(r.route(req("000000", "000003", 20_001, null)).responseCode())
                .isEqualTo(ResponseCode.ISSUER_UNAVAILABLE);
        assertThat(r.route(req("000000", "000004", 20_000, null)).responseCode()).isEqualTo(ResponseCode.APPROVED);
        assertThat(r.route(req("000000", "000005", 10_000, null)).responseCode())
                .as("acumulado diario 30 000 > 25 000").isEqualTo(ResponseCode.ISSUER_UNAVAILABLE);
        assertThat(stored).hasSize(1);
    }

    @Test
    void siElAdviceNoSePuedeGuardarNoSeApruebaYNoConsumeLimite() {
        StipCounter.InMemory counter = new StipCounter.InMemory();
        StandInProcessor stip = new StandInProcessor(true, 20_000, 20_000, clock, counter);
        RouterService r = router(stip);
        kafkaDown = true;
        assertThat(r.route(req("000000", "000001", 20_000, null)).responseCode())
                .isEqualTo(ResponseCode.ISSUER_UNAVAILABLE);
        assertThat(counter.used(TOKEN, java.time.LocalDate.now(clock))).isZero();
        kafkaDown = false;
        assertThat(r.route(req("000000", "000002", 20_000, null)).responseCode()).isEqualTo(ResponseCode.APPROVED);
    }

    @Test
    void siNoSePuedeRegistrarElAcumuladoNoSeApruebaEnStip() {
        StipCounter caido = new StipCounter() {
            @Override
            public boolean tryReserve(String panToken, java.time.LocalDate day, long amount, long dailyLimit) {
                throw new IllegalStateException("base del router caida");
            }

            @Override
            public void release(String panToken, java.time.LocalDate day, long amount) {
                throw new IllegalStateException("base del router caida");
            }
        };
        RouterService r = router(new StandInProcessor(true, 20_000, 50_000, clock, caido));
        assertThat(r.route(req("000000", "000001", 1_000, null)).responseCode())
                .isEqualTo(ResponseCode.ISSUER_UNAVAILABLE);
        assertThat(RouterService.lastStandInDecision())
                .contains(StandInProcessor.Decision.DECLINED_COUNTER_UNAVAILABLE);
        assertThat(stored).as("sin acumulado registrado no hay advice ni aprobacion").isEmpty();
        // undo con la base caida no explota (queda consumido, del lado conservador)
        new StandInProcessor(true, 20_000, 50_000, clock, caido).undo(req("000000", "000002", 1_000, null));
    }

    @Test
    void deshabilitadoSiempreEs91() {
        RouterService r = router(StandInProcessor.disabled());
        assertThat(r.route(req("000000", "000001", 100, null)).responseCode()).isEqualTo(ResponseCode.ISSUER_UNAVAILABLE);
        assertThat(RouterService.lastStandInDecision()).contains(StandInProcessor.Decision.DISABLED);
    }
}
