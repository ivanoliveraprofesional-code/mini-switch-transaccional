package dev.miniswitch.issuer.ledger;

import java.util.Objects;

/**
 * Asiento: importe con signo en unidades menores sobre una cuenta.
 * Convencion: positivo = aumenta el saldo de la cuenta (para clientes: fondos a su favor).
 */
public record Posting(String accountId, long amount) {

    public Posting {
        Objects.requireNonNull(accountId, "accountId");
        if (amount == 0) {
            throw new IllegalArgumentException("un asiento no puede ser cero");
        }
    }
}
