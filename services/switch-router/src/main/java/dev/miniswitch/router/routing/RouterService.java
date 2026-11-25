package dev.miniswitch.router.routing;

import dev.miniswitch.common.auth.AuthorizationRequest;
import dev.miniswitch.common.auth.AuthorizationResponse;
import dev.miniswitch.common.iso.ResponseCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Ruteo de una autorizacion: BIN → emisor → llamada con deadline.
 * <ul>
 *   <li>sin ruta → 92</li>
 *   <li>emisor caido o sin respuesta en el deadline → STIP ({@link StandInProcessor}): 00 con limites reducidos y
 *       advice 0120 guardado en Kafka antes de responder; si STIP no aplica o el advice no se pudo guardar → 91</li>
 *   <li>emisor rechaza el formato → 30</li>
 * </ul>
 * El router NUNCA origina reversos (ADR 0007): solo el gateway.
 */
public final class RouterService {

    private static final Logger log = LoggerFactory.getLogger(RouterService.class);

    private final Supplier<RoutingTable> table;
    private final IssuerGateway issuers;
    private final Duration issuerDeadline;
    private final StandInProcessor stip;
    private final AdviceSink advices;

    public RouterService(Supplier<RoutingTable> table, IssuerGateway issuers, Duration issuerDeadline) {
        this(table, issuers, issuerDeadline, StandInProcessor.disabled(), AdviceSink.NONE);
    }

    public RouterService(Supplier<RoutingTable> table, IssuerGateway issuers, Duration issuerDeadline,
                         StandInProcessor stip, AdviceSink advices) {
        this.table = table;
        this.issuers = issuers;
        this.issuerDeadline = issuerDeadline;
        this.stip = stip;
        this.advices = advices;
    }

    /** Ultima decision de STIP (para telemetria del listener); vacio si no hubo STIP. */
    private static final ThreadLocal<StandInProcessor.Decision> LAST_STIP = new ThreadLocal<>();

    public static Optional<StandInProcessor.Decision> lastStandInDecision() {
        return Optional.ofNullable(LAST_STIP.get());
    }

    private AuthorizationResponse standIn(String issuer, AuthorizationRequest req) {
        StandInProcessor.Result r = stip.decide(req);
        LAST_STIP.set(r.decision());
        if (!r.approved()) {
            log.warn("STIP no aplica para rrn={} ({}): 91", req.rrn(), r.decision());
            return AuthorizationResponse.declined(ResponseCode.ISSUER_UNAVAILABLE, req);
        }
        if (!advices.store(new AdviceSink.Advice(req, r.authorizationId()))) {
            stip.undo(req);
            LAST_STIP.set(null);
            log.error("STIP aprobado para rrn={} pero el advice no se pudo guardar: se anula y responde 91", req.rrn());
            return AuthorizationResponse.declined(ResponseCode.ISSUER_UNAVAILABLE, req);
        }
        log.warn("STIP aprobado en nombre de {} rrn={} auth={}", issuer, req.rrn(), r.authorizationId());
        return new AuthorizationResponse(ResponseCode.APPROVED, r.authorizationId(), req.rrn(), req.stan(), null,
                true);
    }

    /** Reenvia un advice de STIP al emisor (forward del SAF). Las fallas se propagan para reintentar. */
    public Optional<AuthorizationResponse> advise(AdviceSink.Advice advice)
            throws IssuerGateway.IssuerUnavailableException, IssuerGateway.IssuerRejectedRequestException {
        Optional<String> issuer = table.get().resolve(advice.original().panToken().value());
        if (issuer.isEmpty()) {
            log.error("advice sin ruta para rrn={}: se descarta (revisar tabla de ruteo)", advice.original().rrn());
            return Optional.empty();
        }
        return Optional.of(issuers.advise(issuer.get(), advice.original(), advice.authorizationId(), issuerDeadline));
    }

    public AuthorizationResponse route(AuthorizationRequest req) {
        LAST_STIP.remove();
        RoutingTable current = table.get();
        Optional<String> issuer = current.resolve(req.panToken().value());
        if (issuer.isEmpty()) {
            log.warn("sin ruta para BIN {} (tabla {})", req.panToken().bin(), current.version());
            return AuthorizationResponse.declined(ResponseCode.UNABLE_TO_ROUTE, req);
        }
        try {
            AuthorizationResponse resp = issuers.authorize(issuer.get(), req, issuerDeadline);
            log.info("rrn={} emisor={} tabla={} -> {}", req.rrn(), issuer.get(), current.version(),
                    resp.responseCode().code());
            return resp;
        } catch (IssuerGateway.IssuerUnavailableException e) {
            log.error("emisor {} no disponible para rrn={}: {}", issuer.get(), req.rrn(), e.getMessage());
            return standIn(issuer.get(), req);
        } catch (IssuerGateway.IssuerRejectedRequestException e) {
            log.error("emisor {} rechazo el formato de rrn={}", issuer.get(), req.rrn());
            return AuthorizationResponse.declined(ResponseCode.FORMAT_ERROR, req);
        }
    }

    /**
     * Reenvia un reverso del SAF (spec M2). A diferencia de {@link #route}, las fallas del emisor se propagan: el
     * consumidor de {@code auth.reversals} reintenta con backoff sin confirmar el offset hasta el acuse.
     *
     * @return el acuse del emisor, o vacio si no hay ruta (la original tampoco llego a un emisor: nada que reversar)
     */
    public Optional<AuthorizationResponse> reverse(AuthorizationRequest reversal)
            throws IssuerGateway.IssuerUnavailableException, IssuerGateway.IssuerRejectedRequestException {
        RoutingTable current = table.get();
        Optional<String> issuer = current.resolve(reversal.panToken().value());
        if (issuer.isEmpty()) {
            log.warn("reverso sin ruta para BIN {} (tabla {}): se descarta", reversal.panToken().bin(),
                    current.version());
            return Optional.empty();
        }
        AuthorizationResponse ack = issuers.reverse(issuer.get(), reversal, issuerDeadline);
        log.info("reverso rrn={} emisor={} tabla={} -> {}", reversal.rrn(), issuer.get(), current.version(),
                ack.responseCode().code());
        return Optional.of(ack);
    }
}
