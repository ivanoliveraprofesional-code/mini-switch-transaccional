package dev.miniswitch.recon.domain;

import dev.miniswitch.recon.domain.Model.ReconException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** D6 (spec terminal comprometida, T10): dos diferencias de dinero de la misma terminal en el dia. */
class TerminalMoneyRuleTest {

    static ReconException ex(String kind, String terminal) {
        return new ReconException(kind, "causa", terminal, "000001", "rrn", 1_000L, null);
    }

    @Test
    void t10_dosDiferenciasDeDineroDeLaMismaTerminalLaHacenSospechosa() {
        assertThat(TerminalMoneyRule.suspects(List.of(ex("DEBITO_SIN_DISPENSADO", "ATM00001"),
                ex("DISPENSADO_SIN_DEBITO", "ATM00001"), ex("DEBITO_SIN_DISPENSADO", "ATM00002"))))
                .containsExactly("ATM00001");
    }

    @Test
    void unaSolaDiferenciaOExcepcionesQueNoSonDeDineroNoDisparan() {
        assertThat(TerminalMoneyRule.suspects(List.of(ex("DEBITO_SIN_DISPENSADO", "ATM00001")))).isEmpty();
        assertThat(TerminalMoneyRule.suspects(List.of(ex("TERMINAL_SIN_REPORTE", "ATM00001"),
                ex("TERMINAL_SIN_REPORTE", "ATM00001"), ex("LEDGER_INVALIDO", null), ex("LEDGER_INVALIDO", null))))
                .isEmpty();
        assertThat(TerminalMoneyRule.suspects(List.of())).isEmpty();
    }

    @Test
    void elResultadoEsDeterministaYOrdenado() {
        assertThat(TerminalMoneyRule.suspects(List.of(ex("DEBITO_SIN_DISPENSADO", "ATM00009"),
                ex("DEBITO_SIN_DISPENSADO", "ATM00009"), ex("DISPENSADO_SIN_DEBITO", "ATM00003"),
                ex("DISPENSADO_SIN_DEBITO", "ATM00003")))).containsExactly("ATM00003", "ATM00009");
    }
}
