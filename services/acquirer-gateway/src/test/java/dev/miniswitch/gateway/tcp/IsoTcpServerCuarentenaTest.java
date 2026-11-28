package dev.miniswitch.gateway.tcp;

import dev.miniswitch.common.auth.AuthorizationResponse;
import dev.miniswitch.common.iso.ResponseCode;
import dev.miniswitch.common.pan.PanToken;
import dev.miniswitch.common.terminal.TerminalStatus;
import dev.miniswitch.crypto.KeyAlias;
import dev.miniswitch.gateway.processing.MessageProcessor;
import dev.miniswitch.gateway.processing.MessageProcessorTest;
import dev.miniswitch.gateway.terminal.TerminalGuard;
import dev.miniswitch.gateway.terminal.TerminalRiskDetector;
import dev.miniswitch.hsm.HsmMock;
import dev.miniswitch.iso8583.Fields;
import dev.miniswitch.iso8583.FrameCodec;
import dev.miniswitch.iso8583.IsoCodec;
import dev.miniswitch.iso8583.MessageAuthentication;
import dev.miniswitch.observability.SwitchTelemetry;
import dev.miniswitch.terminal.TerminalStatusBoard;
import dev.miniswitch.terminal.TerminalStatusEvent;
import dev.miniswitch.tls.RevocationList;
import dev.miniswitch.tls.TlsMaterial;
import dev.miniswitch.tls.testing.TestPki;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.jpos.iso.ISOMsg;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Terminal comprometida en el gateway (spec terminal comprometida T3, T6, T9; ADR 0030): la cuarentena corta las
 * conexiones abiertas y cierra las nuevas sin leer mensajes, el detector dispara con senales reales del procesador, y
 * un certificado revocado pierde su conexion sin reiniciar. Nada de eso llega al router (teorema 9b).
 */
class IsoTcpServerCuarentenaTest {

    @TempDir
    Path dir;
    TestPki pki;
    IsoTcpServer server;
    RevocationList crl;
    int port;
    final FrameCodec frames = new FrameCodec(2048);
    final HsmMock hsm = HsmMock.withAllDevKeys();
    final MessageAuthentication macs = new MessageAuthentication(hsm);
    final AtomicInteger routed = new AtomicInteger();
    final TerminalStatusBoard board = TerminalStatusBoard.standalone();
    final List<TerminalStatusEvent> published = new CopyOnWriteArrayList<>();
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    @BeforeEach
    void start() throws IOException {
        pki = TestPki.create(dir);
        TestPki.Material gw = pki.service("acquirer-gateway");
        TlsMaterial material = TlsMaterial.load(gw.cert(), gw.key(), gw.ca(), gw.terminalCa());
        crl = RevocationList.load(pki.crl(), material.authorities(), Clock.systemUTC());
        material.withRevocation(crl);
        crl.startReloading(Duration.ofMillis(100));
        TerminalGuard guard = new TerminalGuard(board, new TerminalRiskDetector(Clock.systemUTC()),
                e -> published.add(e), Clock.systemUTC(), meters);
        MessageProcessor processor = new MessageProcessor(macs, hsm, pan -> new PanToken("4111110000001112"),
                (req, t) -> {
                    routed.incrementAndGet();
                    return new AuthorizationResponse(ResponseCode.APPROVED, "ABC123", req.rrn(), req.stan(), 1L, false);
                },
                KeyAlias.zonePinKey("switch-issuer"), Duration.ofSeconds(1), SwitchTelemetry.noop(),
                (rev, origin) -> true, guard);
        server = new IsoTcpServer(processor, frames, 8, 5_000, material, guard);
        port = server.start("0.0.0.0", 0);
    }

    @AfterEach
    void stop() throws IOException {
        server.close();
        crl.close();
    }

    SSLSocket connect(TestPki.Material who) throws IOException {
        return connect(who, null);
    }

