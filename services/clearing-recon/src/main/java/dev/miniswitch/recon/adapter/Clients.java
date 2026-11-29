package dev.miniswitch.recon.adapter;

import dev.miniswitch.api.issuer.v1.CaptureRequest;
import dev.miniswitch.api.issuer.v1.HoldRef;
import dev.miniswitch.api.issuer.v1.IssuerAuthorizationGrpc;
import dev.miniswitch.recon.domain.Model.CaptureSummary;
import dev.miniswitch.recon.domain.Model.QrDecision;
import dev.miniswitch.recon.domain.Model.QrSession;
import dev.miniswitch.recon.domain.Ports;
import io.grpc.ManagedChannel;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.LocalDate;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Adaptadores salientes de la conciliacion, con mTLS e identidad svc/clearing-recon en gRPC y HTTP (ADR 0018). */
public final class Clients {

    private Clients() {
    }

    /** rpc Capture del emisor. El clearing de un dia puede tardar: deadline amplio. */
    public static final class GrpcIssuerClearing implements Ports.IssuerClearing, AutoCloseable {
        private final ManagedChannel channel;
        private final Duration deadline;

        public GrpcIssuerClearing(ManagedChannel channel, Duration deadline) {
            this.channel = channel;
            this.deadline = deadline;
        }

        @Override
        public CaptureSummary capture(LocalDate day, Collection<String> excluded) {
            CaptureRequest.Builder req = CaptureRequest.newBuilder().setBusinessDate(day.toString());
            for (String ref : excluded) {
                int slash = ref.lastIndexOf('/');
                req.addExclude(HoldRef.newBuilder().setTerminalId(ref.substring(0, slash))
                        .setStan(ref.substring(slash + 1)));
            }
            // waitForReady: la captura es batch (deadline largo). Si el emisor se acaba de reiniciar, el canal esta en
            // backoff de reconexion y sin esto el RPC falla al instante con el ultimo error, aunque el emisor ya este
            // arriba (lo atrapo el escenario de caos C4). El router no lo usa: con 8 s de deadline y STIP, fallar
            // rapido es lo correcto ahi.
            var s = IssuerAuthorizationGrpc.newBlockingStub(channel).withWaitForReady()
                    .withDeadlineAfter(deadline.toMillis(), TimeUnit.MILLISECONDS).capture(req.build());
            return new CaptureSummary(s.getCaptured(), s.getCapturedAmountMinor(), s.getUncovered(),
                    s.getUncoveredAmountMinor(), s.getAlreadyCaptured());
        }

        @Override
        public void close() {
            channel.shutdownNow();
        }
    }

    /** Endpoints internos de qr-service; la identidad es el certificado mTLS de svc/clearing-recon (ADR 0018). */
    public static final class HttpQrClient implements Ports.QrPort {
        private final RestClient http;

        public HttpQrClient(RestClient http) {
            this.http = http;
        }

        @Override
        public List<QrSession> open() {
            return http.get().uri("/internal/v1/qr/sessions/open").retrieve()
                    .body(new ParameterizedTypeReference<>() {
                    });
        }

        @Override
        public void decide(QrDecision d) {
            Map<String, Object> body = new HashMap<>();
            body.put("outcome", d.outcome());
            body.put("verifiedMinor", d.verifiedMinor());
            body.put("dispensedMinor", d.dispensedMinor());
            http.post().uri("/internal/v1/qr/sessions/{id}/reconciliation", d.sessionId())
                    .contentType(MediaType.APPLICATION_JSON).body(body).retrieve().toBodilessEntity();
        }

        @Override
        public int relay() {
            Map<?, ?> r = http.post().uri("/internal/v1/qr/relay").retrieve().body(Map.class);
            return r == null ? 0 : ((Number) r.get("delivered")).intValue();
        }

        @Override
        public List<String> notCapturable() {
            List<QrSession> sessions = http.get().uri("/internal/v1/qr/holds/not-capturable")
                    .retrieve().body(new ParameterizedTypeReference<>() {
                    });
            return sessions == null ? List.of()
                    : sessions.stream().filter(s -> s.stan() != null).map(s -> s.acquirerTerminal() + "/" + s.stan())
                    .toList();
        }
    }

    /**
     * Archivos en un directorio local (volumen). Escritura atomica: temporal + rename, asi nunca queda un archivo a
     * medias. En AWS: S3 con object lock.
     */
    public static final class DirectoryFileSink implements Ports.FileSink {
        private final Path dir;

        public DirectoryFileSink(Path dir) {
            this.dir = dir;
        }

        @Override
        public void write(String name, String content) {
            if (!name.matches("[A-Za-z0-9._-]+")) {
                throw new IllegalArgumentException("nombre de archivo invalido");
            }
            try {
                Files.createDirectories(dir);
                Path tmp = dir.resolve(name + ".tmp");
                Files.writeString(tmp, content, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                        StandardOpenOption.SYNC);
                Files.move(tmp, dir.resolve(name), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.io.IOException e) {
                throw new IllegalStateException("no se pudo escribir el archivo de clearing", e);
            }
        }
    }
}
