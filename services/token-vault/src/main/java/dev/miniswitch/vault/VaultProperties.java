package dev.miniswitch.vault;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * @param kekId                id de la KEK local
 * @param kekBase64            KEK AES-256 en base64 (secreto montado; nunca en el repo). Con KMS es opcional: si
 *                             esta, solo desenvuelve los registros viejos (migracion)
 * @param kmsKeyAlias          alias de la CMK de KMS (M6, ADR 0035); vacio = KEK local
 * @param indexKeyBase64       clave HMAC del indice de PAN (secreto montado)
 * @param detokenizePerSecond  limite de destokenizaciones por segundo
 */
@ConfigurationProperties("vault")
public record VaultProperties(
        @DefaultValue("local-kek-1") String kekId,
        String kekBase64,
        String kmsKeyAlias,
        String indexKeyBase64,
        @DefaultValue("50") int detokenizePerSecond) {
}
