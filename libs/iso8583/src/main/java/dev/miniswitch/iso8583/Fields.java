package dev.miniswitch.iso8583;

/** Numeros de campo ISO 8583:1987 usados por el perfil del proyecto. */
public final class Fields {

    public static final int PAN = 2;
    public static final int PROCESSING_CODE = 3;
    public static final int AMOUNT = 4;
    public static final int TRANSMISSION_DATE_TIME = 7;
    public static final int STAN = 11;
    public static final int LOCAL_TIME = 12;
    public static final int LOCAL_DATE = 13;
    public static final int RRN = 37;
    public static final int AUTH_ID = 38;
    public static final int RESPONSE_CODE = 39;
    public static final int TERMINAL_ID = 41;
    public static final int CARD_ACCEPTOR_ID = 42;
    public static final int ADDITIONAL_AMOUNTS = 54;
    public static final int CURRENCY = 49;
    public static final int PIN_BLOCK = 52;
    public static final int MAC = 64;
    public static final int NETWORK_MGMT_CODE = 70;
    public static final int ORIGINAL_DATA_ELEMENTS = 90;
    /** Importes de reemplazo (reverso parcial): los primeros 12 digitos son el importe efectivamente dispensado. */
    public static final int REPLACEMENT_AMOUNTS = 95;
    public static final int MAC_SECONDARY = 128;

    private Fields() {
    }
}
