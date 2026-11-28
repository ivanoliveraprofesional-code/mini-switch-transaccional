package dev.miniswitch.issuer.adapter.grpc;

import dev.miniswitch.api.AuthorizationMessages;
import dev.miniswitch.api.issuer.v1.AuthorizeRequest;
import dev.miniswitch.api.issuer.v1.AuthorizeResponse;
import dev.miniswitch.api.issuer.v1.IssuerAuthorizationGrpc;
import dev.miniswitch.common.auth.AuthorizationRequest;
import dev.miniswitch.common.money.Money;
import dev.miniswitch.common.pan.PanToken;
import dev.miniswitch.issuer.config.IssuerProperties;
import dev.miniswitch.issuer.domain.AuthorizationEngine;
import dev.miniswitch.issuer.domain.FundingService;
import dev.miniswitch.issuer.domain.InMemoryIssuerStore;
import dev.miniswitch.issuer.domain.TransactionRunner;
import dev.miniswitch.observability.SwitchTelemetry;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.stub.StreamObserver;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Adaptador gRPC del emisor: mapeo de errores, metricas y ciclo de vida del servidor. */
class IssuerGrpcServiceTest {

    static final String TOKEN = "4111110000001112";
    final Clock clock = Clock.fixed(Instant.parse("2026-11-25T13:49:00Z"), ZoneId.of("America/Argentina/Buenos_Aires"));
    InMemoryIssuerStore store;
    AuthorizationEngine engine;
    SimpleMeterRegistry meters;

    @BeforeEach
    void setUp() {
        store = new InMemoryIssuerStore();
        engine = new AuthorizationEngine(store, store, clock);
        store.addCard(TOKEN, "ACC-1", 50_000);
        new FundingService(store, store, clock).fund("ACC-1", 30_000, "alta");
        meters = new SimpleMeterRegistry();
    }

    static AuthorizationRequest withdrawal(String stan, long amount) {
        return new AuthorizationRequest("0200", "011000", new PanToken(TOKEN), Money.of(amount, "032"),
                "1125134900", stan, "104900", "1125", "533010" + stan, "ATM00001", null, null);
    }

    static final class Capture implements StreamObserver<AuthorizeResponse> {
        final List<AuthorizeResponse> values = new ArrayList<>();
        Throwable error;
        boolean completed;

        @Override
        public void onNext(AuthorizeResponse v) {
            values.add(v);
        }

        @Override
        public void onError(Throwable t) {
            error = t;
        }

        @Override
        public void onCompleted() {
            completed = true;
        }
    }

    private GrpcServerLifecycle lifecycle(int port) {
        return new GrpcServerLifecycle(new IssuerProperties("America/Argentina/Buenos_Aires", port,
                new IssuerProperties.Outbox(false, 500, 100)), engine, SwitchTelemetry.noop(), meters,
                new StaticListableBeanFactory().getBeanProvider(ObservationRegistry.class),
                new StaticListableBeanFactory().getBeanProvider(dev.miniswitch.issuer.domain.ClearingService.class),
                dev.miniswitch.tls.spring.SwitchTls.insecure("issuer-authorizer"));
    }

    @Test
    void autorizaYRegistraElImporteAprobado() {
        var svc = new IssuerGrpcService(engine, SwitchTelemetry.noop(), meters);
        Capture out = new Capture();
        svc.authorize(AuthorizationMessages.toProto(withdrawal("000001", 10_000)), out);
        assertThat(out.completed).isTrue();
        assertThat(out.values).singleElement().satisfies(r -> assertThat(r.getResponseCode()).isEqualTo("00"));
        assertThat(meters.find("switch.issuer.approved.amount").tag("currency", "032").summary().totalAmount())
                .isEqualTo(10_000);

        Capture rechazo = new Capture();
        svc.authorize(AuthorizationMessages.toProto(withdrawal("000002", 25_000)), rechazo);
        assertThat(rechazo.values.get(0).getResponseCode()).isEqualTo("51");
        assertThat(meters.find("switch.issuer.approved.amount").summary().count())
                .as("solo los aprobados suman volumen").isEqualTo(1);
    }

