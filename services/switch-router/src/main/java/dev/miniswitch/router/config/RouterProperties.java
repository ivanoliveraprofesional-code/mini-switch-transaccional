package dev.miniswitch.router.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * @param issuerDeadline deadline de la llamada al emisor (8 s): menor que el timeout del gateway (12 s)
 * @param tableVersion   version de la tabla de ruteo cargada
 * @param routes         prefijo de BIN → id de emisor
 * @param issuers        id de emisor → host:puerto gRPC
 */
@ConfigurationProperties("router")
public record RouterProperties(
        @DefaultValue("8s") Duration issuerDeadline,
        @DefaultValue("dev-1") String tableVersion,
        @DefaultValue List<RouteEntry> routes,
        @DefaultValue Map<String, String> issuers) {

    public record RouteEntry(String prefix, String issuer) {
    }
}
