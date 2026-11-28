package dev.miniswitch.tls.grpc;

import dev.miniswitch.tls.PeerIdentity;
import dev.miniswitch.tls.TlsMaterial;
import dev.miniswitch.tls.testing.TestPki;
import io.grpc.ManagedChannel;
import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.ServerCalls;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** gRPC con mTLS real sobre Netty: allowlist por metodo y rechazos de transporte (ADR 0018). */
class GrpcMtlsTest {

    static final MethodDescriptor.Marshaller<String> TEXT = new MethodDescriptor.Marshaller<>() {
        @Override
        public InputStream stream(String value) {
            return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public String parse(InputStream stream) {
            try {
                return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    };

    static MethodDescriptor<String, String> method(String name) {
        return MethodDescriptor.<String, String>newBuilder().setType(MethodDescriptor.MethodType.UNARY)
                .setFullMethodName("test.Echo/" + name).setRequestMarshaller(TEXT).setResponseMarshaller(TEXT).build();
    }

    static final MethodDescriptor<String, String> AUTHORIZE = method("Authorize");
    static final MethodDescriptor<String, String> CAPTURE = method("Capture");
    static final MethodDescriptor<String, String> UNLISTED = method("Unlisted");

    @TempDir
    static Path dir;
    static TestPki pki;
    static Server server;
    static final List<String> audit = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void start() throws IOException {
        pki = TestPki.create(dir);
        TestPki.Material issuer = pki.service("issuer-authorizer");
        TlsMaterial m = TlsMaterial.load(issuer.cert(), issuer.key(), issuer.ca(), issuer.terminalCa());
        ServerCalls.UnaryMethod<String, String> echo = (req, out) -> {
            out.onNext(req + " por " + GrpcAllowlist.PEER.get());
            out.onCompleted();
        };
        ServerServiceDefinition service = ServerServiceDefinition.builder("test.Echo")
                .addMethod(AUTHORIZE, ServerCalls.asyncUnaryCall(echo))
                .addMethod(CAPTURE, ServerCalls.asyncUnaryCall(echo))
                .addMethod(UNLISTED, ServerCalls.asyncUnaryCall(echo))
                .build();
        GrpcAllowlist allowlist = new GrpcAllowlist(Map.of(
                "Authorize", Set.of(PeerIdentity.service("switch-router"), PeerIdentity.service("qr-service")),
                "Capture", Set.of(PeerIdentity.service("clearing-recon"))),
                m.verifier(), (method, who, outcome) -> audit.add(method + " " + who + " " + outcome));
        server = NettyServerBuilder.forPort(0).sslContext(GrpcTls.server(m))
                .addService(ServerInterceptors.intercept(service, allowlist)).build().start();
    }

    @AfterAll
    static void stop() {
        server.shutdownNow();
    }

    static String call(TestPki.Material client, MethodDescriptor<String, String> method) throws Exception {
        TlsMaterial m = TlsMaterial.load(client.cert(), client.key(), client.ca(), client.terminalCa());
        ManagedChannel ch = NettyChannelBuilder.forAddress("localhost", server.getPort())
                .sslContext(GrpcTls.client(m)).build();
        try {
            return ClientCalls.blockingUnaryCall(ch, method, io.grpc.CallOptions.DEFAULT
                    .withDeadlineAfter(10, TimeUnit.SECONDS), "hola");
        } finally {
            ch.shutdownNow();
        }
    }

    static Status.Code codeOf(ThrowingCall c) {
        try {
            c.run();
            return Status.Code.OK;
        } catch (StatusRuntimeException e) {
            return e.getStatus().getCode();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    interface ThrowingCall {
        void run() throws Exception;
    }

    @Test
    void elRouterAutorizaYLaIdentidadLlegaAlServicio() throws Exception {
        assertThat(call(pki.service("switch-router"), AUTHORIZE)).isEqualTo("hola por svc/switch-router");
        assertThat(call(pki.service("clearing-recon"), CAPTURE)).isEqualTo("hola por svc/clearing-recon");
        assertThat(audit).contains("Authorize svc/switch-router allowed");
    }

    @Test
    void unServicioFueraDeLaAllowlistRecibePermissionDenied() {
        assertThat(codeOf(() -> call(pki.service("acquirer-gateway"), AUTHORIZE)))
                .isEqualTo(Status.Code.PERMISSION_DENIED);
        assertThat(codeOf(() -> call(pki.service("switch-router"), CAPTURE))).isEqualTo(Status.Code.PERMISSION_DENIED);
        assertThat(audit).contains("Authorize svc/acquirer-gateway denied");
    }

    @Test
    void unMetodoQueNoEstaEnLaTablaSeNiegaATodos() {
        assertThat(codeOf(() -> call(pki.service("switch-router"), UNLISTED))).isEqualTo(Status.Code.PERMISSION_DENIED);
    }

    /** Warm-up (spec preparacion-m4): connect deja el canal READY con mTLS y falla rapido si no hay handshake. */
    @Test
    void connectDejaElCanalListoOFallaEnseguidaSinHandshake() throws Exception {
        TestPki.Material router = pki.service("switch-router");
        io.grpc.ManagedChannel ok = GrpcTls.channel("localhost:" + server.getPort(),
                TlsMaterial.load(router.cert(), router.key(), router.ca(), router.terminalCa())).build();
        TestPki.Material terminal = pki.terminal("ATM00001");
        io.grpc.ManagedChannel rechazado = GrpcTls.channel("localhost:" + server.getPort(),
                TlsMaterial.load(terminal.cert(), terminal.key(), terminal.ca(), terminal.terminalCa())).build();
        try {
            GrpcTls.connect(ok, java.time.Duration.ofSeconds(20));
            assertThat(ok.getState(false)).isEqualTo(io.grpc.ConnectivityState.READY);
            long t0 = System.nanoTime();
            org.assertj.core.api.Assertions.assertThatThrownBy(
                    () -> GrpcTls.connect(rechazado, java.time.Duration.ofSeconds(20)))
                    .isInstanceOf(java.util.concurrent.TimeoutException.class);
            assertThat(java.time.Duration.ofNanos(System.nanoTime() - t0)).as("no espera el presupuesto entero")
                    .isLessThan(java.time.Duration.ofSeconds(10));
        } finally {
            ok.shutdownNow();
            rechazado.shutdownNow();
        }
    }

    @Test
    void unaTerminalNoLlegaNiAlHandshake() {
        // El servidor gRPC solo confia en la CA de servicios: el certificado de terminal no pasa el handshake.
        assertThat(codeOf(() -> call(pki.terminal("ATM00001"), AUTHORIZE))).isEqualTo(Status.Code.UNAVAILABLE);
    }

    @Test
    void unCertificadoDeTerminalQueDiceSerElRouterNoLlegaNiAlHandshake() {
        assertThat(codeOf(() -> call(pki.serviceSignedByTerminalCa("switch-router"), AUTHORIZE)))
                .isEqualTo(Status.Code.UNAVAILABLE);
    }

    @Test
    void unCertificadoSinIdentidadSeNiega() {
        assertThat(codeOf(() -> call(pki.serviceWithoutIdentity("switch-router"), AUTHORIZE)))
                .isEqualTo(Status.Code.PERMISSION_DENIED);
    }

    @Test
    void sinCertificadoDeClienteNoHayHandshake() throws Exception {
        TestPki.Material any = pki.service("switch-router");
        TlsMaterial m = TlsMaterial.load(any.cert(), any.key(), any.ca(), null);
        ManagedChannel ch = NettyChannelBuilder.forAddress("localhost", server.getPort())
                .sslContext(GrpcSslContexts.forClient().trustManager(m.trustManagerFactory(TlsMaterial.Trust.SERVICES))
                        .build())
                .build();
        try {
            assertThatThrownBy(() -> ClientCalls.blockingUnaryCall(ch, AUTHORIZE,
                    io.grpc.CallOptions.DEFAULT.withDeadlineAfter(10, TimeUnit.SECONDS), "hola"))
                    .isInstanceOfSatisfying(StatusRuntimeException.class,
                            e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE));
        } finally {
            ch.shutdownNow();
        }
    }

    @Test
    void sinTlsElServidorNoAtiende() {
        ManagedChannel ch = NettyChannelBuilder.forAddress("localhost", server.getPort()).usePlaintext().build();
        try {
            assertThatThrownBy(() -> ClientCalls.blockingUnaryCall(ch, AUTHORIZE,
                    io.grpc.CallOptions.DEFAULT.withDeadlineAfter(10, TimeUnit.SECONDS), "hola"))
                    .isInstanceOf(StatusRuntimeException.class);
        } finally {
            ch.shutdownNow();
        }
    }

    @Test
    void elCanalUsaTlsConMaterialYTextoPlanoSoloSinEl() throws Exception {
        TestPki.Material router = pki.service("switch-router");
        ManagedChannel tls = GrpcTls.channel("localhost:" + server.getPort(),
                TlsMaterial.load(router.cert(), router.key(), router.ca(), null)).build();
        try {
            assertThat(ClientCalls.blockingUnaryCall(tls, AUTHORIZE, io.grpc.CallOptions.DEFAULT
                    .withDeadlineAfter(10, TimeUnit.SECONDS), "hola")).isEqualTo("hola por svc/switch-router");
        } finally {
            tls.shutdownNow();
        }
        ManagedChannel plain = GrpcTls.channel("localhost:" + server.getPort(), null).build();
        try {
            assertThatThrownBy(() -> ClientCalls.blockingUnaryCall(plain, AUTHORIZE,
                    io.grpc.CallOptions.DEFAULT.withDeadlineAfter(10, TimeUnit.SECONDS), "hola"))
                    .isInstanceOf(StatusRuntimeException.class);
        } finally {
            plain.shutdownNow();
        }
        assertThat(GrpcAllowlist.Listener.NONE).isNotNull();
        GrpcAllowlist.Listener.NONE.record("m", "i", "o");
    }
}
