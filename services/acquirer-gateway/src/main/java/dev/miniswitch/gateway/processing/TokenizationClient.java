package dev.miniswitch.gateway.processing;

import dev.miniswitch.common.pan.Pan;
import dev.miniswitch.common.pan.PanToken;

/** Puerto hacia token-vault (dentro del CDE). Tokenizar es idempotente: el mismo PAN da el mismo token. */
public interface TokenizationClient {

    PanToken tokenize(Pan pan) throws TokenizationUnavailableException;

    final class TokenizationUnavailableException extends Exception {
        public TokenizationUnavailableException(String message) {
            super(message);
        }
    }
}
