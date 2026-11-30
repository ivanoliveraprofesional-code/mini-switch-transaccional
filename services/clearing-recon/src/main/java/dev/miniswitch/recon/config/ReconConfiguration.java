package dev.miniswitch.recon.config;

import tools.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import dev.miniswitch.api.Topics;
import dev.miniswitch.recon.adapter.Clients;
import dev.miniswitch.recon.adapter.JdbcLedgerReader;
import dev.miniswitch.recon.adapter.JdbcReconStore;
import dev.miniswitch.recon.adapter.S3FileSink;
import dev.miniswitch.recon.domain.DailyClearing;
import dev.miniswitch.recon.domain.Ports;
import dev.miniswitch.recon.domain.Reconciler;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.client.RestClient;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
public class ReconConfiguration {

    private static final Logger log = LoggerFactory.getLogger(ReconConfiguration.class);

    // ------------------------------------------------------------------ bases: la propia (primaria) y el ledger (ro)

    @Bean
    @Primary
    @ConfigurationProperties("spring.datasource")
    DataSourceProperties reconDataSourceProperties() {
        return new DataSourceProperties();
    }

    @Bean
    @Primary
    DataSource reconDataSource(DataSourceProperties reconDataSourceProperties) {
        return reconDataSourceProperties.initializeDataSourceBuilder().type(HikariDataSource.class).build();
    }

    /** Ledger del emisor con el rol de solo lectura recon_ro: la conciliacion no puede escribir el ledger. */
    @Bean(destroyMethod = "close")
    HikariDataSource ledgerDataSource(@Value("${recon.ledger.url}") String url,
                                      @Value("${recon.ledger.user:recon_ro}") String user,
                                      @Value("${recon.ledger.password:}") String password) {
        HikariDataSource ds = new HikariDataSource();
        ds.setJdbcUrl(url);
        ds.setUsername(user);
        ds.setPassword(password);
        ds.setReadOnly(true);
        ds.setMaximumPoolSize(4);
        ds.setPoolName("ledger-ro");
        return ds;
    }

    @Bean
    Ports.ReconStore reconStore(DataSource reconDataSource, ObjectMapper json) {
        return new JdbcReconStore(JdbcClient.create(reconDataSource), json);
    }

    @Bean
    Ports.LedgerReader ledgerReader(HikariDataSource ledgerDataSource) {
        return new JdbcLedgerReader(ledgerDataSource);   // con foto consistente para verificar la cadena
    }

    // ------------------------------------------------------------------ servicios

    @Bean(destroyMethod = "close")
    Clients.GrpcIssuerClearing issuerClearing(@Value("${recon.issuer-target:localhost:9090}") String target,
                                              @Value("${recon.issuer-deadline:10m}") Duration deadline,
                                              dev.miniswitch.tls.spring.SwitchTls tls) {
        return new Clients.GrpcIssuerClearing(
                dev.miniswitch.tls.grpc.GrpcTls.channel(target, tls.materialOrNull()).build(), deadline);
    }

    @Bean
    Ports.QrPort qrPort(RestClient.Builder http, @Value("${recon.qr-url:http://localhost:8092}") String url) {
        return new Clients.HttpQrClient(http.baseUrl(url).build());
    }

    /**
     * Destino del archivo: S3 con Object Lock si hay bucket (M6, ADR 0035; sin Object Lock COMPLIANCE no arranca),
     * si no un directorio local.
     */
    @Bean
    public Ports.FileSink fileSink(@Value("${recon.clearing.dir:/var/lib/mini-switch/clearing}") String dir,
                            @Value("${recon.clearing.s3-bucket:}") String bucket,
                            @Value("${switch.aws.region:us-east-1}") String region,
                            @Value("${switch.aws.endpoint:}") String endpoint,
                            @Value("${switch.aws.ca-bundle:}") String caBundle) {
        if (bucket.isBlank()) {
            return new Clients.DirectoryFileSink(Path.of(dir));
        }
        var sink = new S3FileSink(dev.miniswitch.aws.AwsClients.of(region, endpoint, caBundle).s3(), bucket);
        int days = sink.verify();
        log.info("archivo de clearing en s3://{}/{} (Object Lock COMPLIANCE, {} dias)", bucket, S3FileSink.PREFIX,
                days);
        return sink;
    }

    @Bean
    DailyClearing dailyClearing(Ports.IssuerClearing issuer, Ports.LedgerReader ledger, Ports.QrPort qr,
                                Ports.ReconStore store, Ports.FileSink files,
                                @Value("${recon.qr-acquirer-terminal:QRSRV001}") String qrTerminal) {
        return new DailyClearing(issuer, ledger, qr, store, files, new Reconciler(qrTerminal));
    }

    // ------------------------------------------------------------------ estado de terminales (ADR 0030)

