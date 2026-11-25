package dev.miniswitch.issuer.domain;

import java.util.Optional;

/**
 * Tarjeta (por token) y su cuenta, leidas con la cuenta bloqueada para la transaccion en curso.
 * {@code pin} vacio = tarjeta sin PIN configurado (no se verifica).
 */
public record CardAccount(String panToken, boolean cardActive, String accountId, boolean accountActive,
                          String currency, long dailyLimit, long overdraftLimit, Optional<PinReference> pin) {

    public CardAccount(String panToken, boolean cardActive, String accountId, boolean accountActive,
                       String currency, long dailyLimit, long overdraftLimit) {
        this(panToken, cardActive, accountId, accountActive, currency, dailyLimit, overdraftLimit, Optional.empty());
    }
}
