package dev.miniswitch.vault;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Verificacion de PIN en el CDE (propuesta A).
 *
 * @param zonePinKey      clave bajo la que llega el PIN block desde el emisor (la ZPK de la zona switch-emisor)
 * @param pvk             clave de verificacion de PIN del emisor
 * @param verifyPerSecond limite de verificaciones por segundo (frena ataques de fuerza bruta contra el HSM)
 */
@ConfigurationProperties("vault.pin")
public record PinProperties(
        @DefaultValue("zpk/switch-issuer") String zonePinKey,
        @DefaultValue("pvk/issuer-a") String pvk,
        @DefaultValue("1000") int verifyPerSecond) {
}
