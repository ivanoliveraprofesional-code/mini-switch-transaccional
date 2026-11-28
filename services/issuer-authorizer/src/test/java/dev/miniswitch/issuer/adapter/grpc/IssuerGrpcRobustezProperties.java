package dev.miniswitch.issuer.adapter.grpc;

import dev.miniswitch.api.AuthorizationMessages;
import dev.miniswitch.api.issuer.v1.AuthorizeRequest;
import dev.miniswitch.api.issuer.v1.IssuerAuthorizationGrpc;
import dev.miniswitch.issuer.config.IssuerProperties;
import dev.miniswitch.issuer.domain.AuthorizationEngine;
import dev.miniswitch.issuer.domain.FundingService;
import dev.miniswitch.issuer.domain.InMemoryIssuerStore;
import dev.miniswitch.observability.SwitchTelemetry;
import dev.miniswitch.tls.TlsMaterial;
import dev.miniswitch.tls.grpc.GrpcTls;
import dev.miniswitch.tls.spring.SwitchTls;
import dev.miniswitch.tls.testing.TestPki;
import io.grpc.CallOptions;
import io.grpc.ManagedChannel;
import io.grpc.MethodDescriptor;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.stub.ClientCalls;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.Example;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.lifecycle.AfterContainer;
import net.jqwik.api.lifecycle.BeforeContainer;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Robustez del gRPC del emisor (ADR 0028): lo que ZAP no cubre. Contra el servidor real con mTLS (como el router):
 * <ul>
 *   <li>requests con cualquier combinacion de campos al azar o fuera de formato: solo OK o INVALID_ARGUMENT (nunca
 *   INTERNAL/UNKNOWN), el ledger siempre suma cero y un rechazo no deja ningun asiento;</li>
 *   <li>bytes que no son protobuf, mensajes por encima del limite de 16 KB y la reflexion deshabilitada; despues de
 *   cada uno el servidor sigue atendiendo.</li>
 * </ul>
 */
class IssuerGrpcRobustezProperties {

    static TestPki pki;
    static InMemoryIssuerStore store;
    static GrpcServerLifecycle server;
    static ManagedChannel channel;
    static int port;

    @BeforeContainer
    static void start() throws Exception {
        pki = TestPki.create(Files.createTempDirectory("grpc-robustez"));
        TestPki.Material own = pki.service("issuer-authorizer");
        Clock clock = Clock.fixed(Instant.parse("2026-11-25T13:49:00Z"), ZoneId.of("America/Argentina/Buenos_Aires"));
        store = new InMemoryIssuerStore();
        store.addCard(IssuerGrpcServiceTest.TOKEN, "ACC-1", 50_000_000);
        new FundingService(store, store, clock).fund("ACC-1", 10_000_000, "alta");
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        server = new GrpcServerLifecycle(new IssuerProperties("America/Argentina/Buenos_Aires", port,
                new IssuerProperties.Outbox(false, 500, 100)), new AuthorizationEngine(store, store, clock),
                SwitchTelemetry.noop(), new SimpleMeterRegistry(),
                new StaticListableBeanFactory().getBeanProvider(ObservationRegistry.class),
                new StaticListableBeanFactory().getBeanProvider(dev.miniswitch.issuer.domain.ClearingService.class),
                SwitchTls.enabled(TlsMaterial.load(own.cert(), own.key(), own.ca(), own.terminalCa()),
                        "issuer-authorizer"));
        server.start();
        TestPki.Material router = pki.service("switch-router");
        channel = NettyChannelBuilder.forAddress("localhost", port)
                .sslContext(GrpcTls.client(TlsMaterial.load(router.cert(), router.key(), router.ca(), router.terminalCa())))
                .build();
    }

    @AfterContainer
    static void stop() {
        channel.shutdownNow();
        server.stop();
    }

    static IssuerAuthorizationGrpc.IssuerAuthorizationBlockingStub stub() {
        return IssuerAuthorizationGrpc.newBlockingStub(channel).withDeadlineAfter(10, TimeUnit.SECONDS);
    }

    /** Un retiro valido con algunos campos reemplazados por basura (strings arbitrarios, importes extremos). */
    @Provide
    Arbitrary<AuthorizeRequest> requests() {
        Arbitrary<String> basura = Arbitraries.oneOf(Arbitraries.strings().ofMaxLength(40),
                Arbitraries.strings().numeric().ofMaxLength(25), Arbitraries.just(""),
                Arbitraries.strings().withCharRange('\u0000', '￿').ofMaxLength(12));
        Arbitrary<Long> importe = Arbitraries.oneOf(Arbitraries.longs(), Arbitraries.longs().between(-1, 100_000),
                Arbitraries.of(0L, Long.MAX_VALUE, Long.MIN_VALUE));
        Arbitrary<UnaryOperator<AuthorizeRequest.Builder>> mutacion = Arbitraries.oneOf(
                basura.map(v -> b -> b.setMti(v)), basura.map(v -> b -> b.setProcessingCode(v)),
                basura.map(v -> b -> b.setPanToken(v)), importe.map(v -> b -> b.setAmountMinor(v)),
                basura.map(v -> b -> b.setCurrency(v)), basura.map(v -> b -> b.setTransmissionDateTime(v)),
                basura.map(v -> b -> b.setStan(v)), basura.map(v -> b -> b.setLocalTime(v)),
                basura.map(v -> b -> b.setLocalDate(v)), basura.map(v -> b -> b.setRrn(v)),
                basura.map(v -> b -> b.setTerminalId(v)), basura.map(v -> b -> b.setCardAcceptorId(v)),
                basura.map(v -> b -> b.setPinBlockUnderZpk(v)), importe.map(v -> b -> b.setReplacementAmountMinor(v)));
        Arbitrary<String> stan = Arbitraries.integers().between(1, 999_999).map(i -> String.format("%06d", i));
        return Combinators.combine(stan, mutacion.list().ofMinSize(1).ofMaxSize(4)).as((s, ms) -> {
            AuthorizeRequest.Builder b = AuthorizationMessages.toProto(IssuerGrpcServiceTest.withdrawal(s, 1_000))
                    .toBuilder();
            for (UnaryOperator<AuthorizeRequest.Builder> m : ms) {
                m.apply(b);
            }
            return b.build();
        });
    }

