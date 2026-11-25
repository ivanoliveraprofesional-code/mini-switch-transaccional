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
 *   <li>emisor caido o sin respuesta en el deadline → 91 (M2: STIP con limites reducidos + advice 0120)</li>
 *   <li>emisor rechaza el formato → 30</li>
 * </ul>
 * El router NUNCA origina reversos (ADR 0007): solo el gateway.
 */
public final class RouterService {

    private static final Logger log = LoggerFactory.getLogger(RouterService.class);

    private final Supplier<RoutingTable> table;
    private final IssuerGateway issuers;
    private final Duration issuerDeadline;

    public RouterService(Supplier<RoutingTable> table, IssuerGateway issuers, Duration issuerDeadline) {
        this.table = table;
        this.issuers = issuers;
        this.issuerDeadline = issuerDeadline;
    }

    public AuthorizationResponse route(AuthorizationRequest req) {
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
            return AuthorizationResponse.declined(ResponseCode.ISSUER_UNAVAILABLE, req);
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
