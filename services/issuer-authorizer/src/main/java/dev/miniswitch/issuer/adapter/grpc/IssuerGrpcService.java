package dev.miniswitch.issuer.adapter.grpc;

import dev.miniswitch.api.AuthorizationMessages;
import dev.miniswitch.api.issuer.v1.AuthorizeRequest;
import dev.miniswitch.api.issuer.v1.AuthorizeResponse;
import dev.miniswitch.api.issuer.v1.IssuerAuthorizationGrpc;
import dev.miniswitch.common.auth.AuthorizationRequest;
import dev.miniswitch.common.auth.AuthorizationResponse;
import dev.miniswitch.issuer.domain.AuthorizationEngine;
import dev.miniswitch.issuer.domain.ClearingService;
import dev.miniswitch.observability.SwitchTelemetry;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/**
 * Endpoint gRPC del emisor. Un request invalido es INVALID_ARGUMENT (el router responde 30);
 * un error interno es INTERNAL sin detalles (el router decide STIP o 96).
 *
 * <p>Telemetria: span/timer {@code switch.issuer.authorization} (tags {@code transaction_type},
 * {@code response_code}, {@code outcome}) y distribucion {@code switch.issuer.approved.amount} (unidades menores,
 * tag {@code currency}) para el volumen aprobado.
 */
public class IssuerGrpcService extends IssuerAuthorizationGrpc.IssuerAuthorizationImplBase {

    private static final Logger log = LoggerFactory.getLogger(IssuerGrpcService.class);

    private final AuthorizationEngine engine;
    private final SwitchTelemetry telemetry;
    private final MeterRegistry meters;
    private final ClearingService clearing;

    public IssuerGrpcService(AuthorizationEngine engine) {
        this(engine, null, SwitchTelemetry.noop(), new SimpleMeterRegistry());
    }

    public IssuerGrpcService(AuthorizationEngine engine, SwitchTelemetry telemetry, MeterRegistry meters) {
        this(engine, null, telemetry, meters);
    }

    public IssuerGrpcService(AuthorizationEngine engine, ClearingService clearing, SwitchTelemetry telemetry,
                             MeterRegistry meters) {
        this.clearing = clearing;
        this.engine = engine;
        this.telemetry = telemetry;
        this.meters = meters;
    }

    @Override
    public void authorize(AuthorizeRequest request, StreamObserver<AuthorizeResponse> out) {
        MDC.put("rrn", request.getRrn());
        try (var u = telemetry.start("issuer.authorization", request.getRrn())) {
            u.high("rrn", request.getRrn()).high("terminal_id", request.getTerminalId());
            try {
                AuthorizationRequest req;
                try {
                    req = AuthorizationMessages.fromProto(request);
                } catch (IllegalArgumentException | NullPointerException e) {
                    u.low("outcome", "invalid");
                    out.onError(Status.INVALID_ARGUMENT.withDescription("solicitud invalida").asRuntimeException());
                    return;
                }
                u.low("transaction_type", req.transactionType().name().toLowerCase());
                AuthorizationResponse resp = engine.authorize(req);
                u.outcome(resp.responseCode().code());
                if (resp.responseCode().isApproved() && req.amount().minorUnits() > 0) {
                    DistributionSummary.builder("switch.issuer.approved.amount")
                            .description("importe aprobado en unidades menores")
                            .baseUnit("minor_units")
                            .tag("currency", req.amount().currency())
                            .register(meters)
                            .record(req.amount().minorUnits());
                }
                out.onNext(AuthorizationMessages.toProto(resp));
                out.onCompleted();
            } catch (RuntimeException e) {
                log.error("error autorizando rrn={}", request.getRrn(), e);
                u.error(e);
                out.onError(Status.INTERNAL.withDescription("error interno").asRuntimeException());
            }
        } finally {
            MDC.remove("rrn");
        }
    }

    /**
     * Advice 0120 de STIP (spec M2). Span/timer {@code switch.issuer.advice} con tag {@code effect}
     * (forced_hold / already_decided / no_effect / duplicate / collision).
     */
    @Override
    public void advise(dev.miniswitch.api.issuer.v1.AdviceRequest request, StreamObserver<AuthorizeResponse> out) {
        AuthorizeRequest original = request.getOriginal();
        MDC.put("rrn", original.getRrn());
        try (var u = telemetry.start("issuer.advice", original.getRrn())) {
            u.high("rrn", original.getRrn()).high("terminal_id", original.getTerminalId());
            try {
                AuthorizationRequest req;
                try {
                    req = AuthorizationMessages.fromProto(original);
                    if (req.isReversal() || req.isAdvice() || request.getAuthorizationId().isBlank()) {
                        throw new IllegalArgumentException("advice invalido");
                    }
                } catch (IllegalArgumentException | NullPointerException e) {
                    u.low("outcome", "invalid");
                    out.onError(Status.INVALID_ARGUMENT.withDescription("advice invalido").asRuntimeException());
                    return;
                }
                AuthorizationEngine.AdviceResult result = engine.advise(req, request.getAuthorizationId());
                u.outcome(result.response().responseCode().code())
                        .low("effect", result.effect().name().toLowerCase());
                out.onNext(AuthorizationMessages.toProto(result.response()));
                out.onCompleted();
            } catch (RuntimeException e) {
                log.error("error procesando el advice rrn={}", original.getRrn(), e);
                u.error(e);
                out.onError(Status.INTERNAL.withDescription("error interno").asRuntimeException());
            }
        } finally {
            MDC.remove("rrn");
        }
    }

