package dev.miniswitch.issuer.ledger;

import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Journal de doble entrada. Invariante verificada en el constructor (y de nuevo en Postgres con un
 * constraint trigger diferido): al menos dos asientos y suma exactamente cero.
 *
 * <p>{@code createdAt} se trunca a microsegundos para que la serializacion canonica sea identica
 * antes y despues de pasar por Postgres (timestamptz tiene precision de microsegundos).
 */
public record Journal(UUID journalId, JournalKind kind, String reference, LocalDate businessDate,
                      Instant createdAt, List<Posting> postings) {

    public Journal {
        Objects.requireNonNull(journalId, "journalId");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(businessDate, "businessDate");
        Objects.requireNonNull(createdAt, "createdAt");
        postings = List.copyOf(postings);
        createdAt = createdAt.truncatedTo(ChronoUnit.MICROS);
        if (postings.size() < 2) {
            throw new UnbalancedJournalException("un journal necesita al menos dos asientos");
        }
        long sum = 0;
        for (Posting p : postings) {
            sum = Math.addExact(sum, p.amount());
        }
        if (sum != 0) {
            throw new UnbalancedJournalException("journal desbalanceado: suma " + sum);
        }
    }

    public static Journal hold(String accountId, long amount, String reference, LocalDate businessDate, Instant now) {
        return new Journal(UUID.randomUUID(), JournalKind.HOLD, reference, businessDate, now,
                List.of(new Posting(accountId, -amount), new Posting(SystemAccounts.HOLDS, amount)));
    }

    /** Liberacion de un hold (reverso, M2): exactamente el journal inverso de {@link #hold}. */
    public static Journal holdRelease(String accountId, long amount, String reference, LocalDate businessDate,
                                      Instant now) {
        return new Journal(UUID.randomUUID(), JournalKind.HOLD_RELEASE, reference, businessDate, now,
                List.of(new Posting(SystemAccounts.HOLDS, -amount), new Posting(accountId, amount)));
    }

    public static Journal funding(String accountId, long amount, String reference, LocalDate businessDate, Instant now) {
        return new Journal(UUID.randomUUID(), JournalKind.FUNDING, reference, businessDate, now,
                List.of(new Posting(accountId, amount), new Posting(SystemAccounts.FUNDING, -amount)));
    }

    /** Captura en clearing (M5): la transitoria de holds paga a la liquidacion con la red. El cliente no cambia. */
    public static Journal capture(long amount, String reference, LocalDate businessDate, Instant now) {
        return new Journal(UUID.randomUUID(), JournalKind.CAPTURE, reference, businessDate, now,
                List.of(new Posting(SystemAccounts.HOLDS, -amount), new Posting(SystemAccounts.SETTLEMENT, amount)));
    }

    public static Journal deposit(String accountId, long amount, String reference, LocalDate businessDate, Instant now) {
        return new Journal(UUID.randomUUID(), JournalKind.DEPOSIT, reference, businessDate, now,
                List.of(new Posting(accountId, amount), new Posting(SystemAccounts.ATM_CASH, -amount)));
    }

    public static final class UnbalancedJournalException extends IllegalArgumentException {
        public UnbalancedJournalException(String message) {
            super(message);
        }
    }
}
