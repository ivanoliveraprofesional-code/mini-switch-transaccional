package dev.miniswitch.issuer.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/** Retencion activa sobre una cuenta, respaldada por un journal HOLD. */
public record Hold(UUID holdId, String accountId, long amount, LocalDate businessDate, String rrn,
                   String terminalId, String stan, UUID journalId, Instant createdAt) {
}
