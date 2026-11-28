package dev.miniswitch.common.auth;

import java.util.Objects;

/**
 * Clave natural de idempotencia (ADR 0006): {@code (terminal_id, stan, fecha_local, mti_base)}.
 * El RRN se guarda aparte para trazabilidad y conciliacion.
 */
public record IdempotencyKey(String terminalId, String stan, String localDate, String mtiBase) {

    public IdempotencyKey {
        Objects.requireNonNull(terminalId, "terminalId");
        Objects.requireNonNull(stan, "stan");
        Objects.requireNonNull(localDate, "localDate");
        Objects.requireNonNull(mtiBase, "mtiBase");
        // Campo 41 (ans 8): ASCII imprimible. Un byte de control (p. ej. NUL) no llega al ledger ni a la cadena de hash.
        if (terminalId.isBlank() || !terminalId.matches("[\\x20-\\x7E]{1,8}")) {
            throw new IllegalArgumentException("terminal invalida");
        }
        if (!stan.matches("\\d{6}")) {
            throw new IllegalArgumentException("STAN invalido");
        }
        if (!localDate.matches("\\d{4}")) {
            throw new IllegalArgumentException("fecha local invalida (MMDD)");
        }
        if (!mtiBase.matches("0\\d\\d0")) {
            throw new IllegalArgumentException("MTI base invalido");
        }
    }

    @Override
    public String toString() {
        return terminalId + "/" + stan + "/" + localDate + "/" + mtiBase;
    }
}
