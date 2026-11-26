package dev.miniswitch.tls.grpc;

import dev.miniswitch.tls.IdentityVerifier;
import dev.miniswitch.tls.PeerIdentity;
import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Allowlist por identidad del certificado del cliente y por metodo (ADR 0018). Lo que no esta en la tabla se niega
 * (denegar por defecto). La identidad aceptada queda en el {@link Context} gRPC ({@link #PEER}).
 */
public final class GrpcAllowlist implements ServerInterceptor {

    private static final Logger log = LoggerFactory.getLogger(GrpcAllowlist.class);

    public static final Context.Key<PeerIdentity> PEER = Context.key("switch-peer-identity");

    /** Para metricas: metodo, identidad (o "none") y resultado ("allowed" / "denied"). */
    public interface Listener {
        void record(String method, String identity, String outcome);

        Listener NONE = (m, i, o) -> {
        };
    }

    private final Map<String, Set<PeerIdentity>> allowed;
    private final IdentityVerifier verifier;
    private final Listener listener;

    /** {@code allowed}: nombre corto del metodo ({@code Authorize}) → identidades permitidas. */
    public GrpcAllowlist(Map<String, Set<PeerIdentity>> allowed, IdentityVerifier verifier, Listener listener) {
        this.allowed = Map.copyOf(allowed);
        this.verifier = verifier;
        this.listener = listener;
    }

    @Override
    public <Q, R> ServerCall.Listener<Q> interceptCall(ServerCall<Q, R> call, Metadata headers,
                                                       ServerCallHandler<Q, R> next) {
        String method = call.getMethodDescriptor().getBareMethodName();
        Optional<PeerIdentity> peer = peer(call.getAttributes().get(Grpc.TRANSPORT_ATTR_SSL_SESSION));
        Set<PeerIdentity> permitted = method == null ? Set.of() : allowed.getOrDefault(method, Set.of());
        if (peer.isEmpty() || !permitted.contains(peer.get())) {
            String who = peer.map(PeerIdentity::shortForm).orElse("none");
            listener.record(String.valueOf(method), who, "denied");
            log.warn("gRPC {}: identidad {} no autorizada (ADR 0018)", method, who);
            call.close(Status.PERMISSION_DENIED.withDescription("identidad no autorizada"), new Metadata());
            return new ServerCall.Listener<>() {
            };
        }
        listener.record(method, peer.get().shortForm(), "allowed");
        return Contexts.interceptCall(Context.current().withValue(PEER, peer.get()), call, headers, next);
    }

    private Optional<PeerIdentity> peer(SSLSession session) {
        if (session == null) {
            return Optional.empty();
        }
        try {
            return verifier.identify(session.getPeerCertificates());
        } catch (SSLPeerUnverifiedException e) {
            return Optional.empty();
        }
    }
}
