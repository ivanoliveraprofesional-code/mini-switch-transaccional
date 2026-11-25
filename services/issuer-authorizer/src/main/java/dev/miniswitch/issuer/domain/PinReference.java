package dev.miniswitch.issuer.domain;

/**
 * Referencia de PIN de una tarjeta (propuesta A): PVV + indice de PVK, y los intentos fallidos consecutivos.
 * El PIN nunca esta en el emisor.
 */
public record PinReference(String pvv, int pvki, int failedTries) {

    /** Intentos fallidos consecutivos con los que la tarjeta queda bloqueada para PIN (75). */
    public static final int MAX_TRIES = 3;

    public boolean blocked() {
        return failedTries >= MAX_TRIES;
    }
}
