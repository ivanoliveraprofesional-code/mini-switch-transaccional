package dev.miniswitch.issuer.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * @param businessZone zona horaria del dia de negocio (limites diarios)
 * @param grpcPort     puerto del servidor gRPC (0 = no levantar)
 * @param outbox       relay del outbox
 */
@ConfigurationProperties("issuer")
public record IssuerProperties(
        @DefaultValue("America/Argentina/Buenos_Aires") String businessZone,
        @DefaultValue("9090") int grpcPort,
        @DefaultValue Outbox outbox) {

    public record Outbox(@DefaultValue("false") boolean relayEnabled,
                         @DefaultValue("500") long pollMillis,
                         @DefaultValue("100") int batchSize) {
    }
}
