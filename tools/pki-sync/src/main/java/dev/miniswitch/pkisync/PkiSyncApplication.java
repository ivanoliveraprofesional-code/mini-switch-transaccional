package dev.miniswitch.pkisync;

import dev.miniswitch.aws.AwsClients;
import dev.miniswitch.aws.CrlFetcher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;

/** Ver {@link PkiSync}. Readiness: {@code pki} (certificado escrito y CRL vigente). */
@SpringBootApplication
@EnableScheduling
public class PkiSyncApplication {

    private static final Logger log = LoggerFactory.getLogger(PkiSyncApplication.class);

    public static void main(String[] args) {
        SpringApplication.run(PkiSyncApplication.class, args);
    }

    @Bean
    PkiSync pkiSync(@Value("${pki-sync.tls-dir:/run/secrets/tls}") Path tlsDir,
                    @Value("${pki-sync.crl-file:/run/secrets/crl/crl.pem}") Path crlFile,
                    @Value("${pki-sync.crl-bucket}") String bucket,
                    @Value("${pki-sync.ca-arns}") List<String> caArns,
                    @Value("${pki-sync.crl-every:5m}") Duration every,
                    @Value("${switch.aws.region:us-east-1}") String region,
                    @Value("${switch.aws.endpoint:}") String endpoint,
                    @Value("${switch.aws.ca-bundle:}") String caBundle) {
        // El cliente se arma en el primer uso (firstSync): el entrenamiento de AppCDS de la imagen levanta el contexto
        // sin configuracion y no debe fallar; sin bucket, el arranque real si falla (en firstSync).
        var fetcher = new java.util.concurrent.atomic.AtomicReference<CrlFetcher>();
        return new PkiSync(tlsDir, crlFile, () -> fetcher.updateAndGet(f -> f != null ? f
                : new CrlFetcher(AwsClients.of(region, endpoint, caBundle).s3(), bucket, caArns)).pem(),
                every, Clock.systemUTC());
    }

    /** Antes de estar listo: sin certificado o sin un primer CRL, falla y ECS reinicia la tarea (falla cerrada). */
    @Bean
    ApplicationRunner firstSync(PkiSync sync, @Value("${pki-sync.tls-json:}") String tlsJson) {
        return args -> {
            sync.writeTls(tlsJson);
            sync.refreshCrl();
        };
    }

    @Bean
    HealthIndicator pki(PkiSync sync) {
        return () -> sync.ready() ? Health.up().build() : Health.outOfService().build();
    }

    @Bean
    Refresher refresher(PkiSync sync) {
        return new Refresher(sync);
    }

    /** El CRL se re-baja cada {@code pki-sync.crl-every}; una falla se loguea y se reintenta en la proxima. */
    static final class Refresher {
        private final PkiSync sync;

        Refresher(PkiSync sync) {
            this.sync = sync;
        }

        @Scheduled(initialDelayString = "${pki-sync.crl-every:5m}", fixedDelayString = "${pki-sync.crl-every:5m}")
        void refresh() {
            try {
                sync.refreshCrl();
            } catch (RuntimeException e) {
                log.warn("no se pudo actualizar el CRL (se reintenta): {}", e.getClass().getSimpleName());
            }
        }
    }
}
