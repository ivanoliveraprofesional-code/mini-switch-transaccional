package dev.miniswitch.qr.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Configuracion de qr-service. La clave HMAC de tokens llega por variable de entorno (en AWS: KMS/Secrets Manager); si
 * falta, el servicio no arranca.
 */
@ConfigurationProperties("qr")
public record QrProperties(
        String tokenKeyBase64,
        Duration ttl,
        Duration scanGrace,
        String acquirerTerminal,
        String businessZone,
        String country,
        String merchantName,
        String city,
        long maxAmountMinor,
        String issuerTarget,
        Duration issuerDeadline,
        Duration expireEvery,
        Duration relayEvery) {

    /** Defaults de la spec M3; la clave y el destino del emisor no tienen default (se validan al crear los beans). */
    public QrProperties {
        ttl = ttl == null ? Duration.ofSeconds(120) : ttl;
        scanGrace = scanGrace == null ? Duration.ofSeconds(15) : scanGrace;
        acquirerTerminal = acquirerTerminal == null ? "QRSRV001" : acquirerTerminal;
        businessZone = businessZone == null ? "America/Argentina/Buenos_Aires" : businessZone;
        country = country == null ? "AR" : country;
        merchantName = merchantName == null ? "MINI SWITCH ATM" : merchantName;
        city = city == null ? "BUENOS AIRES" : city;
        maxAmountMinor = maxAmountMinor <= 0 ? 10_000_000 : maxAmountMinor;
        issuerTarget = issuerTarget == null ? "localhost:9090" : issuerTarget;
        issuerDeadline = issuerDeadline == null ? Duration.ofSeconds(8) : issuerDeadline;
        expireEvery = expireEvery == null ? Duration.ofSeconds(5) : expireEvery;
        relayEvery = relayEvery == null ? Duration.ofSeconds(2) : relayEvery;
    }
}
