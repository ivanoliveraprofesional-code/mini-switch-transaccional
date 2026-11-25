package dev.miniswitch.common.money;

import java.util.Objects;

/**
 * Importe en unidades menores (centavos) y moneda ISO 4217 numerica (ej. "032" ARS, "840" USD).
 * Nunca se usa punto flotante para dinero.
 */
public record Money(long minorUnits, String currency) {

    public Money {
        Objects.requireNonNull(currency, "currency");
        if (!currency.matches("\\d{3}")) {
            throw new IllegalArgumentException("moneda ISO 4217 numerica invalida: " + currency);
        }
        if (minorUnits < 0) {
            throw new IllegalArgumentException("importe negativo");
        }
    }

    public static Money of(long minorUnits, String currency) {
        return new Money(minorUnits, currency);
    }

    public boolean isPositive() {
        return minorUnits > 0;
    }
}
