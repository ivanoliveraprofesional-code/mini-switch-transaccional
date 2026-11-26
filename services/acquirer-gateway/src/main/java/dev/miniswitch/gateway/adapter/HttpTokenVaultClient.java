package dev.miniswitch.gateway.adapter;

import dev.miniswitch.common.pan.Pan;
import dev.miniswitch.common.pan.PanToken;
import dev.miniswitch.gateway.processing.TokenizationClient;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.util.Map;

/**
 * Cliente de token-vault. Solo viaja por net-cde (ADR 0009), con mTLS e identidad svc/acquirer-gateway (ADR 0018).
 * Ningun mensaje de error incluye el PAN.
 */
public class HttpTokenVaultClient implements TokenizationClient {

    private final RestClient http;

    public HttpTokenVaultClient(RestClient http) {
        this.http = http;
    }

    record TokenResponse(String token) {
    }

    @Override
    public PanToken tokenize(Pan pan) throws TokenizationUnavailableException {
        try {
            TokenResponse r = http.post().uri("/v1/tokens")
                    .body(Map.of("pan", pan.reveal()))
                    .retrieve()
                    .body(TokenResponse.class);
            if (r == null || r.token() == null) {
                throw new TokenizationUnavailableException("respuesta vacia de token-vault");
            }
            return new PanToken(r.token());
        } catch (RestClientException e) {
            throw new TokenizationUnavailableException("token-vault no disponible: " + e.getClass().getSimpleName());
        }
    }
}
