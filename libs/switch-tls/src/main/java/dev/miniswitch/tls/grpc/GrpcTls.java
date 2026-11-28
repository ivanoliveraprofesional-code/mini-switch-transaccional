package dev.miniswitch.tls.grpc;

import dev.miniswitch.tls.TlsMaterial;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContext;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder;

import javax.net.ssl.SSLException;

/**
 * Contextos TLS 1.3 con autenticacion mutua para gRPC sobre Netty (ADR 0018). Solo se confia en la CA de servicios:
 * ningun certificado de terminal llega a un servicio gRPC.
 */
public final class GrpcTls {

    private GrpcTls() {
    }

    /** Servidor: exige certificado de cliente; la autorizacion la hace {@link GrpcAllowlist}. */
    public static SslContext server(TlsMaterial m) {
        try {
            SslContextBuilder b = GrpcSslContexts.configure(SslContextBuilder.forServer(m.keyManagerFactory()))
                    .trustManager(m.trustManagerFactory(TlsMaterial.Trust.SERVICES))
                    .clientAuth(ClientAuth.REQUIRE)
                    .protocols(TlsMaterial.PROTOCOL);
            return b.build();
        } catch (SSLException e) {
            throw new IllegalStateException("no se pudo armar el TLS del servidor gRPC", e);
        }
    }

    /** Cliente: presenta su certificado y verifica el nombre DNS del servidor contra su SAN. */
    public static SslContext client(TlsMaterial m) {
        try {
            return GrpcSslContexts.forClient()
                    .keyManager(m.keyManagerFactory())
                    .trustManager(m.trustManagerFactory(TlsMaterial.Trust.SERVICES))
                    .protocols(TlsMaterial.PROTOCOL)
                    .build();
        } catch (SSLException e) {
            throw new IllegalStateException("no se pudo armar el TLS del cliente gRPC", e);
        }
    }

    /**
     * Canal hacia {@code target}: con mTLS si hay material; {@code null} = texto plano (solo el modo inseguro de
     * desarrollo, ADR 0018).
     */
    public static NettyChannelBuilder channel(String target, TlsMaterial material) {
        NettyChannelBuilder b = NettyChannelBuilder.forTarget(target);
        return material == null ? b.usePlaintext() : b.sslContext(client(material));
    }

    /**
     * Conecta el canal y espera a que quede READY (handshake TCP + mTLS hecho), hasta {@code max}. Para el warm-up
     * antes de aceptar trafico (spec preparacion-m4): sin efectos, no llama a ningun RPC.
     *
     * @throws java.util.concurrent.TimeoutException si no quedo READY a tiempo (el servidor no esta, o rechaza el TLS)
     */
    public static void connect(io.grpc.ManagedChannel channel, java.time.Duration max)
            throws java.util.concurrent.TimeoutException, InterruptedException {
        long deadline = System.nanoTime() + max.toNanos();
        io.grpc.ConnectivityState state = channel.getState(true);
        while (state != io.grpc.ConnectivityState.READY) {
            long left = deadline - System.nanoTime();
            // TRANSIENT_FAILURE: el servidor no esta o rechazo el TLS. Se falla enseguida (no se espera el backoff):
            // en el Compose el cliente arranca recien con el servidor sano, y en tests sin servidor no suma 30 s.
            if (left <= 0 || state == io.grpc.ConnectivityState.SHUTDOWN
                    || state == io.grpc.ConnectivityState.TRANSIENT_FAILURE) {
                throw new java.util.concurrent.TimeoutException("canal gRPC en " + state);
            }
            java.util.concurrent.CountDownLatch changed = new java.util.concurrent.CountDownLatch(1);
            channel.notifyWhenStateChanged(state, changed::countDown);
            changed.await(left, java.util.concurrent.TimeUnit.NANOSECONDS);
            state = channel.getState(true);
        }
    }
}
