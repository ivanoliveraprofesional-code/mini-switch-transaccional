package dev.miniswitch.tls.spring;

import dev.miniswitch.tls.TlsMaterial;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.nio.file.Path;

/**
 * {@code switch.tls.*} (ADR 0018). Variables de entorno: {@code SWITCH_TLS_ENABLED}, {@code SWITCH_TLS_CERT},
 * {@code SWITCH_TLS_KEY}, {@code SWITCH_TLS_CA}, {@code SWITCH_TLS_TERMINAL_CA}, {@code SWITCH_TLS_CRL}.
 *
 * @param enabled    falla cerrada: {@code true} por defecto; sin material el servicio no arranca
 * @param identity   nombre del servicio (sin TLS viaja como {@code X-Caller}, solo en modo inseguro)
 * @param http       servidor HTTPS de negocio (no el de management)
 * @param crl        CRL de las CA del switch (ADR 0018, etapa 3); si se configura y no verifica, no arranca
 * @param crlReload  cada cuanto se relee el CRL (sin reiniciar)
 */
@ConfigurationProperties("switch.tls")
public record SwitchTlsProperties(@DefaultValue("true") boolean enabled, Path cert, Path key, Path ca, Path terminalCa,
                                  String identity, @DefaultValue Http http, Path crl,
                                  @DefaultValue("30s") java.time.Duration crlReload) {

    public enum ClientAuth { NEED, WANT }

    /**
     * @param serverEnabled solo los servicios con API HTTP de negocio (vault, qr, recon); en el resto el puerto web
     *                      es el de management (health y metricas) y queda en texto plano dentro de la red
     * @param clientAuth    {@code need}: sin certificado no hay handshake; {@code want}: lo decide cada endpoint
     * @param trust         en que CA se confia para el certificado de cliente
     */
    public record Http(@DefaultValue("false") boolean serverEnabled, @DefaultValue("need") ClientAuth clientAuth,
                       @DefaultValue("services") TlsMaterial.Trust trust) {
    }
}