    /** R1 (spec preparacion-m4): un reverso con otra huella que la original queda distinguido en la metrica. */
    @Test
    void elReversoConOtraHuellaQuedaEnLaMetricaConSuCausa() {
        ObservationRegistry obs = ObservationRegistry.create();
        obs.observationConfig().observationHandler(
                new io.micrometer.core.instrument.observation.DefaultMeterObservationHandler(meters));
        var svc = new IssuerGrpcService(engine, new SwitchTelemetry(obs, io.micrometer.tracing.Tracer.NOOP), meters);
        svc.authorize(AuthorizationMessages.toProto(withdrawal("000031", 4_000)), new Capture());
        Capture rev = new Capture();
        svc.reverse(AuthorizationMessages.toProto(withdrawal("000031", 4_500).asReversal()), rev);
        assertThat(rev.values.get(0).getResponseCode()).as("el reverso siempre se acusa").isEqualTo("00");
        assertThat(meters.find("switch.issuer.reversal").tag("effect", "no_effect")
                .tag("cause", "fingerprint_mismatch").timer()).isNotNull().extracting(t -> t.count()).isEqualTo(1L);

        AuthorizationRequest r = withdrawal("000031", 4_000).asReversal();
        AuthorizationRequest r0400 = new AuthorizationRequest("0400", r.processingCode(), r.panToken(), r.amount(),
                r.transmissionDateTime(), r.stan(), r.localTime(), r.localDate(), r.rrn(), r.terminalId(),
                r.cardAcceptorId(), null); // otra clave de idempotencia (0400), los datos de la original
        svc.reverse(AuthorizationMessages.toProto(r0400), new Capture());
        assertThat(meters.find("switch.issuer.reversal").tag("effect", "released").tag("cause", "none").timer())
                .isNotNull();
    }

    /** Observador generico para los RPC que no devuelven AuthorizeResponse. */
    static final class Recorder<T> implements StreamObserver<T> {
        final List<T> values = new ArrayList<>();
        Throwable error;

        @Override
        public void onNext(T v) {
            values.add(v);
        }

        @Override
        public void onError(Throwable t) {
            error = t;
        }

        @Override
        public void onCompleted() {
        }
    }

