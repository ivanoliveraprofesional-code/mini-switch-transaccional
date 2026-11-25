package dev.miniswitch.router.adapter;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.miniswitch.api.Topics;
import dev.miniswitch.common.auth.AuthorizationRequest;
import dev.miniswitch.common.auth.AuthorizationResponse;
import dev.miniswitch.observability.SwitchTelemetry;
import dev.miniswitch.router.routing.RouterService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.messaging.handler.annotation.SendTo;
import org.springframework.stereotype.Component;

/**
 * Consume auth.requests y responde por el reply topic que indica el gateway (request/reply).
 * La clave del mensaje es el token: todas las solicitudes de una tarjeta caen en la misma particion.
 */
@Component
public class AuthRequestListener {

    private static final Logger log = LoggerFactory.getLogger(AuthRequestListener.class);

    private final RouterService router;
    private final ObjectMapper json;
    private final SwitchTelemetry telemetry;

    public AuthRequestListener(RouterService router, ObjectMapper json, SwitchTelemetry telemetry) {
        this.router = router;
        this.json = json;
        this.telemetry = telemetry;
    }

    @KafkaListener(topics = Topics.AUTH_REQUESTS, groupId = "switch-router")
    @SendTo
    public String onRequest(String payload) throws JsonProcessingException {
        AuthorizationRequest req = json.readValue(payload, AuthorizationRequest.class);
        log.debug("solicitud recibida rrn={}", req.rrn());
        try (var u = telemetry.start("router.route", req.rrn())) {
            u.low("mti", req.mti()).high("rrn", req.rrn()).high("terminal_id", req.terminalId());
            AuthorizationResponse resp = router.route(req);
            u.outcome(resp.responseCode().code())
                    .low("stip", RouterService.lastStandInDecision().map(d -> d.name().toLowerCase()).orElse("none"));
            return json.writeValueAsString(resp);
        }
    }
}