    SSLSocket connect(TestPki.Material who, InetAddress from) throws IOException {
        TlsMaterial m = TlsMaterial.load(who.cert(), who.key(), who.ca(), who.terminalCa());
        var f = m.sslContext(TlsMaterial.Trust.SERVICES).getSocketFactory();
        SSLSocket s = (SSLSocket) (from == null ? f.createSocket("localhost", port)
                : f.createSocket(InetAddress.getByName("127.0.0.1"), port, from, 0));
        s.setSoTimeout(3_000);
        return s;
    }

    byte[] signed(String stan, String terminalId) throws Exception {
        return signedWith(stan, terminalId, terminalId);
    }

    byte[] signedWith(String stan, String terminalId, String keyOf) throws Exception {
        ISOMsg m = MessageProcessorTest.request(stan);
        m.set(Fields.TERMINAL_ID, terminalId);
        return macs.signAndPack(m, KeyAlias.terminalMacKey(keyOf));
    }

    /** Manda un retiro y devuelve el codigo de respuesta, o {@code null} si la conexion se corto sin responder. */
    String withdraw(SSLSocket s, String stan, String terminalId) {
        try {
            frames.write(s.getOutputStream(), signed(stan, terminalId));
            byte[] r = frames.read(s.getInputStream());
            return r == null ? null : IsoCodec.unpack(r).getString(Fields.RESPONSE_CODE);
        } catch (Exception e) {
            return null;
        }
    }

    static TerminalStatusEvent status(String id, TerminalStatus s) {
        return new TerminalStatusEvent(id, s, List.of("OPS"), Instant.now(), "test");
    }

