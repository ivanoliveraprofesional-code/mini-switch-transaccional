package dev.miniswitch.issuer.ledger;

public enum JournalKind {
    /** Alta de fondos: cliente +x, SYS-FUNDING -x. */
    FUNDING,
    /** Retencion por autorizacion: cliente -x, SYS-HOLDS +x. */
    HOLD,
    /** Liberacion de retencion (reverso, M2): SYS-HOLDS -x, cliente +x. */
    HOLD_RELEASE,
    /** Captura en clearing (M5): SYS-HOLDS -x, SYS-SETTLEMENT +x. */
    CAPTURE,
    /** Credito de un deposito QR verificado (M3): cliente +x, SYS-ATM-CASH -x. */
    DEPOSIT
}
