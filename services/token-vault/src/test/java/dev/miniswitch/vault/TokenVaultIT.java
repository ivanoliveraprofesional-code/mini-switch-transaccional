package dev.miniswitch.vault;

import com.zaxxer.hikari.HikariDataSource;
import dev.miniswitch.common.pan.Pan;
import dev.miniswitch.common.pan.PanToken;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class TokenVaultIT {

    static PostgreSQLContainer<?> pg;
    static HikariDataSource ds;
    static TokenVault vault;
    static JdbcClient jdbc;

    @BeforeAll
    @SuppressWarnings("resource")
    static void start() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        pg = new PostgreSQLContainer<>("postgres:17-alpine").withDatabaseName("vault")
                .withTmpFs(Map.of("/var/lib/postgresql/data", "rw")).withStartupTimeout(Duration.ofMinutes(3));
        pg.start();
        ds = new HikariDataSource();
        ds.setJdbcUrl(pg.getJdbcUrl());
        ds.setUsername(pg.getUsername());
        ds.setPassword(pg.getPassword());
        Flyway.configure().dataSource(ds).locations("classpath:db/migration/vault").load().migrate();
        jdbc = JdbcClient.create(ds);
        byte[] kek = new byte[32];
        byte[] idx = new byte[32];
        new SecureRandom().nextBytes(kek);
        new SecureRandom().nextBytes(idx);
        vault = new TokenVault(jdbc, new TransactionTemplate(new DataSourceTransactionManager(ds)),
                new LocalKeyEncryptionService("test-kek", kek), idx);
    }

    @AfterAll
    static void stop() {
        if (ds != null) {
            ds.close();
            pg.stop();
        }
    }

    @Test
    void tokenizarEsIdempotenteYReversibleSoloPorLaBoveda() {
        Pan pan = Pan.of("4111111111111111");
        PanToken t1 = vault.tokenize(pan);
        PanToken t2 = vault.tokenize(pan);
        assertThat(t2).isEqualTo(t1);
        assertThat(vault.detokenize(t1, "acquirer-gateway", "test")).contains(pan);
        assertThat(jdbc.sql("SELECT count(*) FROM detokenization_audit").query(Long.class).single()).isPositive();
    }

    @Test
    void elPanNoAparecaEnClaroEnLaBase() {
        Pan pan = Pan.of("5500000000000004");
        vault.tokenize(pan);
        List<byte[]> blobs = jdbc.sql("SELECT pan_ciphertext FROM token").query(byte[].class).list();
        for (byte[] b : blobs) {
            assertThat(new String(b, StandardCharsets.ISO_8859_1)).doesNotContain(pan.reveal());
        }
        String dump = jdbc.sql("SELECT string_agg(t::text, '|') FROM token t").query(String.class).single();
        assertThat(dump).doesNotContain(pan.reveal());
    }

    @Test
    void tokenizacionConcurrenteDelMismoPanDaUnSoloToken() throws Exception {
        Pan pan = Pan.of("4000000000000002");
        try (ExecutorService pool = Executors.newFixedThreadPool(16)) {
            List<Future<PanToken>> fs = IntStream.range(0, 16).mapToObj(i -> pool.submit(() -> vault.tokenize(pan))).toList();
            PanToken first = fs.get(0).get();
            for (Future<PanToken> f : fs) {
                assertThat(f.get()).isEqualTo(first);
            }
        }
    }

    @Test
    void ciphertextAlteradoNoSeDescifra() {
        Pan pan = Pan.of("4012888888881881");
        PanToken t = vault.tokenize(pan);
        jdbc.sql("UPDATE token SET pan_ciphertext = set_byte(pan_ciphertext, 20, get_byte(pan_ciphertext, 20) # 1) WHERE token = :t")
                .param("t", t.value()).update();
        assertThatThrownBy(() -> vault.detokenize(t, "acquirer-gateway", "test"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining(pan.reveal());
    }

    @Test
    void auditoriaEsAppendOnly() {
        vault.detokenize(new PanToken("4111110000001112"), "x", "y");
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM detokenization_audit").update())
                .rootCause().hasMessageContaining("append-only");
    }
}
