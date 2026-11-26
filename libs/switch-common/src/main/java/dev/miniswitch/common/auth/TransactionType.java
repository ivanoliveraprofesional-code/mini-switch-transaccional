package dev.miniswitch.common.auth;

/**
 * Tipo de transaccion derivado de los dos primeros digitos del codigo de procesamiento (campo 3).
 */
public enum TransactionType {
    PURCHASE("00"),
    WITHDRAWAL("01"),
    BALANCE_INQUIRY("31"),
    /** Deposito (M3): solo como credito 0220 de un deposito QR verificado, nunca como 0200. */
    DEPOSIT("21");

    private final String code;

    TransactionType(String code) {
        this.code = code;
    }

    public String code() {
        return code;
    }

    public static TransactionType fromProcessingCode(String processingCode) {
        if (processingCode == null || !processingCode.matches("\\d{6}")) {
            throw new IllegalArgumentException("codigo de procesamiento invalido");
        }
        String prefix = processingCode.substring(0, 2);
        for (TransactionType t : values()) {
            if (t.code.equals(prefix)) {
                return t;
            }
        }
        throw new IllegalArgumentException("tipo de transaccion no soportado: " + prefix);
    }
}
