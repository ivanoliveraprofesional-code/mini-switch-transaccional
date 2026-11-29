package dev.miniswitch.issuer.domain;

import dev.miniswitch.common.auth.AuthorizationResponse;
import dev.miniswitch.common.auth.IdempotencyKey;
import dev.miniswitch.issuer.ledger.HashChain;
import dev.miniswitch.issuer.ledger.Journal;
import dev.miniswitch.issuer.ledger.PostedJournal;
import dev.miniswitch.issuer.ledger.Posting;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Implementacion en memoria del puerto, mono-hilo, con rollback por snapshot. Solo para tests del
 * dominio y para los tests basados en modelo; la semantica concurrente se prueba contra Postgres.
 * Como en el modelo Lean, un hold liberado del todo sale de la lista de holds activos.
 */
public class InMemoryIssuerStore implements IssuerStore, TransactionRunner {

    record Processed(String fingerprint, AuthorizationResponse response, UUID holdId) {
    }

    private Map<String, CardAccount> cards = new LinkedHashMap<>();
    private List<PostedJournal> journals = new ArrayList<>();
    private List<Hold> holds = new ArrayList<>();
    private List<Hold> released = new ArrayList<>();
    private List<Hold> captured = new ArrayList<>();
    private Map<IdempotencyKey, Processed> processed = new HashMap<>();
    private Map<IdempotencyKey, String> pendingFingerprints = new HashMap<>();
    private List<OutboxEvent> outbox = new ArrayList<>();

    public void addCard(String token, String accountId, long dailyLimit) {
        cards.put(token, new CardAccount(token, true, accountId, true, "032", dailyLimit, 0));
    }

    /** Tarjeta con PIN (PVV de referencia; los intentos empiezan en 0). */
    public void addCardWithPin(String token, String accountId, long dailyLimit, String pvv) {
        cards.put(token, new CardAccount(token, true, accountId, true, "032", dailyLimit, 0,
                Optional.of(new PinReference(pvv, 1, 0))));
    }

    public void putCard(CardAccount ca) {
        cards.put(ca.panToken(), ca);
    }

    public int pinTries(String token) {
        return cards.get(token).pin().map(PinReference::failedTries).orElse(0);
    }

    @Override
    public <T> T inTransaction(Supplier<T> work) {
        var snapshot = new Object[] {new LinkedHashMap<>(cards), new ArrayList<>(journals), new ArrayList<>(holds),
            new HashMap<>(processed), new HashMap<>(pendingFingerprints), new ArrayList<>(outbox),
            new ArrayList<>(released)};
        try {
            return work.get();
        } catch (RuntimeException e) {
            rollback(snapshot);
            throw e;
        }
    }

    @SuppressWarnings("unchecked")
    private void rollback(Object[] s) {
        cards = (Map<String, CardAccount>) s[0];
        journals = (List<PostedJournal>) s[1];
        holds = (List<Hold>) s[2];
        processed = (Map<IdempotencyKey, Processed>) s[3];
        pendingFingerprints = (Map<IdempotencyKey, String>) s[4];
        outbox = (List<OutboxEvent>) s[5];
        released = (List<Hold>) s[6];
    }

    @Override
    public ClaimResult claim(IdempotencyKey key, String fingerprint, String rrn) {
        Processed p = processed.get(key);
        if (p != null) {
            return new AlreadyProcessed(p.fingerprint(), p.response());
        }
        pendingFingerprints.put(key, fingerprint);
        return new Claimed();
    }

    @Override
    public void complete(IdempotencyKey key, AuthorizationResponse response, UUID holdId) {
        String fp = pendingFingerprints.remove(key);
        if (fp == null) {
            throw new IllegalStateException("clave no reservada");
        }
        processed.put(key, new Processed(fp, response, holdId));
    }

    @Override
    public OriginalLookup insertOriginalOrFind(IdempotencyKey originalKey, String fingerprint, String rrn,
                                               AuthorizationResponse response) {
        Processed p = processed.get(originalKey);
        if (p == null) {
            processed.put(originalKey, new Processed(fingerprint, response, null));
            return new Inserted();
        }
        return new OriginalFound(p.fingerprint(), p.response().responseCode(), Optional.ofNullable(p.holdId()));
    }

    @Override
    public void linkHold(IdempotencyKey key, UUID holdId) {
        Processed p = processed.get(key);
        if (p == null || p.holdId() != null) {
            throw new IllegalStateException("no se pudo vincular el hold a " + key);
        }
        processed.put(key, new Processed(p.fingerprint(), p.response(), holdId));
    }

    @Override
    public Optional<Hold> lockActiveHold(UUID holdId) {
        return holds.stream().filter(h -> h.holdId().equals(holdId)).findFirst();
    }

    @Override
    public Optional<String> holdStatus(UUID holdId) {
        if (holds.stream().anyMatch(h -> h.holdId().equals(holdId))) {
            return Optional.of("ACTIVE");
        }
        if (captured.stream().anyMatch(h -> h.holdId().equals(holdId))) {
            return Optional.of("CAPTURED");
        }
        return released.stream().anyMatch(h -> h.holdId().equals(holdId)) ? Optional.of("RELEASED") : Optional.empty();
    }

