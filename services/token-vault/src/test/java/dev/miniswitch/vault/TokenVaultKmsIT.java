package dev.miniswitch.vault;

import com.zaxxer.hikari.HikariDataSource;
import dev.miniswitch.aws.AwsClients;
import dev.miniswitch.common.pan.Pan;
import dev.miniswitch.common.pan.PanToken;
import dev.miniswitch.tls.testing.AwsEmulator;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.InvalidCiphertextException;

import java.net.URI;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Spec M6-aws A1-A3: la KEK del vault en KMS (aws-emulator). */
class TokenVaultKmsIT {

    static final String ALIAS = "alias/token-vault-kek";

    static AwsEmulator aws;
    static PostgreSQLContainer pg;
    static HikariDataSource ds;
    static JdbcClient jdbc;
    static TransactionTemplate tx;
    static KmsClient kms;
    static byte[] index = new byte[32];
    static byte[] localKek = new byte[32];

    @BeforeAll
    @SuppressWarnings("resource")
    static void start() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        aws = AwsEmulator.start();
        pg = new PostgreSQLContainer("postgres:17-alpine").withDatabaseName("vault")
                .withTmpFs(Map.of("/var/lib/postgresql/data", "rw")).withStartupTimeout(Duration.ofMinutes(3));
        pg.start();
        ds = new HikariDataSource();
        ds.setJdbcUrl(pg.getJdbcUrl());
        ds.setUsername(pg.getUsername());
        ds.setPassword(pg.getPassword());
        Flyway.configure().dataSource(ds).locations("classpath:db/migration/vault").load().migrate();
        jdbc = JdbcClient.create(ds);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        new SecureRandom().nextBytes(index);
        new SecureRandom().nextBytes(localKek);
        kms = clients(aws.endpoint()).kms();
        String keyId = kms.createKey(r -> r.description("KEK del vault (test)")).keyMetadata().keyId();
        kms.createAlias(r -> r.aliasName(ALIAS).targetKeyId(keyId));
    }

    static AwsClients clients(URI endpoint) {
        return new AwsClients(AwsEmulator.REGION, endpoint, aws.caBundle(), StaticCredentialsProvider.create(
                AwsBasicCredentials.create(aws.accessKeyId(), aws.secretAccessKey())));
    }

    @AfterAll
    static void stop() {
        if (ds != null) {
            ds.close();
            pg.stop();
        }
        if (aws != null) {
            aws.close();
        }
    }

    static TokenVault vault(KeyEncryptionService kek) {
        return new TokenVault(jdbc, tx, kek, index);
    }

    static KeyEncryptionService local() {
        return new LocalKeyEncryptionService("local-kek-1", localKek);
    }

    static KeyEncryptionService kmsPrimary(KmsClient client) {
        return new RoutingKeyEncryptionService(new KmsKeyEncryptionService(client, ALIAS), List.of(local()));
    }

    @Test
    void a1_conKmsTokenizaYDestokenizaYElDekQuedaEnvueltoConContexto() {
        Pan pan = Pan.of("4111111111111111");
        TokenVault vault = vault(kmsPrimary(kms));
        PanToken token = vault.tokenize(pan);
        assertThat(vault.detokenize(token, "acquirer-gateway", "test")).contains(pan);

        var row = jdbc.sql("SELECT kek_id, dek_wrapped FROM token WHERE token = :t").param("t", token.value())
                .query((rs, n) -> Map.entry(rs.getString(1), rs.getBytes(2))).single();
        assertThat(row.getKey()).isEqualTo("kms:" + ALIAS);
        assertThat(row.getValue().length).isGreaterThan(32);
        // el ciphertext esta atado al uso: otro contexto de cifrado no lo abre
        assertThatThrownBy(() -> kms.decrypt(r -> r.ciphertextBlob(SdkBytes.fromByteArray(row.getValue()))
                .encryptionContext(Map.of("purpose", "otra-cosa"))))
                .isInstanceOf(InvalidCiphertextException.class);
        assertThatThrownBy(() -> kms.decrypt(r -> r.ciphertextBlob(SdkBytes.fromByteArray(row.getValue()))))
                .isInstanceOf(InvalidCiphertextException.class);
    }

    @Test
    void a2_unRegistroConLaKekLocalSeSigueLeyendoYLoNuevoVaAKms() {
        Pan viejo = Pan.of("5500000000000004");
        PanToken t1 = vault(local()).tokenize(viejo);
        TokenVault migrado = vault(kmsPrimary(kms));
        assertThat(migrado.detokenize(t1, "acquirer-gateway", "test")).contains(viejo);

        Pan nuevo = Pan.of("4000000000000002");
        PanToken t2 = migrado.tokenize(nuevo);
        assertThat(kekOf(t1)).isEqualTo("local-kek-1");
        assertThat(kekOf(t2)).isEqualTo("kms:" + ALIAS);

        // sin la KEK local, el registro viejo no se adivina
        TokenVault soloKms = vault(new KmsKeyEncryptionService(kms, ALIAS));
        assertThatThrownBy(() -> soloKms.detokenize(t1, "acquirer-gateway", "test"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("KEK desconocida");
    }

    @Test
    void a3_conKmsCaidoFallaSinGuardarNada() {
        // un puerto sin nadie escuchando: KMS inalcanzable
        try (KmsClient caido = clients(URI.create("https://127.0.0.1:1")).kms()) {
            TokenVault vault = vault(kmsPrimary(caido));
            long antes = count();
            assertThatThrownBy(() -> vault.tokenize(Pan.of("4012888888881881")))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("KMS")
                    .hasMessageNotContaining("4012888888881881");
            assertThat(count()).isEqualTo(antes);
        }
    }

    @Test
    void elWarmUpVerificaQueLaCmkExistaYEsteHabilitada() {
        new KmsKeyEncryptionService(kms, ALIAS).check();
        assertThatThrownBy(() -> new KmsKeyEncryptionService(kms, "alias/no-existe").check())
                .isInstanceOf(software.amazon.awssdk.services.kms.model.NotFoundException.class);
        assertThatThrownBy(() -> new KmsKeyEncryptionService(kms, "token-vault-kek"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    static String kekOf(PanToken t) {
        return jdbc.sql("SELECT kek_id FROM token WHERE token = :t").param("t", t.value()).query(String.class)
                .single();
    }

    static long count() {
        return jdbc.sql("SELECT count(*) FROM token").query(Long.class).single();
    }
}
