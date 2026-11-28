package dev.miniswitch.e2e;

import dev.miniswitch.invariants.InvariantChecker;
import dev.miniswitch.simulator.Terminal;
import eu.rekawek.toxiproxy.model.ToxicDirection;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.testcontainers.DockerClientFactory;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static dev.miniswitch.e2e.ChaosHarness.ARS;
import static dev.miniswitch.e2e.ChaosHarness.PAN;
import static dev.miniswitch.e2e.ChaosHarness.PAN_NUEVA;
import static dev.miniswitch.e2e.ChaosHarness.PAN_SIN_PIN;
import static dev.miniswitch.e2e.ChaosHarness.PIN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Escenarios de caos C1–C7 (spec M4, ADR 0031) sobre el switch entero con Toxiproxy. Cada uno usa su propia
 * terminal, sana las fallas al terminar y exige los invariantes: el ledger suma 0 con la cadena valida, sin doble
 * efecto (I1–I3) y los holds activos de la terminal son exactamente los de las operaciones que recibieron 00 (I4).
 * Etapa {@code caos} del pipeline; no corre en {@code verify} (ver pom de e2e-tests).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SwitchChaosIT {

    ChaosHarness h;

    @BeforeAll
    void start() throws Exception {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        h = new ChaosHarness();
    }

    @AfterEach
    void heal() throws IOException {
        if (h != null) {
            h.heal();
        }
    }

    @AfterAll
    void stop() {
        if (h != null) {
            h.close();
        }
    }

    /** Lo que vio la terminal: los RRN que recibieron 00. */
    static final class Visto {
        final Set<String> aprobados = new HashSet<>();
        final List<String> codigos = new ArrayList<>();

        Terminal.Result add(Terminal.Result r) {
            codigos.add(r.responseCode());
            if ("00".equals(r.responseCode())) {
                aprobados.add(r.rrn());
            }
            return r;
        }
    }

    private void assertInvariantes(String terminal, Visto visto) {
        List<InvariantChecker.Violation> v = h.invariants(List.of(), Duration.ofSeconds(1));
        InvariantChecker checker = new InvariantChecker(h.db);
        // I4 fuerte, cuando terminaron de drenar el SAF y los advices (hasta 90 s)
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(90)).pollInterval(Duration.ofSeconds(1))
                .until(() -> checker.activeHoldsMatch(terminal, visto.aprobados).isEmpty());
        v = new ArrayList<>(v);
        v.addAll(checker.activeHoldsMatch(terminal, visto.aprobados));
        assertThat(v).as("invariantes despues del escenario (codigos vistos %s)", visto.codigos).isEmpty();
    }

    /** C1: 10 s de latencia emisor → router. Con PIN: 91 y reverso; sin PIN y chico: STIP con advice. */
    @Test
    @Order(1)
    void c1_emisorLentoDisparaElReversoOElStipYNadaQuedaRetenidoDeMas() throws Exception {
        Visto visto = new Visto();
        h.issuerGrpc.toxics().latency("lento", ToxicDirection.DOWNSTREAM, 10_000);
        try (Terminal t = h.terminal("ATMCAOS1")) {
            assertThat(visto.add(t.withdraw(PAN, PIN, 5_000, ARS)).responseCode()).isEqualTo("91");
            assertThat(visto.add(t.purchaseWithoutPin(PAN_SIN_PIN, 10_000, ARS)).responseCode())
                    .as("STIP sin PIN dentro del limite").isEqualTo("00");
        }
        h.heal();
        assertInvariantes("ATMCAOS1", visto);
        assertThat(h.db.sql("SELECT count(*) FROM hold WHERE terminal_id = 'ATMCAOS1' AND stand_in")
                .query(Long.class).single()).as("el advice llego al emisor como hold forzado").isEqualTo(1);
    }

    /**
     * C2: la respuesta se pierde entre el gateway y la terminal (el emisor ya proceso). La terminal reintenta con el
     * mismo STAN y recibe la respuesta guardada: un solo hold (teorema 2).
     */
    @Test
    @Order(2)
    void c2_respuestaPerdidaLaTerminalReintentaYElEmisorNoDuplica() throws Exception {
        Visto visto = new Visto();
        java.time.Clock fijo = java.time.Clock.fixed(java.time.Instant.now(),
                java.time.ZoneId.of("America/Argentina/Buenos_Aires"));
        int stan = h.stans.getAndAdd(50);
        h.gatewayIso.toxics().limitData("corte", ToxicDirection.DOWNSTREAM, 0); // corta al primer byte de respuesta
        try (Terminal t = h.terminalViaProxy("ATMCAOS2", stan, fijo)) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> t.withdraw(PAN, PIN, 3_000, ARS))
                    .as("la terminal no recibe la respuesta").isInstanceOf(IOException.class);
        } catch (IOException cerrada) {
            // el close de una conexion ya cortada
        }
        h.heal();
        Terminal.Result r;
        try (Terminal t = h.terminalViaProxy("ATMCAOS2", stan, fijo)) {
            r = visto.add(t.withdraw(PAN, PIN, 3_000, ARS));
        }
        assertThat(r.responseCode()).as("la respuesta guardada").isEqualTo("00");
        assertThat(h.db.sql("SELECT count(*) FROM hold WHERE terminal_id = 'ATMCAOS2'").query(Long.class).single())
                .as("un solo efecto").isEqualTo(1);
        assertInvariantes("ATMCAOS2", visto);
    }

    /** C5: vault caido. Reciente y sin PIN: cache; nueva: 96; con PIN: 96 (el PIN no se puede verificar). */
    @Test
    @Order(3)
    void c5_vaultCaidoSoloOperaLoRecienteSinPinYNuncaSinVerificar() throws Exception {
        Visto visto = new Visto();
        try (Terminal t = h.terminal("ATMCAOS5")) {
            assertThat(visto.add(t.purchaseWithoutPin(PAN_SIN_PIN, 1_000, ARS)).responseCode()).isEqualTo("00");
            h.vaultHttp.disable();
            assertThat(visto.add(t.purchaseWithoutPin(PAN_SIN_PIN, 1_000, ARS)).responseCode())
                    .as("tokenizada recien: cache del gateway (ADR 0032)").isEqualTo("00");
            assertThat(visto.add(t.purchaseWithoutPin(PAN_NUEVA, 1_000, ARS)).responseCode())
                    .as("nunca vista: falla cerrada").isEqualTo("96");
            assertThat(visto.add(t.withdraw(PAN, PIN, 1_000, ARS)).responseCode())
                    .as("con PIN: el emisor no puede verificarlo").isEqualTo("96");
        }
        h.heal();
        assertInvariantes("ATMCAOS5", visto);
    }

    /** C6: Postgres del emisor lento y despues caido: 91 + reverso; al volver, sin doble efecto. */
    @Test
    @Order(4)
    void c6_baseDelEmisorLentaOCaidaNoDejaDineroRetenido() throws Exception {
        Visto visto = new Visto();
        try (Terminal t = h.terminal("ATMCAOS6")) {
            h.issuerPostgres.toxics().latency("pg-lento", ToxicDirection.DOWNSTREAM, 9_000);
            assertThat(visto.add(t.withdraw(PAN, PIN, 2_000, ARS)).responseCode()).isEqualTo("91");
            h.heal();
            h.issuerPostgres.disable();
            assertThat(visto.add(t.withdraw(PAN, PIN, 2_000, ARS)).responseCode()).isEqualTo("91");
        }
        h.heal();
        assertInvariantes("ATMCAOS6", visto);
    }

    /** C3: Kafka caido 30 s: sin efecto mientras tanto; el outbox y los reversos drenan sin perdida al volver. */
    @Test
    @Order(5)
    void c3_kafkaCaidoNoPierdeNadaYDrenaAlVolver() throws Exception {
        Visto visto = new Visto();
        try (Terminal t = h.terminal("ATMCAOS3")) {
            assertThat(visto.add(t.withdraw(PAN, PIN, 1_500, ARS)).responseCode()).isEqualTo("00");
            h.pauseKafka();
            try {
                Terminal.Result r = visto.add(t.withdraw(PAN, PIN, 1_500, ARS));
                assertThat(r.responseCode()).isIn("91", "96");
            } catch (IOException sinRespuesta) {
                visto.codigos.add("sin respuesta"); // la terminal corto antes: tampoco es aprobado
            } finally {
                h.unpauseKafka();
            }
        }
        assertInvariantes("ATMCAOS3", visto);
        assertThat(h.outboxInvariant(Duration.ofSeconds(90))).as("I5").isEmpty();
    }

    /** C7: el gateway se reinicia con un reverso en el SAF durable: se recupera y se entrega. */
    @Test
    @Order(6)
    void c7_unReinicioDelGatewayNoPierdeLosReversosDelSaf() throws Exception {
        Visto visto = new Visto();
        long reversosAntes = h.db.sql("SELECT count(*) FROM processed_message WHERE terminal_id = 'ATMCAOS7'"
                + " AND mti_base = '0420'").query(Long.class).single();
        h.pauseKafka();
        try (Terminal t = h.terminal("ATMCAOS7")) {
            try {
                visto.add(t.withdraw(PAN, PIN, 1_000, ARS));
            } catch (IOException sinRespuesta) {
                visto.codigos.add("sin respuesta");
            }
        }
        Thread.sleep(15_000); // el gateway ya dio la original por incierta y guardo el 0420 en su journal
        h.gateway.close();
        h.apps.remove(h.gateway);
        h.unpauseKafka();
        h.gateway = h.start(dev.miniswitch.gateway.GatewayApplication.class, h.gatewayProps);
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(90)).until(() -> h.db.sql(
                "SELECT count(*) FROM processed_message WHERE terminal_id = 'ATMCAOS7' AND mti_base = '0420'")
                .query(Long.class).single() > reversosAntes);
        assertInvariantes("ATMCAOS7", visto);
    }

    /**
     * C4: el emisor se reinicia en medio de la captura del clearing. La corrida se repite y nada se captura dos veces
     * (captura idempotente, teorema 8). Va ultimo: la captura toma todos los holds activos del dia.
     */
    @Test
    @Order(7)
    void c4_unReinicioDelEmisorEnMedioDeLaCapturaNoCapturaDosVeces() throws Exception {
        try (Terminal t = h.terminal("ATMCAOS4")) {
            for (int i = 0; i < 3; i++) {
                assertThat(t.withdraw(PAN, PIN, 1_000, ARS).responseCode()).isEqualTo("00");
            }
        }
        java.time.LocalDate hoy = java.time.LocalDate.now(java.time.ZoneId.of("America/Argentina/Buenos_Aires"));
        long activos = h.db.sql("SELECT count(*) FROM hold WHERE status = 'ACTIVE' AND business_date = :d")
                .param("d", hoy).query(Long.class).single();
        try (var clearing = h.clearingClient(Duration.ofSeconds(10))) {
            h.issuerGrpc.toxics().latency("captura-lenta", ToxicDirection.DOWNSTREAM, 30_000);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> clearing.capture(hoy, List.of()))
                    .as("la conciliacion no recibe el resultado").isInstanceOf(RuntimeException.class);
            h.restartIssuer();
            h.heal();
            var primera = clearing.capture(hoy, List.of());
            assertThat(primera.captured() + primera.alreadyCaptured())
                    .as("cada hold del dia una sola vez, lo haya capturado la corrida cortada o esta")
                    .isEqualTo((int) activos);
            assertThat(clearing.capture(hoy, List.of()).captured()).as("repetir no captura de nuevo").isZero();
        }
        assertThat(h.db.sql("SELECT count(*) FROM hold WHERE terminal_id = 'ATMCAOS4' AND status = 'CAPTURED'")
                .query(Long.class).single()).isEqualTo(3);
        assertThat(h.invariants(List.of(), Duration.ofSeconds(1))).as("I1-I3 despues de la captura").isEmpty();
    }
}