    @Override
    public Optional<UUID> holdIdOf(IdempotencyKey originalKey) {
        Processed p = processed.get(originalKey);
        return p == null ? Optional.empty() : Optional.ofNullable(p.holdId());
    }

    @Override
    public List<Hold> activeHoldsUpTo(LocalDate businessDate, int max) {
        return holds.stream().filter(h -> !h.businessDate().isAfter(businessDate)).limit(max).toList();
    }

    @Override
    public long forcedExposure(String accountId) {
        return holds.stream().filter(h -> h.accountId().equals(accountId) && h.standIn()).mapToLong(Hold::amount).sum();
    }

    @Override
    public void markHoldCaptured(UUID holdId, UUID captureJournalId) {
        Hold h = lockActiveHold(holdId).orElseThrow(() -> new IllegalStateException("hold no activo"));
        holds.remove(h);
        captured.add(h);
    }

    @Override
    public long purgeProcessed(int retentionDays) {
        return 0;
    }

    public List<Hold> captured() {
        return List.copyOf(captured);
    }

    @Override
    public void markHoldReleased(UUID holdId) {
        Hold h = lockActiveHold(holdId).orElseThrow(() -> new IllegalStateException("hold no activo"));
        holds.remove(h);
        released.add(h);
    }

    @Override
    public void reduceHold(UUID holdId, long newAmount) {
        Hold h = lockActiveHold(holdId).orElseThrow(() -> new IllegalStateException("hold no activo"));
        if (newAmount <= 0 || newAmount >= h.amount()) {
            throw new IllegalStateException("no se pudo reducir el hold");
        }
        holds.set(holds.indexOf(h), new Hold(h.holdId(), h.accountId(), newAmount, h.businessDate(), h.rrn(),
                h.terminalId(), h.stan(), h.journalId(), h.createdAt(), h.standIn()));
    }

    @Override
    public void recordPinResult(String panToken, boolean success) {
        CardAccount ca = cards.get(panToken);
        if (ca == null || ca.pin().isEmpty()) {
            return;
        }
        PinReference p = ca.pin().get();
        cards.put(panToken, new CardAccount(ca.panToken(), ca.cardActive(), ca.accountId(), ca.accountActive(),
                ca.currency(), ca.dailyLimit(), ca.overdraftLimit(),
                Optional.of(new PinReference(p.pvv(), p.pvki(), success ? 0 : p.failedTries() + 1))));
    }

    @Override
    public Optional<PinReference> pinReference(String panToken) {
        CardAccount ca = cards.get(panToken);
        return ca == null ? Optional.empty() : ca.pin();
    }

    @Override
    public Optional<CardAccount> lockCardAccount(String panToken) {
        return Optional.ofNullable(cards.get(panToken));
    }

    @Override
    public long availableBalance(String accountId) {
        return balanceOf(accountId);
    }

    public long balanceOf(String accountId) {
        long sum = 0;
        for (PostedJournal pj : journals) {
            for (Posting p : pj.journal().postings()) {
                if (p.accountId().equals(accountId)) {
                    sum += p.amount();
                }
            }
        }
        return sum;
    }

    /** Holds activos (los liberados no cuentan), igual que {@code heldFor} en Lean. */
    public long heldFor(String accountId) {
        return holds.stream().filter(h -> h.accountId().equals(accountId)).mapToLong(Hold::amount).sum();
    }

    public long totalSum() {
        return journals.stream().flatMap(j -> j.journal().postings().stream()).mapToLong(Posting::amount).sum();
    }

    @Override
    public long usedToday(String accountId, LocalDate businessDate) {
        return java.util.stream.Stream.concat(holds.stream(), captured.stream())
                .filter(h -> h.accountId().equals(accountId) && h.businessDate().equals(businessDate))
                .mapToLong(Hold::amount).sum();
    }

    @Override
    public PostedJournal append(Journal journal) {
        // Igual que JdbcIssuerStore (ADR 0033): cadena v2 por cuenta, seq global creciente.
        int chain = HashChain.chainOf(journal);
        PostedJournal last = journals.stream().filter(p -> p.v2() && p.chain() == chain)
                .reduce((a, b) -> b).orElse(null);
        long globalSeq = journals.isEmpty() ? 1 : journals.get(journals.size() - 1).seq() + 1;
        PostedJournal posted = HashChain.linkV2(last == null ? HashChain.GENESIS : last.entryHash(), chain,
                last == null ? 0 : last.chainSeq(), globalSeq, journal);
        journals.add(posted);
        return posted;
    }

    @Override
    public void createHold(Hold hold) {
        holds.add(hold);
    }

    @Override
    public void enqueue(OutboxEvent event) {
        outbox.add(event);
    }

    public List<PostedJournal> journals() {
        return List.copyOf(journals);
    }

    public List<Hold> holds() {
        return List.copyOf(holds);
    }

    public List<Hold> released() {
        return List.copyOf(released);
    }

    public List<OutboxEvent> outbox() {
        return List.copyOf(outbox);
    }
}
