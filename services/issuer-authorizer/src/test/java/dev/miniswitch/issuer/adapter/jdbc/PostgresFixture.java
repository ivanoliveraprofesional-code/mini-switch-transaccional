package dev.miniswitch.issuer.adapter.jdbc;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import dev.miniswitch.issuer.domain.TransactionRunner;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

import javax.sql.DataSource;
import java.time.Duration;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Postgres real con los roles del entorno (arquitectura 7.5): el owner/migrator corre Flyway y la
 * aplicacion se conecta como {@code issuer_app}, sin UPDATE/DELETE sobre el ledger.
 */
final class PostgresFixture implements AutoCloseable {

    static final String IMAGE = "postgres:17-alpine";
    static final String APP_PASSWORD = "app-test-only";

    final PostgreSQLContainer<?> pg;
    final HikariDataSource ownerDs;
    final HikariDataSource appDs;

    @SuppressWarnings("resource")
    PostgresFixture() {
        pg = new PostgreSQLContainer<>(IMAGE).withDatabaseName("issuer")
                .withTmpFs(Map.of("/var/lib/postgresql/data", "rw")).withStartupTimeout(Duration.ofMinutes(3));
        pg.start();
        ownerDs = ds(pg.getUsername(), pg.getPassword());
        JdbcClient.create(ownerDs).sql("CREATE ROLE issuer_app LOGIN PASSWORD '" + APP_PASSWORD + "'").update();
        JdbcClient.create(ownerDs).sql("CREATE ROLE recon_ro LOGIN PASSWORD 'ro-test-only'").update();
        Flyway.configure().dataSource(ownerDs).locations("classpath:db/migration/issuer").load().migrate();
        appDs = ds("issuer_app", APP_PASSWORD);
    }

    private HikariDataSource ds(String user, String password) {
        HikariDataSource ds = new HikariDataSource();
        ds.setJdbcUrl(pg.getJdbcUrl());
        ds.setUsername(user);
        ds.setPassword(password);
        ds.setMaximumPoolSize(32);
        return ds;
    }

    JdbcIssuerStore appStore() {
        return new JdbcIssuerStore(JdbcClient.create(appDs), new ObjectMapper());
    }

    JdbcClient owner() {
        return JdbcClient.create(ownerDs);
    }

    JdbcClient app() {
        return JdbcClient.create(appDs);
    }

    static TransactionRunner tx(DataSource ds) {
        TransactionTemplate t = new TransactionTemplate(new DataSourceTransactionManager(ds));
        t.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return new TransactionRunner() {
            @Override
            public <T> T inTransaction(Supplier<T> work) {
                return t.execute(s -> work.get());
            }
        };
    }

    void customer(String accountId, String token, long dailyLimit) {
        owner().sql("INSERT INTO account (account_id, kind, currency, daily_limit_minor) VALUES (:a, 'CUSTOMER', '032', :l)")
                .param("a", accountId).param("l", dailyLimit).update();
        owner().sql("INSERT INTO card (pan_token, account_id) VALUES (:t, :a)")
                .param("t", token).param("a", accountId).update();
    }

    @Override
    public void close() {
        appDs.close();
        ownerDs.close();
        pg.stop();
    }
}