    void awaitClosed(SSLSocket s) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < deadline) {
            try {
                if (s.getInputStream().read() == -1) {
                    return;
                }
            } catch (IOException e) {
                return;
            }
        }
        throw new AssertionError("la conexion seguia abierta");
    }

    @Test
    void t6_laCuarentenaCortaLaConexionAbiertaYCierraLasNuevasSinLeerMensajes() throws Exception {
        SSLSocket abierta = connect(pki.terminal("ATM00001"));
        assertThat(withdraw(abierta, "000001", "ATM00001")).isEqualTo("00");
        assertThat(routed).hasValue(1);

        board.apply(status("ATM00001", TerminalStatus.QUARANTINED)); // p. ej. llego por terminal.status
        awaitClosed(abierta);
        awaitOpenConnections("ATM00001", 0);

        try (SSLSocket nueva = connect(pki.terminal("ATM00001"))) {
            assertThat(withdraw(nueva, "000002", "ATM00001")).as("sin respuesta").isNull();
        }
        // otra terminal sigue operando
        try (SSLSocket otra = connect(pki.terminal("ATM00002"))) {
            assertThat(withdraw(otra, "000003", "ATM00002")).isEqualTo("00");
        }
        assertThat(routed).as("teorema 9b: nada de la terminal en cuarentena llego al router").hasValue(2);

        board.apply(status("ATM00001", TerminalStatus.ACTIVE)); // release de operaciones
        try (SSLSocket liberada = connect(pki.terminal("ATM00001"))) {
            assertThat(withdraw(liberada, "000004", "ATM00001")).isEqualTo("00");
        }
    }

    @Test
    void t4_operarEnNombreDeOtraTerminalPoneEnCuarentenaAlDuenoDelCertificadoYSePublica() throws Exception {
        try (SSLSocket s = connect(pki.terminal("ATM00001"))) {
            frames.write(s.getOutputStream(), signed("000005", "ATM00002"));
            awaitClosed(s);
        }
        assertThat(board.status("ATM00001")).isEqualTo(TerminalStatus.QUARANTINED);
        assertThat(board.status("ATM00002")).as("la suplantada no").isEqualTo(TerminalStatus.ACTIVE);
        awaitPublished();
        assertThat(published).singleElement().satisfies(e -> {
            assertThat(e.terminalId()).isEqualTo("ATM00001");
            assertThat(e.reasons()).containsExactly("D2");
            assertThat(e.source()).isEqualTo("acquirer-gateway");
        });
        assertThat(meters.counter("switch_terminal_quarantine", "reason", "D2").count()).isEqualTo(1);
        assertThat(routed).hasValue(0);
    }

    @Test
    void t5_unaRafagaDeMacInvalidosPoneEnCuarentenaALaTerminal() throws Exception {
        try (SSLSocket s = connect(pki.terminal("ATM00001"))) {
            for (int i = 0; i < 4; i++) {
                frames.write(s.getOutputStream(), signedWith(String.format("%06d", 10 + i), "ATM00001", "ATM00002"));
                assertThat(IsoCodec.unpack(frames.read(s.getInputStream())).getString(Fields.RESPONSE_CODE))
                        .isEqualTo("63");
            }
            assertThat(board.status("ATM00001")).isEqualTo(TerminalStatus.ACTIVE);
            frames.write(s.getOutputStream(), signedWith("000014", "ATM00001", "ATM00002"));
            frames.read(s.getInputStream()); // el 63 del quinto (la cuarentena se decide al contarlo)
            awaitClosed(s);
        }
        assertThat(board.status("ATM00001")).isEqualTo(TerminalStatus.QUARANTINED);
        awaitPublished();
        assertThat(published.get(0).reasons()).containsExactly("D3");
    }

    @Test
    void t4_elMismoCertificadoDesdeOtraIpEsUnClonYCortaAmbasConexiones() throws Exception {
        InetAddress otraIp = InetAddress.getByName("127.0.0.2");
        SSLSocket primera = connect(pki.terminal("ATM00001"));
        assertThat(withdraw(primera, "000020", "ATM00001")).isEqualTo("00");
        SSLSocket clon;
        try {
            clon = connect(pki.terminal("ATM00001"), otraIp);
        } catch (IOException e) {
            assumeTrue(false, "esta maquina no permite conectar desde 127.0.0.2");
            return;
        }
        assertThat(withdraw(clon, "000021", "ATM00001")).isNull();
        awaitClosed(primera);
        assertThat(board.status("ATM00001")).isEqualTo(TerminalStatus.QUARANTINED);
        awaitPublished();
        assertThat(published.get(0).reasons()).containsExactly("D1");
        assertThat(routed).hasValue(1);
    }

    @Test
    void laReconexionDesdeLaMismaIpReemplazaALaAnteriorYNoEsUnClon() throws Exception {
        SSLSocket vieja = connect(pki.terminal("ATM00001"));
        assertThat(withdraw(vieja, "000030", "ATM00001")).isEqualTo("00");
        try (SSLSocket nueva = connect(pki.terminal("ATM00001"))) {
            assertThat(withdraw(nueva, "000031", "ATM00001")).isEqualTo("00");
            awaitClosed(vieja);
            awaitOpenConnections("ATM00001", 1);
        }
        assertThat(board.status("ATM00001")).isEqualTo(TerminalStatus.ACTIVE);
        assertThat(published).isEmpty();
    }

    @Test
    void t9_alRevocarElCertificadoSeCortaLaConexionAbiertaSinReiniciarYNoVuelveAEntrar() throws Exception {
        TestPki.Material atm1 = pki.terminal("ATM00001");
        SSLSocket abierta = connect(atm1);
        assertThat(withdraw(abierta, "000040", "ATM00001")).isEqualTo("00");
        pki.revoke(atm1);
        awaitClosed(abierta);
        try (SSLSocket nueva = connect(atm1)) {
            assertThat(withdraw(nueva, "000041", "ATM00001")).as("el handshake ya no pasa").isNull();
        }
        assertThat(routed).hasValue(1);
        // la terminal con otro certificado (reemitido) es otra para el CRL
        try (SSLSocket reemitida = connect(pki.terminal("ATM00001"))) {
            assertThat(withdraw(reemitida, "000042", "ATM00001")).isEqualTo("00");
        }
    }

    /** El servidor da de baja la conexion en su propio hilo, un instante despues del corte. */
    private void awaitOpenConnections(String terminalId, int expected) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (server.openConnections(terminalId) != expected && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(server.openConnections(terminalId)).isEqualTo(expected);
    }

    private void awaitPublished() throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (published.isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
    }
}
