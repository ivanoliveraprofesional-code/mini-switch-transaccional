package dev.miniswitch.gateway.tcp;

import dev.miniswitch.common.auth.AuthorizationResponse;
import dev.miniswitch.common.iso.ResponseCode;
import dev.miniswitch.common.pan.PanToken;
import dev.miniswitch.crypto.KeyAlias;
import dev.miniswitch.gateway.processing.MessageProcessor;
import dev.miniswitch.gateway.processing.MessageProcessorTest;
import dev.miniswitch.hsm.HsmMock;
import dev.miniswitch.iso8583.Fields;
import dev.miniswitch.iso8583.FrameCodec;
import dev.miniswitch.iso8583.IsoCodec;
import dev.miniswitch.iso8583.MessageAuthentication;
import dev.miniswitch.tls.TlsMaterial;
import dev.miniswitch.tls.testing.TestPki;
import org.jpos.iso.ISOMsg;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Terminales por mTLS (ADR 0018): solo la CA de terminales y el campo 41 atado al certificado de la conexion. */
class IsoTcpServerMtlsTest {

    @TempDir
    Path dir;
    TestPki pki;
    IsoTcpServer server;
    int port;
    final FrameCodec frames = new FrameCodec(2048);
    final HsmMock hsm = HsmMock.withAllDevKeys();
    final MessageAuthentication macs = new MessageAuthentication(hsm);
    final AtomicInteger routed = new AtomicInteger();

    @BeforeEach
    void start() throws IOException {
        pki = TestPki.create(dir);
        TestPki.Material gw = pki.service("acquirer-gateway");
        MessageProcessor processor = new MessageProcessor(macs, hsm, pan -> new PanToken("4111110000001112"),
                (req, t) -> {
                    routed.incrementAndGet();
                    return new AuthorizationResponse(ResponseCode.APPROVED, "ABC123", req.rrn(), req.stan(), 1L, false);
                },
                KeyAlias.zonePinKey("switch-issuer"), Duration.ofSeconds(1));
        server = new IsoTcpServer(processor, frames, 4, 5_000,
                TlsMaterial.load(gw.cert(), gw.key(), gw.ca(), gw.terminalCa()));
        port = server.start("127.0.0.1", 0);
    }

    @AfterEach
    void stop() throws IOException {
        server.close();
    }

    SSLSocket connect(TestPki.Material who) throws IOException {
        TlsMaterial m = TlsMaterial.load(who.cert(), who.key(), who.ca(), who.terminalCa());
        SSLSocket s = (SSLSocket) m.sslContext(TlsMaterial.Trust.SERVICES).getSocketFactory()
                .createSocket("localhost", port);
        s.setSoTimeout(3_000);
        var params = s.getSSLParameters();
        params.setEndpointIdentificationAlgorithm("HTTPS"); // la terminal verifica que habla con el gateway
        s.setSSLParameters(params);
        return s;
    }

    byte[] signed(String stan, String terminalId) throws Exception {
        ISOMsg m = MessageProcessorTest.request(stan);
        m.set(Fields.TERMINAL_ID, terminalId);
        return macs.signAndPack(m, KeyAlias.terminalMacKey("ATM00001"));
    }

    @Test
    void unaTerminalConSuCertificadoOperaNormalmente() throws Exception {
        try (SSLSocket s = connect(pki.terminal("ATM00001"))) {
            frames.write(s.getOutputStream(), signed("000001", "ATM00001"));
            ISOMsg resp = IsoCodec.unpack(frames.read(s.getInputStream()));
            assertThat(resp.getString(Fields.RESPONSE_CODE)).isEqualTo("00");
            assertThat(s.getSession().getProtocol()).isEqualTo("TLSv1.3");
        }
    }

    @Test
    void unMensajeEnNombreDeOtraTerminalSeDescartaSinRespuestaNiEfecto() throws Exception {
        try (SSLSocket s = connect(pki.terminal("ATM00001"))) {
            OutputStream out = s.getOutputStream();
            InputStream in = s.getInputStream();
            frames.write(out, signed("000002", "ATM00002"));
            // La conexion sigue viva: el siguiente mensaje legitimo es el primero que se responde.
            frames.write(out, signed("000003", "ATM00001"));
            ISOMsg resp = IsoCodec.unpack(frames.read(in));
            assertThat(resp.getString(Fields.STAN)).isEqualTo("000003");
            assertThat(routed.get()).as("el mensaje ajeno no llego al router").isEqualTo(1);
        }
    }

    @Test
    void unCertificadoDeServicioNoSirveComoTerminal() throws Exception {
        assertRejected(pki.service("switch-router"));
    }

    @Test
    void unCertificadoQueNoEsDeLaCaDeTerminalesSeRechaza() throws Exception {
        assertRejected(pki.expiredService("ATM00001"));
    }

    @Test
    void sinTlsNoHayRespuesta() throws Exception {
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setSoTimeout(3_000);
            frames.write(s.getOutputStream(), signed("000004", "ATM00001"));
            try {
                // Lo unico que vuelve es un alert de TLS (registro tipo 21) o el cierre: nunca una respuesta ISO.
                assertThat(s.getInputStream().read()).isIn(-1, 0x15);
            } catch (SocketTimeoutException | java.net.SocketException e) {
                // tambien vale: el servidor esperaba un ClientHello y corto
            }
        }
        assertThat(routed.get()).isZero();
    }

    /** Handshake + un retiro. En TLS 1.3 el rechazo del certificado de cliente puede llegar recien al leer. */
    private void operar(SSLSocket s) throws Exception {
        s.startHandshake();
        frames.write(s.getOutputStream(), signed("000005", "ATM00001"));
        if (frames.read(s.getInputStream()) == null) {
            throw new SSLException("cerrado");
        }
    }

    private void assertRejected(TestPki.Material who) throws Exception {
        try (SSLSocket s = connect(who)) {
            assertThatThrownBy(() -> operar(s)).isInstanceOfAny(SSLException.class, java.net.SocketException.class, IOException.class);
        }
        assertThat(routed.get()).isZero();
    }
}
