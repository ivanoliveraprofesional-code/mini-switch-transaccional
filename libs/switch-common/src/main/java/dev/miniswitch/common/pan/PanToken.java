package dev.miniswitch.common.pan;

import java.util.Objects;

/**
 * Token de PAN emitido por token-vault (ADR 0009).
 *
 * <p>Formato: mismo largo que el PAN, preserva BIN (6) y ultimos 4 para rutear y para mostrar,
 * y <b>nunca</b> pasa Luhn: asi un token no se confunde con un PAN y el filtro de logs no lo enmascara.
 */
public record PanToken(String value) {

    public PanToken {
        Objects.requireNonNull(value, "token");
        if (value.length() < PanMasker.MIN_PAN || value.length() > PanMasker.MAX_PAN
                || !value.chars().allMatch(c -> c >= '0' && c <= '9')) {
            throw new IllegalArgumentException("token con formato invalido");
        }
        if (Luhn.isValid(value)) {
            throw new IllegalArgumentException("un token no puede pasar Luhn");
        }
    }

    public String bin() {
        return value.substring(0, 6);
    }

    public String last4() {
        return value.substring(value.length() - 4);
    }
}
