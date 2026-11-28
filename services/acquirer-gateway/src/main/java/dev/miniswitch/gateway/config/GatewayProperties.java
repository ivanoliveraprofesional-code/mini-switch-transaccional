package dev.miniswitch.gateway.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * Timeouts escalonados (ADR 0007): terminal (30 s) > gateway (12 s) > router (10 s) > issuer (8 s).
 * Asi el gateway es siempre la capa que se entera primero de un timeout que debe originar el reverso.
 * {@code safCapacity}: reversos que el gateway retiene mientras Kafka no los acepta (spec M2).
 * {@code safDir}: carpeta del journal durable del SAF (volumen persistente). Vacia = solo memoria (dev/tests).
 * {@code terminalStatusTimeout}: cuanto se espera a leer terminal.status antes de aceptar terminales (ADR 0030); si no
 * alcanza, el gateway no arranca.
 */
@ConfigurationProperties("gateway")
public record GatewayProperties(
        @DefaultValue("0.0.0.0") String host,
        @DefaultValue("8583") int port,
        @DefaultValue("500") int maxConnections,
        @DefaultValue("120s") Duration idleTimeout,
        @DefaultValue("2048") int maxFrameLength,
        @DefaultValue("12s") Duration routerTimeout,
        @DefaultValue("zpk/switch-issuer") String zonePinKey,
        @DefaultValue("http://localhost:8091") String tokenVaultUrl,
        @DefaultValue("10000") int safCapacity,
        @DefaultValue("") String safDir,
        @DefaultValue("60s") Duration terminalStatusTimeout,
        @DefaultValue("10m") Duration tokenCacheTtl,
        @DefaultValue("100000") int tokenCacheMaxEntries) {
}
