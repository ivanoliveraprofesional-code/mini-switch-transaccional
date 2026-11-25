package dev.miniswitch.common.pan;

import java.util.Objects;

/**
 * PAN en claro. Solo existe dentro del CDE (acquirer-gateway, token-vault, hsm-mock).
 *
 * <p>Deliberadamente NO es un record: {@link #toString()} siempre enmascara, y el valor en claro
 * solo se obtiene con {@link #reveal()}, lo que hace cada uso auditable con un grep.
 */
public final class Pan {

    private final String digits;

    private Pan(String digits) {
        this.digits = digits;
    }

    public static Pan of(String digits) {
        Objects.requireNonNull(digits, "pan");
        if (digits.length() < PanMasker.MIN_PAN || digits.length() > PanMasker.MAX_PAN
                || !digits.chars().allMatch(c -> c >= '0' && c <= '9')) {
            throw new IllegalArgumentException("PAN con formato invalido");
        }
        if (!Luhn.isValid(digits)) {
            throw new IllegalArgumentException("PAN con digito verificador invalido");
        }
        return new Pan(digits);
    }

    /** Valor en claro. Usar solo dentro del CDE. */
    public String reveal() {
        return digits;
    }

    public String bin() {
        return digits.substring(0, 6);
    }

    public String last4() {
        return digits.substring(digits.length() - 4);
    }

    public int length() {
        return digits.length();
    }

    @Override
    public String toString() {
        return bin() + "*".repeat(digits.length() - 10) + last4();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Pan p && p.digits.equals(digits);
    }

    @Override
    public int hashCode() {
        return digits.hashCode();
    }
}
