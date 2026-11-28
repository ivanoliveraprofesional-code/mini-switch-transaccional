package dev.miniswitch.router.adapter;

import dev.miniswitch.api.AuthorizationMessages;
import dev.miniswitch.api.issuer.v1.IssuerAuthorizationGrpc;
import dev.miniswitch.common.auth.AuthorizationRequest;
import dev.miniswitch.common.auth.AuthorizationResponse;
import dev.miniswitch.router.routing.IssuerGateway;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Cliente gRPC a los emisores. Un canal por emisor (multiplexado HTTP/2). Reintentar es seguro porque
 * el emisor es idempotente, pero dentro del deadline no se reintenta: lo hace la terminal.
 * Los canales van con mTLS e identidad svc/switch-router (ADR 0018): el emisor solo le permite Authorize, Reverse y
 * Advise.
 */
public class GrpcIssuerGateway implements IssuerGateway, AutoCloseable {

    private final Map<String, ManagedChannel> channels;

    public GrpcIssuerGateway(Map<String, ManagedChannel> channels) {
        this.channels = Map.copyOf(channels);
    }

    @Override
    public AuthorizationResponse authorize(String issuerId, AuthorizationRequest request, Duration deadline)
            throws IssuerUnavailableException, IssuerRejectedRequestException {
        return call(issuerId, deadline, stub -> stub.authorize(AuthorizationMessages.toProto(request)));
    }

    @Override
    public AuthorizationResponse reverse(String issuerId, AuthorizationRequest reversal, Duration deadline)
            throws IssuerUnavailableException, IssuerRejectedRequestException {
        return call(issuerId, deadline, stub -> stub.reverse(AuthorizationMessages.toProto(reversal)));
    }

    @Override
    public AuthorizationResponse advise(String issuerId, AuthorizationRequest original, String standInAuthorizationId,
                                        Duration deadline) throws IssuerUnavailableException, IssuerRejectedRequestException {
        return call(issuerId, deadline, stub -> stub.advise(dev.miniswitch.api.issuer.v1.AdviceRequest.newBuilder()
                .setOriginal(AuthorizationMessages.toProto(original))
                .setAuthorizationId(standInAuthorizationId)
                .build()));
    }

    private AuthorizationResponse call(String issuerId, Duration deadline,
            java.util.function.Function<IssuerAuthorizationGrpc.IssuerAuthorizationBlockingStub,
                    dev.miniswitch.api.issuer.v1.AuthorizeResponse> rpc)
            throws IssuerUnavailableException, IssuerRejectedRequestException {
        ManagedChannel channel = channels.get(issuerId);
        if (channel == null) {
            throw new IssuerUnavailableException("emisor sin canal configurado: " + issuerId);
        }
        try {
            var stub = IssuerAuthorizationGrpc.newBlockingStub(channel)
                    .withDeadlineAfter(deadline.toMillis(), TimeUnit.MILLISECONDS);
            return AuthorizationMessages.fromProto(rpc.apply(stub));
        } catch (StatusRuntimeException e) {
            if (e.getStatus().getCode() == Status.Code.INVALID_ARGUMENT) {
                throw new IssuerRejectedRequestException(e.getStatus().getCode().name());
            }
            throw new IssuerUnavailableException(e.getStatus().getCode().name());
        }
    }

    /** Warm-up (spec preparacion-m4): conecta cada canal (handshake mTLS) sin llamar a ningun RPC. */
    public void connectAll(Duration max) throws java.util.concurrent.TimeoutException, InterruptedException {
        for (ManagedChannel channel : channels.values()) {
            dev.miniswitch.tls.grpc.GrpcTls.connect(channel, max);
        }
    }

    @Override
    public void close() {
        channels.values().forEach(ManagedChannel::shutdownNow);
    }
}