    /** Sin el feed (solo tests sin Kafka) el tablero queda vacio y al dia, y no se publica nada. */
    @Bean
    dev.miniswitch.terminal.TerminalStatusBoard terminalStatusBoard(
            @Value("${recon.terminal-status-enabled:true}") boolean enabled) {
        if (!enabled) {
            log.warn("INSEGURO: recon.terminal-status-enabled=false: D6 y las acciones de operaciones no salen del "
                    + "proceso (ADR 0030)");
            return dev.miniswitch.terminal.TerminalStatusBoard.standalone();
        }
        return new dev.miniswitch.terminal.TerminalStatusBoard();
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "recon.terminal-status-enabled", havingValue = "true", matchIfMissing = true)
    dev.miniswitch.terminal.KafkaTerminalStatusFeed terminalStatusFeed(
            org.springframework.kafka.core.ConsumerFactory<String, String> cf,
            dev.miniswitch.terminal.TerminalStatusBoard board, tools.jackson.databind.ObjectMapper json) {
        return dev.miniswitch.terminal.KafkaTerminalStatusFeed.started(cf.getConfigurationProperties(), board, json);
    }

    @Bean
    dev.miniswitch.recon.adapter.ReconTerminalGuard reconTerminalGuard(
            dev.miniswitch.terminal.TerminalStatusBoard board,
            org.springframework.beans.factory.ObjectProvider<org.springframework.kafka.core.ProducerFactory<String, String>> pf,
            tools.jackson.databind.ObjectMapper json, io.micrometer.core.instrument.MeterRegistry meters,
            @Value("${recon.terminal-status-enabled:true}") boolean enabled) {
        dev.miniswitch.terminal.TerminalStatusPublisher publisher = enabled
                ? dev.miniswitch.terminal.TerminalStatusPublisher.kafka(pf.getObject().createProducer(), json,
                java.time.Duration.ofSeconds(5))
                : dev.miniswitch.terminal.TerminalStatusPublisher.none();
        return new dev.miniswitch.recon.adapter.ReconTerminalGuard(board, publisher, Clock.systemUTC(), meters);
    }

    // ------------------------------------------------------------------ tareas

    @Bean
    @ConditionalOnProperty(name = "recon.clearing.scheduled", havingValue = "true", matchIfMissing = true)
    DailyJob dailyJob(DailyClearing clearing, Ports.ReconStore store, dev.miniswitch.recon.adapter.ReconMetrics metrics,
                      dev.miniswitch.recon.adapter.ReconTerminalGuard terminals,
                      @Value("${recon.business-zone:America/Argentina/Buenos_Aires}") String zone) {
        return new DailyJob(clearing, store, metrics, terminals, Clock.system(ZoneId.of(zone)));
    }

    @Bean
    dev.miniswitch.recon.adapter.ReconMetrics reconMetrics(io.micrometer.core.instrument.MeterRegistry meters) {
        return new dev.miniswitch.recon.adapter.ReconMetrics(meters);
    }

    /** Corrida del dia anterior despues del corte (por defecto 02:00 de la zona del negocio). */
    public record DailyJob(DailyClearing clearing, Ports.ReconStore store, dev.miniswitch.recon.adapter.ReconMetrics metrics,
                           dev.miniswitch.recon.adapter.ReconTerminalGuard terminals, Clock clock) {
        @Scheduled(cron = "${recon.clearing.cron:0 0 2 * * *}", zone = "${recon.business-zone:America/Argentina/Buenos_Aires}")
        public void run() {
            LocalDate yesterday = LocalDate.now(clock).minusDays(1);
            try {
                var run = clearing.run(yesterday);
                var exceptions = store.exceptionsOf(yesterday);
                metrics.record(run, exceptions);
                terminals.afterRun(yesterday, exceptions); // D6 (ADR 0030)
            } catch (RuntimeException e) {
                log.error("fallo la conciliacion de {}", yesterday, e);
            }
        }
    }

    @Bean
    @ConditionalOnProperty(name = "recon.events.enabled", havingValue = "true", matchIfMissing = true)
    LedgerEventListener ledgerEventListener(Ports.ReconStore store) {
        return new LedgerEventListener(store);
    }

    /** Event store: guarda ledger.events (idempotente por event-id). */
    public static class LedgerEventListener {
        private final Ports.ReconStore store;

        LedgerEventListener(Ports.ReconStore store) {
            this.store = store;
        }

        @KafkaListener(topics = Topics.LEDGER_EVENTS, groupId = "${recon.events.group:clearing-recon}")
        public void onEvent(ConsumerRecord<String, String> record) {
            var id = record.headers().lastHeader("event-id");
            var type = record.headers().lastHeader("event-type");
            if (id == null || type == null) {
                log.warn("evento sin event-id o event-type en {}-{}: se ignora", record.partition(), record.offset());
                return;
            }
            store.saveEvent(UUID.fromString(new String(id.value(), StandardCharsets.UTF_8)),
                    new String(type.value(), StandardCharsets.UTF_8), record.value());
        }
    }
}
