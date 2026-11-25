package dev.miniswitch.issuer.domain;

import dev.miniswitch.issuer.ledger.Journal;
import dev.miniswitch.issuer.ledger.PostedJournal;
import dev.miniswitch.issuer.ledger.SystemAccounts;

import java.time.Clock;
import java.time.LocalDate;

/**
 * Fondeo de cuentas (operacion administrativa: datos de prueba y tests). Journal balanceado contra
 * SYS-FUNDING, igual que {@code Switch.fund} en el modelo Lean.
 */
public final class FundingService {

    private final IssuerStore store;
    private final TransactionRunner tx;
    private final Clock clock;

    public FundingService(IssuerStore store, TransactionRunner tx, Clock clock) {
        this.store = store;
        this.tx = tx;
        this.clock = clock;
    }

    public PostedJournal fund(String accountId, long amount, String reference) {
        if (SystemAccounts.isSystem(accountId)) {
            throw new IllegalArgumentException("no se fondean cuentas de sistema");
        }
        if (amount <= 0) {
            throw new IllegalArgumentException("el fondeo debe ser positivo");
        }
        return tx.inTransaction(() -> store.append(
                Journal.funding(accountId, amount, reference, LocalDate.now(clock), clock.instant())));
    }
}
