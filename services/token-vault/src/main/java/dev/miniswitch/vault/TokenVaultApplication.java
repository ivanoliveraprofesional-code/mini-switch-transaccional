package dev.miniswitch.vault;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Base64;

@SpringBootApplication
@ConfigurationPropertiesScan
public class TokenVaultApplication {

    public static void main(String[] args) {
        SpringApplication.run(TokenVaultApplication.class, args);
    }

    @Bean
    KeyEncryptionService keyEncryptionService(VaultProperties p) {
        if (p.kekBase64() == null || p.kekBase64().isBlank()) {
            throw new IllegalStateException("falta vault.kek-base64 (secreto VAULT_KEK)");
        }
        return new LocalKeyEncryptionService(p.kekId(), Base64.getDecoder().decode(p.kekBase64()));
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
