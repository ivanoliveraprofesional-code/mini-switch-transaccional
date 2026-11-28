package dev.miniswitch.terminal;

import dev.miniswitch.common.terminal.TerminalStatus;

import java.time.Instant;
import java.util.List;

/**
 * Estado de una terminal publicado en {@code terminal.status} (ADR 0030). Es una foto, no un delta: el topic es
 * compactado y la ultima foto por terminal es su estado actual.
 *
 * @param reasons reglas del detector que dispararon (D1..D6) u {@code OPS}; vacio en un release
 * @param source  quien lo publico: {@code acquirer-gateway}, {@code clearing-recon} u {@code ops}
 */
public record TerminalStatusEvent(String terminalId, TerminalStatus status, List<String> reasons, Instant at,
                                  String source) {

    public TerminalStatusEvent {
        if (terminalId == null || terminalId.isBlank() || status == null || at == null || source == null) {
            throw new IllegalArgumentException("evento de estado de terminal incompleto");
        }
        reasons = reasons == null ? List.of() : List.copyOf(reasons);
    }
}
