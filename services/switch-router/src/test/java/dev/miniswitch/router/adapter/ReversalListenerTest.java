package dev.miniswitch.router.adapter;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.miniswitch.common.auth.AuthorizationRequest;
import dev.miniswitch.common.auth.AuthorizationResponse;
import dev.miniswitch.common.iso.ResponseCode;
import dev.miniswitch.common.money.Money;
import dev.miniswitch.common.pan.PanToken;
import dev.miniswitch.observability.SwitchTelemetry;
import dev.miniswitch.router.routing.IssuerGateway;
import dev.miniswitch.router.routing.RouterService;
import dev.miniswitch.router.routing.RoutingTable;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Lado "forward" del SAF de reversos en el router (spec M2). */
class ReversalListenerTest {

    /** Como el ObjectMapper de Spring Boot: ignora propiedades derivadas (isPositive, isReversal) en el JSON. */
    final ObjectMapper json = new ObjectMapper().findAndRegisterModules()
            .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    final List<AuthorizationRequest> delivered = new ArrayList<>();
    String mode = "ok";

    final IssuerGateway issuers = new IssuerGateway() {
        @Override
        public AuthorizationResponse authorize(String issuerId, AuthorizationRequest request, Duration deadline) {
            throw new AssertionError("un reverso nunca va por authorize");
        }

        @Override
        public AuthorizationResponse advise(String issuerId, AuthorizationRequest original, String auth,
                                            Duration deadline)
                throws IssuerUnavailableException, IssuerRejectedRequestException {
            return reverse(issuerId, original, deadline);
        }

        @Override
        public AuthorizationResponse reverse(String issuerId, AuthorizationRequest reversal, Duration deadline)
                throws IssuerUnavailableException, IssuerRejectedRequestException {
            switch (mode) {
                case "down" -> throw new IssuerUnavailableException("UNAVAILABLE");
                case "rejected" -> throw new IssuerRejectedRequestException("INVALID_ARGUMENT");
                default -> {
                    delivered.add(reversal);
                    return new AuthorizationResponse(ResponseCode.APPROVED, "000000", reversal.rrn(),
                            reversal.stan(), null, false);
                }
            }
        }
    };

    final RouterService router = new RouterService(
            () -> new RoutingTable("t1", List.of(new RoutingTable.Route("411111", "issuer-a"))), issuers,
            Duration.ofSeconds(8));
    final ReversalListener listener = new ReversalListener(router, json, SwitchTelemetry.noop());

    static AuthorizationRequest reversal(String token) {
        return new AuthorizationRequest("0420", "011000", new PanToken(token), Money.of(1_000, "032"),
                "1125134900", "000001", "104900", "1125", "533010000001", "ATM00001", null, null);
    }

    @Test
    void reenviaElReversoAlEmisorDeSuBin() throws Exception {
        listener.onReversal(json.writeValueAsString(reversal("4111110000001112")));
        assertThat(delivered).singleElement().satisfies(r -> assertThat(r.mti()).isEqualTo("0420"));
    }

    @Test
    void sinRutaSeDescartaPorqueLaOriginalTampocoLlegoAUnEmisor() throws Exception {
        listener.onReversal(json.writeValueAsString(reversal("6011000000000005")));
        assertThat(delivered).isEmpty();
        assertThat(router.reverse(reversal("6011000000000005"))).isEmpty();
    }

    @Test
    void emisorCaidoPropagaLaExcepcionParaQueElSafReintente() {
        mode = "down";
        assertThatThrownBy(() -> listener.onReversal(json.writeValueAsString(reversal("4111110000001112"))))
                .isInstanceOf(IssuerGateway.IssuerUnavailableException.class);
    }

    @Test
    void rechazoDeFormatoPropagaParaIrALaDlt() {
        mode = "rejected";
        assertThatThrownBy(() -> listener.onReversal(json.writeValueAsString(reversal("4111110000001112"))))
                .isInstanceOf(IssuerGateway.IssuerRejectedRequestException.class);
    }

    // ---- advices de STIP: mismo esquema de forward ----

    final AdviceListener adviceListener = new AdviceListener(router, json, SwitchTelemetry.noop());

    String advicePayload(String token) throws Exception {
        return json.writeValueAsString(new dev.miniswitch.router.routing.AdviceSink.Advice(
                reversal(token).asOriginal(), "S12345"));
    }

    @Test
    void elAdviceSeReenviaYLasFallasPropaganParaReintentarODlt() throws Exception {
        adviceListener.onAdvice(advicePayload("4111110000001112"));
        assertThat(delivered).hasSize(1);
        adviceListener.onAdvice(advicePayload("6011000000000005")); // sin ruta: se descarta
        assertThat(delivered).hasSize(1);
        mode = "down";
        assertThatThrownBy(() -> adviceListener.onAdvice(advicePayload("4111110000001112")))
                .isInstanceOf(IssuerGateway.IssuerUnavailableException.class);
        mode = "rejected";
        assertThatThrownBy(() -> adviceListener.onAdvice(advicePayload("4111110000001112")))
                .isInstanceOf(IssuerGateway.IssuerRejectedRequestException.class);
        assertThatThrownBy(() -> adviceListener.onAdvice("{\"authorizationId\":\"S1\"}"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void unMensajeQueNoEsReversoSeRechaza() throws Exception {
        String original = json.writeValueAsString(reversal("4111110000001112").asOriginal());
        assertThatThrownBy(() -> listener.onReversal(original)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> listener.onReversal("{no es json")).isInstanceOf(
                com.fasterxml.jackson.core.JsonProcessingException.class);
    }
}
