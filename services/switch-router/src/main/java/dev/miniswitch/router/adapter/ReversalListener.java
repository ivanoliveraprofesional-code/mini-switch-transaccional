package dev.miniswitch.router.adapter;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.miniswitch.api.Topics;
import dev.miniswitch.common.auth.AuthorizationRequest;
import dev.miniswitch.observability.SwitchTelemetry;
import dev.miniswitch.router.routing.IssuerGateway;
import dev.miniswitch.router.routing.RouterService;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Lado "forward" del store-and-forward de reversos (ADR 0007, spec M2). Consume {@code auth.reversals} y reenvia
 * al emisor. Si el emisor no acusa (caido, deadline), la excepcion hace que el error handler reintente el mismo
 * registro con backoff exponencial <b>sin confirmar el offset</b>: el reverso no se pierde y los de la misma tarjeta
 * (misma particion) no se adelantan. Errores permanentes (formato) van a {@code auth.reversals.DLT}.
 */
@Component
public class ReversalListener {

    private final RouterService router;
    private final ObjectMapper json;
    private final SwitchTelemetry telemetry;

    public ReversalListener(RouterService router, ObjectMapper json, SwitchTelemetry telemetry) {
        this.router = router;
        this.json = json;
        this.telemetry = telemetry;
    }

    @KafkaListener(topics = Topics.AUTH_REVERSALS, groupId = "switch-router-reversals",
            containerFactory = "reversalListenerFactory")
    public void onReversal(String payload) throws JsonProcessingException, IssuerGateway.IssuerUnavailableException,
            IssuerGateway.IssuerRejectedRequestException {
        AuthorizationRequest rev = json.readValue(payload, AuthorizationRequest.class);
        if (!rev.isReversal()) {
            throw new IllegalArgumentException("mensaje que no es un reverso en " + Topics.AUTH_REVERSALS);
        }
        try (var u = telemetry.start("router.reversal", rev.rrn())) {
            u.low("mti", rev.mti()).high("rrn", rev.rrn()).high("terminal_id", rev.terminalId());
            try {
                var ack = router.reverse(rev);
                if (ack.isPresent()) {
                    u.outcome(ack.get().responseCode().code());
                } else {
                    u.low("outcome", "no_route");
                }
            } catch (IssuerGateway.IssuerUnavailableException e) {
                u.low("outcome", "retry");
                throw e;
            } catch (IssuerGateway.IssuerRejectedRequestException e) {
                u.low("outcome", "dead_letter");
                throw e;
            }
        }
    }
}
