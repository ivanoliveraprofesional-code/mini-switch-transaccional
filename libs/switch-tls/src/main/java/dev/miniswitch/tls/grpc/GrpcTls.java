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
}
