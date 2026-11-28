package dev.miniswitch.gateway.terminal;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Spec terminal comprometida, T4 y T5. */
class TerminalRiskDetectorTest {

    /** Reloj que se adelanta a mano. */
    static final class MutableClock extends Clock {
        Instant now = Instant.parse("2026-11-27T12:00:00Z");

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    final MutableClock clock = new MutableClock();
    final TerminalRiskDetector d = new TerminalRiskDetector(clock);

    @Test
    void t4_dosConexionesDesdeIpDistintasEsUnCertificadoClonadoYSePoneEnCuarentenaEnElActo() {
        assertThat(d.onConnection("ATM00001", "10.0.0.5", Set.of())).isEmpty();
        assertThat(d.onConnection("ATM00001", "10.0.0.5", Set.of("10.0.0.5"))).as("reconexion desde la misma IP").isEmpty();
        Optional<TerminalRiskDetector.Verdict> v = d.onConnection("ATM00001", "10.9.9.9", Set.of("10.0.0.5"));
        assertThat(v).get().satisfies(x -> {
            assertThat(x.terminalId()).isEqualTo("ATM00001");
            assertThat(x.reasons()).containsExactly("D1");
        });
    }

    @Test
    void t4_unaTerminalQueOperaEnNombreDeOtraQuedaEnCuarentenaEnElActo() {
        assertThat(d.onIdentityMismatch("ATM00002")).get()
                .satisfies(x -> assertThat(x.reasons()).containsExactly("D2"))
                .extracting(TerminalRiskDetector.Verdict::terminalId).isEqualTo("ATM00002");
    }

    @Test
    void t5_losMacInvalidosSumanHastaElUmbralDentroDeLaVentana() {
        for (int i = 0; i < 4; i++) {
            assertThat(d.onMacFailure("ATM00001")).isEmpty();
        }
        assertThat(d.score("ATM00001")).isEqualTo(8);
        assertThat(d.score("ATM00002")).isZero();
        assertThat(d.onMacFailure("ATM00001")).get()
                .satisfies(x -> assertThat(x.reasons()).containsExactly("D3"));
        assertThat(d.score("ATM00001")).as("despues de disparar empieza de cero").isZero();
    }

    @Test
    void t5_laVentanaOlvidaLoViejo() {
        for (int i = 0; i < 4; i++) {
            d.onMacFailure("ATM00001");
        }
        clock.advance(TerminalRiskDetector.WINDOW.plusSeconds(1));
        assertThat(d.score("ATM00001")).isZero();
        assertThat(d.onMacFailure("ATM00001")).isEmpty();
    }

    @Test
    void t5_lasSenalesDistintasSeCombinanYElVeredictoDiceCuales() {
        d.onDuplicateCollision("ATM00001");
        d.onDuplicateCollision("ATM00001");
        assertThat(d.score("ATM00001")).isEqualTo(8);
        assertThat(d.onMacFailure("ATM00001")).get()
                .satisfies(x -> assertThat(x.reasons()).containsExactlyInAnyOrder("D4", "D3"));
    }

    @Test
    void t5_muchasTarjetasDistintasEnPocoTiempoEsUnCashOut() {
        for (int i = 0; i < TerminalRiskDetector.MAX_CARDS; i++) {
            assertThat(d.onCard("ATM00001", "tok-" + i)).isEmpty();
        }
        assertThat(d.score("ATM00001")).as("hasta el maximo no suma").isZero();
        // la misma tarjeta otra vez no es una tarjeta nueva
        assertThat(d.onCard("ATM00001", "tok-0")).isEmpty();
        Optional<TerminalRiskDetector.Verdict> v = Optional.empty();
        for (int i = 0; v.isEmpty() && i < 20; i++) {
            v = d.onCard("ATM00001", "extra-" + i);
        }
        assertThat(v).get().satisfies(x -> assertThat(x.reasons()).containsExactly("D5"));
    }

    @Test
    void t5_pocasTarjetasDistintasEnElDiaNoDisparan() {
        for (int i = 0; i < 40; i++) {
            assertThat(d.onCard("ATM00001", "tok-" + i)).isEmpty();
            clock.advance(Duration.ofMinutes(1)); // una por minuto: nunca mas de 10 en la ventana
        }
    }
}
