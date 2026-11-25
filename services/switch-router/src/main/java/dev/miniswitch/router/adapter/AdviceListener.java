package dev.miniswitch.router.adapter;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.miniswitch.api.Topics;
import dev.miniswitch.observability.SwitchTelemetry;
import dev.miniswitch.router.routing.AdviceSink;
import dev.miniswitch.router.routing.IssuerGateway;
import dev.miniswitch.router.routing.RouterService;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * "Forward" de los advices 0120 de STIP: mismo esquema que los reversos (reintento infinito con backoff sin commit,
 * errores permanentes a {@code auth.advices.DLT}). El emisor es idempotente por la clave del advice.
 */
@Component
public class AdviceListener {

    private final RouterService router;
    private final ObjectMapper json;
    private final SwitchTelemetry telemetry;

    public AdviceListener(RouterService router, ObjectMapper json, SwitchTelemetry telemetry) {
        this.router = router;
        this.json = json;
        this.telemetry = telemetry;
    }

    @KafkaListener(topics = Topics.AUTH_ADVICES, groupId = "switch-router-advices",
            containerFactory = "reversalListenerFactory")
    public void onAdvice(String payload) throws JsonProcessingException, IssuerGateway.IssuerUnavailableException,
            IssuerGateway.IssuerRejectedRequestException {
        AdviceSink.Advice advice = json.readValue(payload, AdviceSink.Advice.class);
        if (advice.original() == null || advice.authorizationId() == null) {
            throw new IllegalArgumentException("advice incompleto");
        }
        try (var u = telemetry.start("router.advice", advice.original().rrn())) {
            u.low("mti", "0120").high("rrn", advice.original().rrn());
            try {
                var ack = router.advise(advice);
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
