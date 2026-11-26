package dev.miniswitch.qr.domain;

import dev.miniswitch.qr.domain.QrStateMachine.Event;
import dev.miniswitch.qr.domain.QrStateMachine.State;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/** Store en memoria con CAS atomico (synchronized). Sirve de referencia para JdbcQrStore. */
final class InMemoryQrStore implements QrStore, TransactionRunner {

    record Command(UUID id, UUID sessionId, IssuerCommand.Type type, int attempts, Instant next, boolean done,
                   String code) {
    }

    record Transition(UUID sessionId, State from, State to, Event event) {
    }

    private final Map<String, String> wallets = new HashMap<>();
    private final Map<UUID, QrSession> sessions = new LinkedHashMap<>();
    private final Map<String, Command> commands = new LinkedHashMap<>();
    private final List<Transition> history = new ArrayList<>();
    private int stan;

    void addWallet(String walletId, String panToken) {
        wallets.put(walletId, panToken);
    }

    synchronized List<Command> commands() {
        return List.copyOf(commands.values());
    }

    synchronized List<Transition> history() {
        return List.copyOf(history);
    }

    @Override
    public synchronized <T> T inTransaction(Supplier<T> work) {
        return work.get();
    }

    @Override
    public synchronized Optional<String> walletCard(String walletId) {
        return Optional.ofNullable(wallets.get(walletId));
    }

    @Override
    public synchronized void create(QrSession session) {
        sessions.put(session.id(), session);
    }

    @Override
    public synchronized Optional<QrSession> find(UUID id) {
        return Optional.ofNullable(sessions.get(id));
    }

    @Override
    public synchronized String nextStan() {
        stan = stan >= 999_999 ? 1 : stan + 1;
        return String.format("%06d", stan);
    }

    @Override
    public synchronized boolean transition(QrSession updated, State from, Event event, Instant now,
                                           Instant notExpiredAt) {
        QrSession current = sessions.get(updated.id());
        if (current == null || current.state() != from) {
            return false;
        }
        if (notExpiredAt != null && current.expiredAt(notExpiredAt)) {
            return false;
        }
        if (current.state().isFinal()) {
            throw new IllegalStateException("un estado final no cambia"); // lo mismo hace el trigger en Postgres
        }
        sessions.put(updated.id(), updated);
        history.add(new Transition(updated.id(), from, updated.state(), event));
        return true;
    }

    @Override
    public synchronized void enqueue(UUID sessionId, IssuerCommand.Type type, Instant now) {
        commands.putIfAbsent(sessionId + "/" + type, new Command(UUID.randomUUID(), sessionId, type, 0, now, false,
                null));
    }

    @Override
    public synchronized List<IssuerCommand> leaseDue(Instant now, Instant leaseUntil, int max) {
        List<IssuerCommand> out = new ArrayList<>();
        for (var e : commands.entrySet()) {
            Command c = e.getValue();
            if (!c.done() && !c.next().isAfter(now) && out.size() < max) {
                e.setValue(new Command(c.id(), c.sessionId(), c.type(), c.attempts() + 1, leaseUntil, false, null));
                out.add(new IssuerCommand(c.id(), c.sessionId(), c.type(), c.attempts() + 1));
            }
        }
        return out;
    }

    @Override
    public synchronized void markDone(UUID commandId, String responseCode, Instant now) {
        commands.replaceAll((k, c) -> c.id().equals(commandId)
                ? new Command(c.id(), c.sessionId(), c.type(), c.attempts(), c.next(), true, responseCode) : c);
    }

    @Override
    public synchronized void reschedule(UUID commandId, Instant nextAttempt) {
        commands.replaceAll((k, c) -> c.id().equals(commandId)
                ? new Command(c.id(), c.sessionId(), c.type(), c.attempts(), nextAttempt, false, null) : c);
    }

    @Override
    public synchronized List<QrSession> expirable(Instant now, Instant scannedCutoff, int max) {
        return sessions.values().stream()
                .filter(s -> (s.state() == State.CREATED && s.expiredAt(now))
                        || (s.state() == State.SCANNED && s.expiredAt(scannedCutoff)))
                .limit(max).toList();
    }

    @Override
    public synchronized List<QrSession> withPendingReversal(int max) {
        return commands.values().stream()
                .filter(c -> !c.done() && c.type() == IssuerCommand.Type.REVERSE)
                .map(c -> sessions.get(c.sessionId())).limit(max).toList();
    }

    @Override
    public synchronized List<QrSession> inState(State state, int max) {
        return sessions.values().stream().filter(s -> s.state() == state).limit(max).toList();
    }
}
