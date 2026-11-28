package dev.miniswitch.qr.adapter.grpc;

import dev.miniswitch.api.issuer.v1.AuthorizeResponse;
import dev.miniswitch.api.issuer.v1.IssuerAuthorizationGrpc;
import dev.miniswitch.api.AuthorizationMessages;
import dev.miniswitch.common.auth.AuthorizationRequest;
import dev.miniswitch.qr.domain.IssuerPort;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Cliente gRPC del emisor con deadline (8 s: terminal 30 s > qr-service 10 s > emisor 8 s). INVALID_ARGUMENT = el
 * emisor no hizo nada; cualquier otro error = resultado incierto (la saga compensa).
 * El canal llega armado con mTLS (`GrpcTls.channel`, identidad svc/qr-service, ADR 0018): ver `QrConfiguration`.
 */
public class GrpcIssuerClient implements IssuerPort, AutoCloseable {

    private final ManagedChannel channel;
    private final Duration deadline;

    /** Warm-up (spec preparacion-m4): handshake mTLS con el emisor, sin llamar a ningun RPC. */
    public void connect(Duration max) throws java.util.concurrent.TimeoutException, InterruptedException {
        dev.miniswitch.tls.grpc.GrpcTls.connect(channel, max);
    }

    public GrpcIssuerClient(ManagedChannel channel, Duration deadline) {
        this.channel = channel;
        this.deadline = deadline;
    }

    @Override
    public Outcome authorize(AuthorizationRequest request) {
        return call(stub -> stub.authorize(AuthorizationMessages.toProto(request)));
    }

    @Override
    public Outcome reverse(AuthorizationRequest reversal) {
        return call(stub -> stub.reverse(AuthorizationMessages.toProto(reversal)));
    }

    @Override
    public Outcome credit(AuthorizationRequest credit) {
        return call(stub -> stub.credit(AuthorizationMessages.toProto(credit)));
    }

    private Outcome call(Function<IssuerAuthorizationGrpc.IssuerAuthorizationBlockingStub, AuthorizeResponse> rpc) {
        try {
            var stub = IssuerAuthorizationGrpc.newBlockingStub(channel)
                    .withDeadlineAfter(deadline.toMillis(), TimeUnit.MILLISECONDS);
            return new Answered(AuthorizationMessages.fromProto(rpc.apply(stub)));
        } catch (StatusRuntimeException e) {
            if (e.getStatus().getCode() == Status.Code.INVALID_ARGUMENT) {
                return new Rejected(e.getStatus().getCode().name());
            }
            return new Unknown(e.getStatus().getCode().name());
        }
    }

    @Override
    public void close() {
        channel.shutdownNow();
    }
}
