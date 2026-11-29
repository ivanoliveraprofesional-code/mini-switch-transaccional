package dev.miniswitch.qr.domain;

import java.util.Optional;

/**
 * Maquina de estados de sesiones QR (spec M3). Es 1:1 con {@code Switch.Qr.step} en {@code formal/Switch/Qr.lean}:
 * cambiar una transicion rompe {@code QrLeanModelProperties} a proposito. Un evento no permitido devuelve vacio y no
 * cambia nada.
 */
public final class QrStateMachine {

    public enum Kind { WITHDRAWAL, DEPOSIT }

    public enum State {
        CREATED, SCANNED, AUTHORIZED, DISPENSED, DECLINED, EXPIRED, REVERSED,
        PENDING_VERIFICATION, CREDITED, REJECTED;

        public boolean isFinal() {
            return switch (this) {
                case DISPENSED, DECLINED, EXPIRED, REVERSED, CREDITED, REJECTED -> true;
                case CREATED, SCANNED, AUTHORIZED, PENDING_VERIFICATION -> false;
            };
        }
    }

    /** PARTIALLY_DISPENSED: la terminal entrego menos de lo autorizado; cierra en DISPENSED y se reversa la diferencia. */
    public enum Event {
        SCAN, APPROVE, DECLINE, UNKNOWN, DISPENSED, NOT_DISPENSED, PARTIALLY_DISPENSED, COUNT, VERIFY, REJECT, EXPIRE
    }

    private QrStateMachine() {
    }

    public static Optional<State> next(Kind kind, State from, Event event) {
        State to = switch (from) {
            case CREATED -> switch (event) {
                case SCAN -> State.SCANNED;
                case EXPIRE -> State.EXPIRED;
                default -> null;
            };
            case SCANNED -> switch (event) {
                case EXPIRE -> State.EXPIRED;
                case APPROVE -> kind == Kind.WITHDRAWAL ? State.AUTHORIZED : null;
                case DECLINE -> kind == Kind.WITHDRAWAL ? State.DECLINED : null;
                case UNKNOWN -> kind == Kind.WITHDRAWAL ? State.REVERSED : null;
                case COUNT -> kind == Kind.DEPOSIT ? State.PENDING_VERIFICATION : null;
                default -> null;
            };
            case AUTHORIZED -> switch (event) {
                case DISPENSED -> kind == Kind.WITHDRAWAL ? State.DISPENSED : null;
                case NOT_DISPENSED -> kind == Kind.WITHDRAWAL ? State.REVERSED : null;
                case PARTIALLY_DISPENSED -> kind == Kind.WITHDRAWAL ? State.DISPENSED : null;
                default -> null;
            };
            case PENDING_VERIFICATION -> switch (event) {
                case VERIFY -> kind == Kind.DEPOSIT ? State.CREDITED : null;
                case REJECT -> kind == Kind.DEPOSIT ? State.REJECTED : null;
                default -> null;
            };
            case DISPENSED, DECLINED, EXPIRED, REVERSED, CREDITED, REJECTED -> null;
        };
        return Optional.ofNullable(to);
    }
}
