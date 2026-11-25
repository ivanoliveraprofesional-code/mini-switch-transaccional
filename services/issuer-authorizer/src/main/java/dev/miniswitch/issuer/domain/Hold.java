package dev.miniswitch.issuer.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * Retencion activa sobre una cuenta, respaldada por un journal HOLD.
 * {@code standIn}: creada por un advice 0120 de STIP (la red ya entrego el dinero; no paso por limite ni fondos).
 */
public record Hold(UUID holdId, String accountId, long amount, LocalDate businessDate, String rrn,
                   String terminalId, String stan, UUID journalId, Instant createdAt, boolean standIn) {

    public Hold(UUID holdId, String accountId, long amount, LocalDate businessDate, String rrn,
                String terminalId, String stan, UUID journalId, Instant createdAt) {
        this(holdId, accountId, amount, businessDate, rrn, terminalId, stan, journalId, createdAt, false);
    }
}
