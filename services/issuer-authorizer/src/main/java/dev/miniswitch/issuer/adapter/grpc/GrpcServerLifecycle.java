package dev.miniswitch.issuer.adapter.grpc;

import dev.miniswitch.issuer.config.IssuerProperties;
import dev.miniswitch.issuer.domain.AuthorizationEngine;
import dev.miniswitch.observability.SwitchTelemetry;
import dev.miniswitch.tls.grpc.GrpcAllowlist;
import dev.miniswitch.tls.grpc.GrpcTls;
import dev.miniswitch.tls.spring.SwitchTls;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.grpc.ObservationGrpcServerInterceptor;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.beans.factory.ObjectProvider;
import io.grpc.Server;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.protobuf.services.HealthStatusManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Levanta el servidor gRPC con virtual threads y mTLS (ADR 0018): TLS 1.3 con certificado de cliente obligatorio de
 * la CA de servicios y allowlist por RPC ({@link IssuerAccess}). Sin TLS (solo desarrollo) escucha en texto plano y
 * sin allowlist.
 */
@Component
public class GrpcServerLifecycle implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(GrpcServerLifecycle.class);

    private final IssuerProperties props;
    private final AuthorizationEngine engine;
    private final SwitchTelemetry telemetry;
    private final MeterRegistry meters;
    private final ObservationRegistry observations;
    private final dev.miniswitch.issuer.domain.ClearingService clearing;
    private final SwitchTls tls;
    private Server server;

    public GrpcServerLifecycle(IssuerProperties props, AuthorizationEngine engine, SwitchTelemetry telemetry,
                               MeterRegistry meters, ObjectProvider<ObservationRegistry> observations,
                               ObjectProvider<dev.miniswitch.issuer.domain.ClearingService> clearing, SwitchTls tls) {
        this.tls = tls;
        this.clearing = clearing.getIfAvailable();
        this.props = props;
        this.engine = engine;
        this.telemetry = telemetry;
        this.meters = meters;
        this.observations = observations.getIfAvailable(() -> ObservationRegistry.NOOP);
    }

    @Override
    public void start() {
        if (props.grpcPort() <= 0) {
            log.info("servidor gRPC deshabilitado (issuer.grpc-port <= 0)");
            return;
        }
        HealthStatusManager health = new HealthStatusManager();
        NettyServerBuilder builder = NettyServerBuilder.forPort(props.grpcPort())
                .executor(Executors.newVirtualThreadPerTaskExecutor())
                .addService(new IssuerGrpcService(engine, clearing, telemetry, meters))
                // span de servidor gRPC: continua la traza del router (traceparent/baggage en la metadata)
                .intercept(new ObservationGrpcServerInterceptor(observations))
                .addService(health.getHealthService())
                .maxInboundMessageSize(16 * 1024);
        if (tls.enabled()) {
            // El ultimo interceptor agregado corre primero: la allowlist decide antes que todo lo demas.
            builder.sslContext(GrpcTls.server(tls.material()))
                    .intercept(new GrpcAllowlist(IssuerAccess.ALLOWLIST, tls.verifier(), this::countAccess));
        }
        server = builder.build();
        try {
            server.start();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        log.info("servidor gRPC escuchando en {} ({})", props.grpcPort(), tls.enabled() ? "mTLS" : "TEXTO PLANO");
    }

    private void countAccess(String method, String identity, String outcome) {
        Counter.builder("switch.issuer.grpc.access").description("llamadas gRPC por identidad mTLS y resultado")
                .tag("method", method).tag("identity", "allowed".equals(outcome) ? identity : "rejected")
                .tag("outcome", outcome).register(meters).increment();
    }

    @Override
    public void stop() {
        if (server != null) {
            server.shutdown();
            try {
                server.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            server.shutdownNow();
            server = null;
        }
    }

    @Override
    public boolean isRunning() {
        return server != null && !server.isShutdown();
    }
}
