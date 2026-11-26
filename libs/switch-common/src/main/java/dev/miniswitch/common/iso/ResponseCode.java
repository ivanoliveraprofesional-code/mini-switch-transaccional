package dev.miniswitch.common.iso;

import java.util.Arrays;

/**
 * Codigos de respuesta (campo 39) usados por el proyecto. Subconjunto de los valores
 * publicos de ISO 8583:1987.
 */
public enum ResponseCode {
    APPROVED("00"),
    INVALID_TRANSACTION("12"),
    INVALID_AMOUNT("13"),
    INVALID_CARD("14"),
    /** No se encuentra el registro original (clearing: no hay hold activo que capturar). */
    UNABLE_TO_LOCATE("25"),
    FORMAT_ERROR("30"),
    INSUFFICIENT_FUNDS("51"),
    INCORRECT_PIN("55"),
    PIN_TRIES_EXCEEDED("75"),
    TRANSACTION_NOT_PERMITTED("57"),
    EXCEEDS_WITHDRAWAL_LIMIT("61"),
    SECURITY_VIOLATION("63"),
    ISSUER_UNAVAILABLE("91"),
    UNABLE_TO_ROUTE("92"),
    DUPLICATE_TRANSMISSION("94"),
    SYSTEM_MALFUNCTION("96");

    private final String code;

    ResponseCode(String code) {
        this.code = code;
    }

    public String code() {
        return code;
    }

    public boolean isApproved() {
        return this == APPROVED;
    }

    public static ResponseCode fromCode(String code) {
        return Arrays.stream(values())
                .filter(r -> r.code.equals(code))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("codigo de respuesta desconocido: " + code));
    }
}