    @Test
    void creditoAcreditaUnaVezYRechazaLoQueNoEsUnCredito() {
        var svc = new IssuerGrpcService(engine, SwitchTelemetry.noop(), meters);
        var credit = new AuthorizationRequest("0220", "210000", new PanToken(TOKEN), Money.of(5_000, "032"),
                "1125134900", "000010", "104900", "1125", "533010000010", "QRSRV001", "ATM00001", null);
        Capture ok = new Capture();
        svc.credit(AuthorizationMessages.toProto(credit), ok);
        assertThat(ok.values).singleElement().satisfies(r -> assertThat(r.getResponseCode()).isEqualTo("00"));
        Capture again = new Capture();
        svc.credit(AuthorizationMessages.toProto(credit), again);
        assertThat(store.balanceOf("ACC-1")).isEqualTo(35_000);
        Capture notCredit = new Capture();
        svc.credit(AuthorizationMessages.toProto(withdrawal("000011", 1)), notCredit);
        assertThat(Status.fromThrowable(notCredit.error).getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
    }

    @Test
    void captureDelDiaConExclusionesFechaInvalidaYSinClearingHabilitado() {
        engine.authorize(withdrawal("000001", 10_000));
        engine.authorize(withdrawal("000002", 2_000));
        var svc = new IssuerGrpcService(engine, new dev.miniswitch.issuer.domain.ClearingService(store, engine),
                SwitchTelemetry.noop(), meters);
        var out = new Recorder<dev.miniswitch.api.issuer.v1.CaptureSummary>();
        svc.capture(dev.miniswitch.api.issuer.v1.CaptureRequest.newBuilder().setBusinessDate("2026-11-25")
                .addExclude(dev.miniswitch.api.issuer.v1.HoldRef.newBuilder().setTerminalId("ATM00001").setStan("000002"))
                .build(), out);
        assertThat(out.values).singleElement().satisfies(s -> {
            assertThat(s.getCaptured()).isEqualTo(1);
            assertThat(s.getCapturedAmountMinor()).isEqualTo(10_000);
        });
        assertThat(meters.counter("switch.issuer.captured_holds").count()).isEqualTo(1);

        var bad = new Recorder<dev.miniswitch.api.issuer.v1.CaptureSummary>();
        svc.capture(dev.miniswitch.api.issuer.v1.CaptureRequest.newBuilder().setBusinessDate("25/11").build(), bad);
        assertThat(Status.fromThrowable(bad.error).getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);

        var off = new Recorder<dev.miniswitch.api.issuer.v1.CaptureSummary>();
        new IssuerGrpcService(engine).capture(dev.miniswitch.api.issuer.v1.CaptureRequest.newBuilder()
                .setBusinessDate("2026-11-25").build(), off);
        assertThat(Status.fromThrowable(off.error).getCode()).isEqualTo(Status.Code.UNIMPLEMENTED);
    }

    @Test
    void laPurgaProgramadaNoTiraElProcesoSiLaBaseFalla() {
        var clearing = new dev.miniswitch.issuer.domain.ClearingService(store, engine);
        new dev.miniswitch.issuer.config.IssuerConfiguration.PurgeJob(clearing, 330).run();
        var broken = new dev.miniswitch.issuer.domain.ClearingService(new InMemoryIssuerStore() {
            @Override
            public long purgeProcessed(int retentionDays) {
                throw new IllegalStateException("la base rechaza");
            }
        }, engine);
        assertThatCode(new dev.miniswitch.issuer.config.IssuerConfiguration.PurgeJob(broken, 10)::run)
                .doesNotThrowAnyException();
    }

    @Test
    void solicitudInvalidaEsInvalidArgument() {
        Capture out = new Capture();
        new IssuerGrpcService(engine).authorize(AuthorizeRequest.newBuilder().setRrn("X").build(), out);
        assertThat(Status.fromThrowable(out.error).getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(out.values).isEmpty();
    }

    @Test
    void errorInternoEsInternalSinDetalles() {
        TransactionRunner caida = new TransactionRunner() {
            @Override
            public <T> T inTransaction(Supplier<T> work) {
                throw new IllegalStateException("base caida");
            }
        };
        Capture out = new Capture();
        new IssuerGrpcService(new AuthorizationEngine(store, caida, clock))
                .authorize(AuthorizationMessages.toProto(withdrawal("000003", 1_000)), out);
        Status s = Status.fromThrowable(out.error);
        assertThat(s.getCode()).isEqualTo(Status.Code.INTERNAL);
        assertThat(s.getDescription()).isEqualTo("error interno");
    }

    @Test
    void elServidorGrpcArrancaAtiendeYSeDetiene() throws Exception {
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        GrpcServerLifecycle server = lifecycle(port);
        server.start();
        assertThat(server.isRunning()).isTrue();
        ManagedChannel ch = NettyChannelBuilder.forAddress("127.0.0.1", port).usePlaintext().build();
        try {
            var resp = IssuerAuthorizationGrpc.newBlockingStub(ch)
                    .authorize(AuthorizationMessages.toProto(withdrawal("000004", 1_000)));
            assertThat(resp.getResponseCode()).isEqualTo("00");
        } finally {
            ch.shutdownNow();
        }
        server.stop();
        assertThat(server.isRunning()).isFalse();
        server.stop();
    }

    @Test
    void conPuertoCeroElServidorQuedaDeshabilitado() {
        GrpcServerLifecycle server = lifecycle(0);
        server.start();
        assertThat(server.isRunning()).isFalse();
    }

    @Test
    void puertoOcupadoFallaAlArrancar() throws Exception {
        try (ServerSocket ocupado = new ServerSocket(0)) {
            assertThatThrownBy(lifecycle(ocupado.getLocalPort())::start).isInstanceOf(UncheckedIOException.class);
        }
    }
}
