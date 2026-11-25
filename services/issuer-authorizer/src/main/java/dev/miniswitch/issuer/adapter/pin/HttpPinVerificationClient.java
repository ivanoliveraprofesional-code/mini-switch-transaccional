package dev.miniswitch.issuer.adapter.pin;

import dev.miniswitch.issuer.domain.PinVerification;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.util.Map;

/**
 * Cliente de la verificacion de PIN del token-vault (propuesta A). Solo viajan token, PIN block bajo la ZPK y PVV;
 * vuelve un booleano. Cualquier falla de red o respuesta inesperada es {@code UNAVAILABLE} (el emisor responde 96,
 * nunca aprueba sin verificar). PENDIENTE (ADR 0018): mTLS en lugar del header X-Caller.
 */
public class HttpPinVerificationClient implements PinVerification {

    private static final Logger log = LoggerFactory.getLogger(HttpPinVerificationClient.class);

    private final RestClient http;

    public HttpPinVerificationClient(RestClient http) {
        this.http = http;
    }

    record VerifyResponse(Boolean verified) {
    }

    @Override
    public Result verify(String panToken, String pinBlockUnderZpkHex, String pvv, int pvki) {
        try {
            VerifyResponse r = http.post().uri("/v1/pin/verify")
                    .header("X-Caller", "issuer-authorizer")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("token", panToken, "pinBlock", pinBlockUnderZpkHex, "pvv", pvv, "pvki", pvki))
                    .retrieve()
                    .body(VerifyResponse.class);
            if (r == null || r.verified() == null) {
                return Result.UNAVAILABLE;
            }
            return r.verified() ? Result.MATCH : Result.MISMATCH;
        } catch (RestClientException e) {
            log.error("verificacion de PIN no disponible: {}", e.getClass().getSimpleName());
            return Result.UNAVAILABLE;
        }
    }
}
