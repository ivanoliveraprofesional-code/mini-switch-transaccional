package dev.miniswitch.qr.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Wallet (ADR 0019, ADR 0034). {@code issuer}: el {@code iss} publico del realm (el que ve la wallet);
 * {@code jwkSetUri}: donde qr-service baja las claves (red interna, HTTPS con la CA de servicios). Sin issuer ni JWKS
 * el servicio no arranca.
 */
@ConfigurationProperties("qr.wallet")
public record WalletSecurityProperties(
        String issuer,
        String jwkSetUri,
        String audience,
        Duration clockSkew,
        Duration proofReplayWindow,
        int ipPerMinute,
        int createPerMinute,
        int readPerMinute) {

    public WalletSecurityProperties {
        audience = audience == null ? "qr-service" : audience;
        clockSkew = clockSkew == null ? Duration.ofSeconds(30) : clockSkew;
        // el proof vale ~60 s (iat) en Spring Security; su jti se recuerda el doble
        proofReplayWindow = proofReplayWindow == null ? Duration.ofMinutes(2) : proofReplayWindow;
        ipPerMinute = ipPerMinute <= 0 ? 60 : ipPerMinute;
        createPerMinute = createPerMinute <= 0 ? 10 : createPerMinute;
        readPerMinute = readPerMinute <= 0 ? 60 : readPerMinute;
    }
}
