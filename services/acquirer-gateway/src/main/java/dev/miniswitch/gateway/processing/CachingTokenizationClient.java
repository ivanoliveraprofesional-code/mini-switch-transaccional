package dev.miniswitch.gateway.processing;

import dev.miniswitch.common.pan.Pan;
import dev.miniswitch.common.pan.PanToken;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Tokenizacion con respaldo (ADR 0032): siempre va al vault; si responde, refresca la cache; si no responde, usa la
 * cache. Una tarjeta que no esta (o vencio) sigue sin poder operar: falla cerrada, el procesador responde 96.
 * Metrica {@code switch_gateway_token_cache_total{outcome}}.
 */
public final class CachingTokenizationClient implements TokenizationClient {

    private static final Logger log = LoggerFactory.getLogger(CachingTokenizationClient.class);

    private final TokenizationClient vault;
    private final TokenCache cache;
    private final MeterRegistry meters;

    public CachingTokenizationClient(TokenizationClient vault, TokenCache cache, MeterRegistry meters) {
        this.vault = vault;
        this.cache = cache;
        this.meters = meters;
    }

    @Override
    public PanToken tokenize(Pan pan) throws TokenizationUnavailableException {
        try {
            PanToken token = vault.tokenize(pan);
            cache.put(pan, token);
            return token;
        } catch (TokenizationUnavailableException e) {
            TokenCache.Lookup hit = cache.get(pan);
            count(hit.outcome());
            java.util.Optional<PanToken> cached = hit.token();
            if (cached.isPresent()) {
                log.warn("vault no disponible: token desde la cache (ADR 0032)");
                return cached.get();
            }
            throw e;
        }
    }

    /** El cliente real, para el warm-up. */
    public TokenizationClient delegate() {
        return vault;
    }

    private void count(TokenCache.Outcome outcome) {
        if (meters != null) {
            meters.counter("switch.gateway.token.cache", "outcome", outcome.name().toLowerCase()).increment();
        }
    }
}