    @Property(tries = 300)
    void cualquierRequestSeAutorizaOSeRechazaComoInvalidoSinEfectoParcial(@ForAll("requests") AuthorizeRequest req) {
        int antes = store.journals().size();
        Status.Code code = call(() -> stub().authorize(req));
        assertThat(code).as("ni INTERNAL ni UNKNOWN para %s", req).isIn(Status.Code.OK, Status.Code.INVALID_ARGUMENT);
        if (code == Status.Code.INVALID_ARGUMENT) {
            assertThat(store.journals()).as("un rechazo no deja asientos").hasSize(antes);
        }
        Status.Code rev = call(() -> stub().reverse(req.toBuilder().setMti("0420").build()));
        assertThat(rev).isIn(Status.Code.OK, Status.Code.INVALID_ARGUMENT);
        assertThat(store.totalSum()).as("doble entrada: el ledger siempre suma cero").isZero();
    }

    @Example
    void bytesQueNoSonProtobufSeRechazanYElServidorSigueAtendiendo() {
        MethodDescriptor<byte[], byte[]> raw = IssuerAuthorizationGrpc.getAuthorizeMethod().toBuilder(BYTES, BYTES).build();
        for (byte[] basura : List.of(new byte[] {(byte) 0xff, (byte) 0xff, (byte) 0xff}, new byte[] {0x0a, 0x7f},
                "esto no es protobuf".getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
            Status.Code code = call(() -> ClientCalls.blockingUnaryCall(channel, raw,
                    CallOptions.DEFAULT.withDeadlineAfter(10, TimeUnit.SECONDS), basura));
            assertThat(code).isNotEqualTo(Status.Code.OK);
        }
        assertServing();
    }

    @Example
    void unMensajePorEncimaDelLimiteSeRechazaSinProcesarlo() {
        int antes = store.journals().size();
        AuthorizeRequest enorme = AuthorizationMessages.toProto(IssuerGrpcServiceTest.withdrawal("777777", 1_000))
                .toBuilder().setCardAcceptorId("x".repeat(20 * 1024)).build();
        assertThat(call(() -> stub().authorize(enorme))).isEqualTo(Status.Code.RESOURCE_EXHAUSTED);
        assertThat(store.journals()).hasSize(antes);
        assertServing();
    }

    @Example
    void laReflexionDelServidorEstaDeshabilitada() {
        MethodDescriptor<byte[], byte[]> reflection = MethodDescriptor.<byte[], byte[]>newBuilder()
                .setType(MethodDescriptor.MethodType.BIDI_STREAMING)
                .setFullMethodName("grpc.reflection.v1alpha.ServerReflection/ServerReflectionInfo")
                .setRequestMarshaller(BYTES).setResponseMarshaller(BYTES).build();
        var call = channel.newCall(reflection, CallOptions.DEFAULT.withDeadlineAfter(10, TimeUnit.SECONDS));
        var it = ClientCalls.blockingServerStreamingCall(call, new byte[0]);
        assertThat(call(() -> it.hasNext())).isIn(Status.Code.UNIMPLEMENTED, Status.Code.PERMISSION_DENIED);
    }

    private static void assertServing() {
        assertThat(call(() -> stub().authorize(AuthorizationMessages.toProto(
                IssuerGrpcServiceTest.withdrawal(String.format("%06d", (int) (System.nanoTime() % 999_999) + 1), 1_000)))))
                .isEqualTo(Status.Code.OK);
    }

    private static Status.Code call(Runnable rpc) {
        try {
            rpc.run();
            return Status.Code.OK;
        } catch (StatusRuntimeException e) {
            return e.getStatus().getCode();
        }
    }

    private static Status.Code call(java.util.function.Supplier<?> rpc) {
        return call(() -> {
            rpc.get();
        });
    }

    static final MethodDescriptor.Marshaller<byte[]> BYTES = new MethodDescriptor.Marshaller<>() {
        @Override
        public InputStream stream(byte[] value) {
            return new ByteArrayInputStream(value);
        }

        @Override
        public byte[] parse(InputStream stream) {
            try {
                return stream.readAllBytes();
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
        }
    };
}
