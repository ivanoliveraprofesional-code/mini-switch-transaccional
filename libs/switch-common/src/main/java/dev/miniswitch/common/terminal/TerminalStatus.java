package dev.miniswitch.common.terminal;

import java.util.Optional;

/**
 * Estado de una terminal frente a un compromiso (spec {@code docs/specs/terminal-comprometida.md}, ADR 0030).
 * 1:1 con {@code Switch.Terminal.step} ({@code formal/Switch/Terminal.lean}, teorema 9): cambiar una transicion rompe
 * {@code TerminalLeanModelProperties} a proposito.
 *
 * <pre>
 *   ACTIVE ──QUARANTINE──▶ QUARANTINED ──RELEASE──▶ ACTIVE
 *   ACTIVE | QUARANTINED ──REVOKE──▶ REVOKED   (absorbente)
 * </pre>
 */
public enum TerminalStatus {
    ACTIVE, QUARANTINED, REVOKED;

    public enum Event { QUARANTINE, RELEASE, REVOKE }

    /** El estado siguiente, o vacio si el evento no se permite en este estado (y entonces no cambia nada). */
    public Optional<TerminalStatus> next(Event e) {
        return Optional.ofNullable(switch (this) {
            case ACTIVE -> switch (e) {
                case QUARANTINE -> QUARANTINED;
                case REVOKE -> REVOKED;
                case RELEASE -> null;
            };
            case QUARANTINED -> switch (e) {
                case QUARANTINE -> QUARANTINED;
                case RELEASE -> ACTIVE;
                case REVOKE -> REVOKED;
            };
            case REVOKED -> null;
        });
    }

    /** Solo una terminal ACTIVE puede mover dinero ({@code Switch.Terminal.admits}). */
    public boolean admits() {
        return this == ACTIVE;
    }
}
