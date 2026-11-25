package dev.miniswitch.issuer.domain;

/** Tarjeta (por token) y su cuenta, leidas con la cuenta bloqueada para la transaccion en curso. */
public record CardAccount(String panToken, boolean cardActive, String accountId, boolean accountActive,
                          String currency, long dailyLimit, long overdraftLimit) {
}
