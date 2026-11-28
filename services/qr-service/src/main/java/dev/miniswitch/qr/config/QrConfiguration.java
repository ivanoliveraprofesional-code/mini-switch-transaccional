package dev.miniswitch.qr.config;

import dev.miniswitch.qr.adapter.grpc.GrpcIssuerClient;
import dev.miniswitch.qr.adapter.jdbc.JdbcQrStore;
import dev.miniswitch.qr.domain.IssuerPort;
import dev.miniswitch.qr.domain.QrService;
import dev.miniswitch.qr.domain.QrStore;
import dev.miniswitch.qr.domain.QrToken;
import dev.miniswitch.qr.domain.TransactionRunner;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.ZoneId;
import java.util.Base64;
import java.util.function.Supplier;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(QrProperties.class)
@EnableScheduling
public class QrConfiguration {

    private static final Logger log = LoggerFactory.getLogger(QrConfiguration.class);

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    QrStore qrStore(JdbcClient db) {
        return new JdbcQrStore(db);
    }

    @Bean
    TransactionRunner transactionRunner(PlatformTransactionManager tm) {
        TransactionTemplate t = new TransactionTemplate(tm);
        t.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return new TransactionRunner() {
            @Override
            public <T> T inTransaction(Supplier<T> work) {
                return t.execute(s -> work.get());
            }
        };
    }

    @Bean(destroyMethod = "close")
    GrpcIssuerClient issuerClient(QrProperties p, dev.miniswitch.tls.spring.SwitchTls tls) {
        // mTLS con la identidad svc/qr-service (ADR 0018): el emisor solo le permite Authorize, Reverse y Credit.
        return new GrpcIssuerClient(
                dev.miniswitch.tls.grpc.GrpcTls.channel(p.issuerTarget(), tls.materialOrNull()).build(),
                p.issuerDeadline());
    }

    /** Warm-up (spec preparacion-m4): canal gRPC con el emisor conectado antes de atender. */
    @Bean
    dev.miniswitch.observability.WarmUp qrIssuerWarmUp(GrpcIssuerClient issuer) {
        return dev.miniswitch.observability.WarmUp.of("issuer-grpc", () -> {
            issuer.connect(java.time.Duration.ofSeconds(30));
            return null;
        });
    }

    /**
     * Estado de las terminales (ADR 0030) desde terminal.status. Sin el feed (solo tests sin Kafka) el tablero queda
     * vacio y al dia: todas operan, y se avisa en cada arranque.
     */
    @Bean
    dev.miniswitch.terminal.TerminalStatusBoard terminalStatusBoard(
            @org.springframework.beans.factory.annotation.Value("${qr.terminal-status-enabled:true}") boolean enabled) {
        if (!enabled) {
            log.warn("INSEGURO: qr.terminal-status-enabled=false: no se aplica la cuarentena de terminales (ADR 0030)");
            return dev.miniswitch.terminal.TerminalStatusBoard.standalone();
        }
        return new dev.miniswitch.terminal.TerminalStatusBoard();
    }

    @Bean(destroyMethod = "close")
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name = "qr.terminal-status-enabled",
            havingValue = "true", matchIfMissing = true)
    dev.miniswitch.terminal.KafkaTerminalStatusFeed terminalStatusFeed(
            org.springframework.kafka.core.ConsumerFactory<String, String> cf,
            dev.miniswitch.terminal.TerminalStatusBoard board, tools.jackson.databind.ObjectMapper json) {
        return dev.miniswitch.terminal.KafkaTerminalStatusFeed.started(cf.getConfigurationProperties(), board, json);
    }

    @Bean
    QrToken qrToken(QrProperties p) {
        if (p.tokenKeyBase64() == null || p.tokenKeyBase64().isBlank()) {
            throw new IllegalStateException("falta qr.token-key-base64 (QR_TOKEN_KEY): no se arranca sin clave");
        }
        return new QrToken(Base64.getDecoder().decode(p.tokenKeyBase64()));
    }

    @Bean
    QrService qrService(QrStore store, TransactionRunner tx, IssuerPort issuer, QrToken tokens, Clock clock,
                        QrProperties p) {
        return new QrService(store, tx, issuer, tokens, clock, new QrService.Settings(p.ttl(), p.acquirerTerminal(),
                ZoneId.of(p.businessZone()), p.country(), p.merchantName(), p.city(), p.scanGrace(),
                p.maxAmountMinor()));
    }

    @Bean
    Tasks qrTasks(QrService qr, MeterRegistry meters) {
        return new Tasks(qr, meters);
    }

    /** Barrido por TTL y relay del outbox. Varias instancias pueden correrlos a la vez (CAS y SKIP LOCKED). */
    public static class Tasks {
        private final QrService qr;
        private final MeterRegistry meters;

        Tasks(QrService qr, MeterRegistry meters) {
            this.qr = qr;
            this.meters = meters;
        }

        @Scheduled(fixedDelayString = "${qr.expire-every:5s}")
        public void expire() {
            try {
                int n = qr.expireDue(500);
                meters.counter("switch.qr.expired").increment(n);
            } catch (RuntimeException e) {
                log.error("fallo el barrido de sesiones QR", e);
            }
        }

        @Scheduled(fixedDelayString = "${qr.relay-every:2s}")
        public void relay() {
            try {
                int n = qr.relay(50);
                meters.counter("switch.qr.issuer_commands_delivered").increment(n);
            } catch (RuntimeException e) {
                log.error("fallo el relay de comandos al emisor", e);
            }
        }
    }
}
