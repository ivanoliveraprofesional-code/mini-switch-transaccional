package dev.miniswitch.issuer.config;

import tools.jackson.databind.ObjectMapper;
import dev.miniswitch.issuer.adapter.jdbc.JdbcIssuerStore;
import dev.miniswitch.issuer.adapter.jdbc.JdbcLedgerReader;
import dev.miniswitch.issuer.domain.AuthorizationEngine;
import dev.miniswitch.issuer.domain.FundingService;
import dev.miniswitch.issuer.domain.IssuerStore;
import dev.miniswitch.issuer.domain.TransactionRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.ZoneId;

@Configuration(proxyBeanMethods = false)
public class IssuerConfiguration {

    @Bean
    Clock clock(IssuerProperties props) {
        return Clock.system(ZoneId.of(props.businessZone()));
    }

    @Bean
    TransactionRunner transactionRunner(PlatformTransactionManager txManager) {
        TransactionTemplate template = new TransactionTemplate(txManager);
        template.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        template.setTimeout(5);
        return new TransactionRunner() {
            @Override
            public <T> T inTransaction(java.util.function.Supplier<T> work) {
                return template.execute(status -> work.get());
            }
        };
    }

    @Bean
    IssuerStore issuerStore(JdbcClient jdbc, ObjectMapper json,
                            org.springframework.beans.factory.ObjectProvider<io.micrometer.tracing.Tracer> tracer,
                            org.springframework.beans.factory.ObjectProvider<io.micrometer.tracing.propagation.Propagator> propagator) {
        // El evento del outbox sigue la traza de la autorizacion (spec preparacion-m4).
        return new JdbcIssuerStore(jdbc, json, dev.miniswitch.issuer.outbox.TraceContextCapture.of(
                tracer.getIfAvailable(), propagator.getIfAvailable()));
    }

    @Bean
    JdbcLedgerReader ledgerReader(JdbcClient jdbc) {
        return new JdbcLedgerReader(jdbc);
    }

    @Bean
    AuthorizationEngine authorizationEngine(IssuerStore store, TransactionRunner tx, Clock clock,
                                            dev.miniswitch.issuer.domain.PinVerification pins) {
        return new AuthorizationEngine(store, tx, clock, pins);
    }

    /**
     * Verificacion de PIN en el CDE (propuesta A). Builder de Spring: instrumentado (span HTTP + traceparent hacia el
     * token-vault). Timeout corto: si el vault no responde, el emisor rechaza con 96.
     */
    @Bean
    dev.miniswitch.issuer.domain.PinVerification pinVerification(
            org.springframework.web.client.RestClient.Builder http,
            @org.springframework.beans.factory.annotation.Value("${issuer.pin.vault-url:http://localhost:8091}") String url,
            @org.springframework.beans.factory.annotation.Value("${issuer.pin.timeout:2s}") java.time.Duration timeout,
            dev.miniswitch.tls.spring.SwitchTls tls) {
        // La factory propia lleva el mTLS (ADR 0018): reemplazarla por una sin TLS dejaria al emisor sin identidad.
        var factory = tls.httpRequestFactory(timeout, timeout);
        return new dev.miniswitch.issuer.adapter.pin.HttpPinVerificationClient(
                http.baseUrl(url).requestFactory(factory).build());
    }

    /**
     * Warm-up (spec preparacion-m4): conexiones TLS al pool y las consultas del camino de autorizacion, solo lectura.
     * Varias conexiones a la vez para que el primer pico no las abra de a una (cada una es TLS 1.3 + SCRAM).
     */
    @Bean
    dev.miniswitch.observability.WarmUp issuerPostgresWarmUp(javax.sql.DataSource ds) {
        return dev.miniswitch.observability.WarmUp.of("postgres", () -> {
            java.util.List<java.sql.Connection> abiertas = new java.util.ArrayList<>();
            try {
                for (int i = 0; i < 4; i++) {
                    java.sql.Connection c = ds.getConnection();
                    abiertas.add(c);
                    try (var st = c.prepareStatement("SELECT a.account_id FROM card c JOIN account a USING (account_id)"
                            + " WHERE c.pan_token = ?")) {
                        st.setString(1, "warm-up");
                        st.executeQuery().close();
                    }
                    try (var st = c.prepareStatement("SELECT seq, head_hash FROM ledger_chain_shard WHERE chain = 0")) {
                        st.executeQuery().close();
                    }
                }
            } finally {
                for (java.sql.Connection c : abiertas) {
                    c.close();
                }
            }
            return null;
        });
    }

    @Bean
    dev.miniswitch.observability.WarmUp issuerVaultWarmUp(dev.miniswitch.issuer.domain.PinVerification pin) {
        return dev.miniswitch.observability.WarmUp.of("vault-pin", () -> {
            if (pin instanceof dev.miniswitch.issuer.adapter.pin.HttpPinVerificationClient http) {
                http.warmUp();
            }
            return null;
        });
    }

    @Bean
    FundingService fundingService(IssuerStore store, TransactionRunner tx, Clock clock) {
        return new FundingService(store, tx, clock);
    }

    @Bean
    dev.miniswitch.issuer.domain.ClearingService clearingService(IssuerStore store, AuthorizationEngine engine) {
        return new dev.miniswitch.issuer.domain.ClearingService(store, engine,
                dev.miniswitch.issuer.domain.ClearingService.DEFAULT_PARALLELISM,
                // lock no conseguido, timeout de la sentencia o de la transaccion, serializacion: se reintenta
                e -> e instanceof org.springframework.dao.TransientDataAccessException
                        || e instanceof org.springframework.transaction.TransactionTimedOutException);
    }

    /** Purga diaria de idempotencia (M5). La base solo acepta 300-360 dias: la clave usa MMDD y se repite cada anio. */
    @Bean
    PurgeJob purgeJob(dev.miniswitch.issuer.domain.ClearingService clearing,
                      @org.springframework.beans.factory.annotation.Value("${issuer.maintenance.retention-days:330}")
                      int retentionDays) {
        return new PurgeJob(clearing, retentionDays);
    }

    public record PurgeJob(dev.miniswitch.issuer.domain.ClearingService clearing, int retentionDays) {
        @org.springframework.scheduling.annotation.Scheduled(cron = "${issuer.maintenance.purge-cron:0 30 3 * * *}")
        public void run() {
            try {
                clearing.purgeProcessed(retentionDays);
            } catch (RuntimeException e) {
                org.slf4j.LoggerFactory.getLogger(PurgeJob.class).error("fallo la purga de idempotencia", e);
            }
        }
    }
}
