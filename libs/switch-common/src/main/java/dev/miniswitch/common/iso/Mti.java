package dev.miniswitch.common.iso;

import java.util.Objects;

/** Message Type Indicator ISO 8583:1987 (4 digitos). */
public record Mti(String value) {

    public static final Mti FINANCIAL_REQUEST = new Mti("0200");
    public static final Mti FINANCIAL_RESPONSE = new Mti("0210");
    public static final Mti REVERSAL_ADVICE = new Mti("0420");
    public static final Mti REVERSAL_ADVICE_RESPONSE = new Mti("0430");
    public static final Mti NETWORK_REQUEST = new Mti("0800");
    public static final Mti NETWORK_RESPONSE = new Mti("0810");

    public Mti {
        Objects.requireNonNull(value, "mti");
        if (!value.matches("0[1-8][0-9][0-5]")) {
            throw new IllegalArgumentException("MTI invalido: " + value);
        }
    }

    /**
     * MTI base para idempotencia: ignora el digito de origen/repeticion (0200 y 0201 son el mismo mensaje).
     */
    public String base() {
        return value.substring(0, 3) + "0";
    }

    /** MTI de respuesta: 0200 -> 0210, 0420/0421 -> 0430, 0800 -> 0810. */
    public Mti response() {
        int function = value.charAt(2) - '0';
        if (function % 2 != 0) {
            throw new IllegalStateException("el MTI ya es una respuesta: " + value);
        }
        return new Mti(value.substring(0, 2) + (function + 1) + "0");
    }

    public boolean isRequest() {
        return (value.charAt(2) - '0') % 2 == 0;
    }

    public boolean isRepeat() {
        return value.charAt(3) == '1';
    }

    @Override
    public String toString() {
        return value;
    }
}
