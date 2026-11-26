package dev.miniswitch.issuer.ledger;

/** Cuentas de sistema del ledger. Nunca tienen tarjetas asociadas. */
public final class SystemAccounts {

    /** Cuenta transitoria de retenciones (holds). */
    public static final String HOLDS = "SYS-HOLDS";
    /** Contrapartida de los fondeos. */
    public static final String FUNDING = "SYS-FUNDING";
    /** Liquidacion con la red (clearing, M5). */
    public static final String SETTLEMENT = "SYS-SETTLEMENT";
    /** Caja de las terminales: contrapartida de los depositos (M3), se concilia con los arqueos (M5). */
    public static final String ATM_CASH = "SYS-ATM-CASH";

    private SystemAccounts() {
    }

    public static boolean isSystem(String accountId) {
        return accountId.startsWith("SYS-");
    }
}
