package dev.miniswitch.gateway.processing;

import dev.miniswitch.common.iso.ResponseCode;

/**
 * Lo que el procesador necesita saber y contar de cada terminal (ADR 0030): si puede operar y las senales del detector.
 * En produccion lo implementa {@code TerminalGuard}.
 */
public interface TerminalPolicy {

    /** Solo una terminal ACTIVE puede mover dinero (teorema 9b). */
    boolean admits(String terminalId);

    /** D2: el certificado de {@code certTerminalId} mando un mensaje con el campo 41 de otra terminal. */
    void identityMismatch(String certTerminalId);

    /** D3. */
    void macFailure(String terminalId);

    /** D4 (94) y D5 (tarjetas distintas): el resultado de una autorizacion de la terminal. */
    void authorized(String terminalId, String panToken, ResponseCode responseCode);

    /** Sin politica (tests y desarrollo): todas operan, nada se cuenta. */
    static TerminalPolicy allowAll() {
        return new TerminalPolicy() {
            @Override
            public boolean admits(String terminalId) {
                return true;
            }

            @Override
            public void identityMismatch(String certTerminalId) {
                // nada que contar
            }

            @Override
            public void macFailure(String terminalId) {
                // nada que contar
            }

            @Override
            public void authorized(String terminalId, String panToken, ResponseCode responseCode) {
                // nada que contar
            }
        };
    }
}