    /**
     * Reverso 0420 (spec M2). Span/timer {@code switch.issuer.reversal} con tags {@code effect}
     * (released / partial / tombstone / no_effect / duplicate / collision) y {@code cause} (por que no tuvo efecto:
     * fingerprint_mismatch / original_declined / hold_not_active / invalid_replacement, o none; spec preparacion-m4).
     */
    @Override
    public void reverse(AuthorizeRequest request, StreamObserver<AuthorizeResponse> out) {
        MDC.put("rrn", request.getRrn());
        try (var u = telemetry.start("issuer.reversal", request.getRrn())) {
            u.high("rrn", request.getRrn()).high("terminal_id", request.getTerminalId());
            try {
                AuthorizationRequest req;
                try {
                    req = AuthorizationMessages.fromProto(request);
                    if (!req.isReversal()) {
                        throw new IllegalArgumentException("no es un reverso");
                    }
                } catch (IllegalArgumentException | NullPointerException e) {
                    u.low("outcome", "invalid");
                    out.onError(Status.INVALID_ARGUMENT.withDescription("reverso invalido").asRuntimeException());
                    return;
                }
                AuthorizationEngine.ReversalResult result = engine.reverse(req);
                u.outcome(result.response().responseCode().code())
                        .low("effect", result.effect().name().toLowerCase())
                        .low("cause", result.cause().name().toLowerCase());
                out.onNext(AuthorizationMessages.toProto(result.response()));
                out.onCompleted();
            } catch (RuntimeException e) {
                log.error("error procesando el reverso rrn={}", request.getRrn(), e);
                u.error(e);
                out.onError(Status.INTERNAL.withDescription("error interno").asRuntimeException());
            }
        } finally {
            MDC.remove("rrn");
        }
    }

    @Override
    public void credit(AuthorizeRequest request, StreamObserver<AuthorizeResponse> out) {
        MDC.put("rrn", request.getRrn());
        try (var u = telemetry.start("issuer.credit", request.getRrn())) {
            u.high("rrn", request.getRrn()).high("terminal_id", request.getTerminalId());
            try {
                AuthorizationRequest req;
                try {
                    req = AuthorizationMessages.fromProto(request);
                    if (!req.isCredit()) {
                        throw new IllegalArgumentException("no es un credito");
                    }
                } catch (IllegalArgumentException | NullPointerException e) {
                    u.low("outcome", "invalid");
                    out.onError(Status.INVALID_ARGUMENT.withDescription("credito invalido").asRuntimeException());
                    return;
                }
                AuthorizationResponse resp = engine.credit(req);
                u.outcome(resp.responseCode().code());
                out.onNext(AuthorizationMessages.toProto(resp));
                out.onCompleted();
            } catch (RuntimeException e) {
                log.error("error procesando el credito rrn={}", request.getRrn(), e);
                u.error(e);
                out.onError(Status.INTERNAL.withDescription("error interno").asRuntimeException());
            }
        } finally {
            MDC.remove("rrn");
        }
    }

    @Override
    public void capture(dev.miniswitch.api.issuer.v1.CaptureRequest request,
                        StreamObserver<dev.miniswitch.api.issuer.v1.CaptureSummary> out) {
        if (clearing == null) {
            out.onError(Status.UNIMPLEMENTED.withDescription("clearing no habilitado").asRuntimeException());
            return;
        }
        java.time.LocalDate day;
        try {
            day = java.time.LocalDate.parse(request.getBusinessDate());
        } catch (java.time.format.DateTimeParseException e) {
            out.onError(Status.INVALID_ARGUMENT.withDescription("fecha de negocio invalida").asRuntimeException());
            return;
        }
        try (var u = telemetry.start("issuer.clearing", null)) {
            try {
                java.util.Set<String> excluded = new java.util.HashSet<>();
                request.getExcludeList().forEach(r -> excluded.add(ClearingService.ref(r.getTerminalId(), r.getStan())));
                ClearingService.Summary s = clearing.captureDay(day, excluded);
                u.low("outcome", s.uncovered() > 0 ? "with_exposure" : "ok");
                meters.counter("switch.issuer.captured_holds").increment(s.captured());
                out.onNext(dev.miniswitch.api.issuer.v1.CaptureSummary.newBuilder()
                        .setBusinessDate(day.toString()).setCaptured(s.captured())
                        .setCapturedAmountMinor(s.capturedAmount()).setUncovered(s.uncovered())
                        .setUncoveredAmountMinor(s.uncoveredAmount()).setAlreadyCaptured(s.alreadyCaptured()).build());
                out.onCompleted();
            } catch (RuntimeException e) {
                log.error("error en el clearing de {}", day, e);
                u.error(e);
                out.onError(Status.INTERNAL.withDescription("error interno").asRuntimeException());
            }
        }
    }
}
