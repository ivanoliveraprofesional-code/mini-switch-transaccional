package dev.miniswitch.issuer.adapter.grpc;

import dev.miniswitch.tls.PeerIdentity;

import java.util.Map;
import java.util.Set;

/**
 * Quien puede llamar a cada RPC del emisor (ADR 0018). Lo que no esta aca se niega, incluido el health check gRPC
 * (el health del emisor se consulta por HTTP en el puerto de management). Cambiar esta tabla es una decision de
 * seguridad: se documenta en el ADR.
 */
final class IssuerAccess {

    static final PeerIdentity ROUTER = PeerIdentity.service("switch-router");
    static final PeerIdentity QR = PeerIdentity.service("qr-service");
    static final PeerIdentity RECON = PeerIdentity.service("clearing-recon");

    static final Map<String, Set<PeerIdentity>> ALLOWLIST = Map.of(
            "Authorize", Set.of(ROUTER, QR),
            "Reverse", Set.of(ROUTER, QR),
            "Advise", Set.of(ROUTER),
            "Credit", Set.of(QR),
            "Capture", Set.of(RECON));

    private IssuerAccess() {
    }
}
