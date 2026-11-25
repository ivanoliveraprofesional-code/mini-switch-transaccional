package dev.miniswitch.issuer.config;

import com.fasterxml.jackson.databind.ObjectMapper;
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
    IssuerStore issuerStore(JdbcClient jdbc, ObjectMapper json) {
        return new JdbcIssuerStore(jdbc, json);
    }

    @Bean
    JdbcLedgerReader ledgerReader(JdbcClient jdbc) {
        return new JdbcLedgerReader(jdbc);
    }

    @Bean
    AuthorizationEngine authorizationEngine(IssuerStore store, TransactionRunner tx, Clock clock) {
        return new AuthorizationEngine(store, tx, clock);
    }

    @Bean
    FundingService fundingService(IssuerStore store, TransactionRunner tx, Clock clock) {
        return new FundingService(store, tx, clock);
    }
}
