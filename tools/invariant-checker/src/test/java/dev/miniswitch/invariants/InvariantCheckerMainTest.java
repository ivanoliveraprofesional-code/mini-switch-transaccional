package dev.miniswitch.invariants;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

class InvariantCheckerMainTest {

    final ObjectMapper json = new ObjectMapper();

    @Test
    void laConciliacionSanaNoTieneViolacionesAunqueHayaTerminalesSinReporte() {
        var day = json.readTree("""
                {"run": {"chainValid": true}, "exceptions": [{"kind": "TERMINAL_SIN_REPORTE"}]}""");
        assertThat(InvariantCheckerMain.reconciliation(day)).isEmpty();
    }

    @Test
    void cadenaInvalidaODiferenciaDeDineroOSinCorridaSonI6() {
        assertThat(InvariantCheckerMain.reconciliation(json.readTree("""
                {"run": {"chainValid": false}, "exceptions": [{"kind": "DEBITO_SIN_DISPENSADO"}]}""")))
                .extracting(InvariantChecker.Violation::invariant).containsExactly("I6", "I6");
        assertThat(InvariantCheckerMain.reconciliation(json.readTree("{}")))
                .extracting(InvariantChecker.Violation::detail).containsExactly("no hubo corrida de conciliacion");
    }
}
