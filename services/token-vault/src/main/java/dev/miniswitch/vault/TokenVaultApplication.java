package dev.miniswitch.vault;

import dev.miniswitch.aws.AwsClients;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.services.kms.KmsClient;

import java.util.Base64;

@SpringBootApplication
@ConfigurationPropertiesScan
public class TokenVaultApplication {

    public static void main(String[] args) {
        SpringApplication.run(TokenVaultApplication.class, args);
    }

    /**
     * KEK: KMS si hay alias (M6, ADR 0035), con la local solo para desenvolver registros viejos; si no, la local.
     * Sin ninguna de las dos el servicio no arranca.
     */
    @Bean
    KeyEncryptionService keyEncryptionService(VaultProperties p, ObjectProvider<KmsClient> kms) {
        boolean local = p.kekBase64() != null && !p.kekBase64().isBlank();
        java.util.List<KeyEncryptionService> legacy = local
                ? java.util.List.of(new LocalKeyEncryptionService(p.kekId(), Base64.getDecoder().decode(p.kekBase64())))
                : java.util.List.of();
        if (p.kmsKeyAlias() != null && !p.kmsKeyAlias().isBlank()) {
            return new RoutingKeyEncryptionService(new KmsKeyEncryptionService(kms.getObject(), p.kmsKeyAlias()),
                    legacy);
        }
        if (!local) {
            throw new IllegalStateException("falta la KEK: vault.kms-key-alias (KMS) o vault.kek-base64 (VAULT_KEK)");
        }
        return legacy.getFirst();
    }

    @Bean
    @ConditionalOnExpression("'${vault.kms-key-alias:}' != ''")
    KmsClient kmsClient(@Value("${switch.aws.region:us-east-1}") String region,
                        @Value("${switch.aws.endpoint:}") String endpoint,
                        @Value("${switch.aws.ca-bundle:}") String caBundle) {
        return AwsClients.of(region, endpoint, caBundle).kms();
    }

    /** El primer tokenize no paga el handshake con KMS; DescribeKey no tiene efectos. */
    @Bean
    @ConditionalOnExpression("'${vault.kms-key-alias:}' != ''")
    dev.miniswitch.observability.WarmUp vaultKmsWarmUp(KmsClient kms, VaultProperties p) {
        return dev.miniswitch.observability.WarmUp.of("kms", () -> {
            new KmsKeyEncryptionService(kms, p.kmsKeyAlias()).check();
            return null;
        });
    }

    /** HSM en proceso (M1/M2). En el emulador AWS: Payment Cryptography detras de la misma interfaz. */
    @Bean
    dev.miniswitch.crypto.PinVerifier pinVerifier() {
        return dev.miniswitch.hsm.HsmMock.withAllDevKeys();
    }

    @Bean
    TokenVault tokenVault(JdbcClient jdbc, TransactionTemplate tx, KeyEncryptionService kek, VaultProperties p) {
        if (p.indexKeyBase64() == null || p.indexKeyBase64().isBlank()) {
            throw new IllegalStateException("falta vault.index-key-base64 (secreto VAULT_INDEX_KEY)");
        }
        return new TokenVault(jdbc, tx, kek, Base64.getDecoder().decode(p.indexKeyBase64()));
    }
}
