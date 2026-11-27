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
import org.jpos.iso.ISOMsg;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class IsoTcpServerTest {

    @Test
    void variosMensajesPorConexionPersistenteYFrameGiganteCierraLaConexion() throws Exception {
        HsmMock hsm = HsmMock.withAllDevKeys();
        MessageAuthentication macs = new MessageAuthentication(hsm);
        MessageProcessor processor = new MessageProcessor(macs, hsm, pan -> new PanToken("4111110000001112"),
                (req, t) -> new AuthorizationResponse(ResponseCode.APPROVED, "ABC123", req.rrn(), req.stan(), 1L, false),
                KeyAlias.zonePinKey("switch-issuer"), Duration.ofSeconds(1));
        FrameCodec frames = new FrameCodec(2048);
        KeyAlias tak = KeyAlias.terminalMacKey("ATM00001");

        try (IsoTcpServer server = new IsoTcpServer(processor::process, frames, 4, 5_000)) {
            int port = server.start("127.0.0.1", 0);
            try (Socket s = new Socket("127.0.0.1", port)) {
                OutputStream out = s.getOutputStream();
                InputStream in = s.getInputStream();
                for (int i = 1; i <= 3; i++) {
                    frames.write(out, macs.signAndPack(MessageProcessorTest.request(String.format("%06d", i)), tak));
                    ISOMsg resp = IsoCodec.unpack(frames.read(in));
                    assertThat(resp.getString(Fields.STAN)).isEqualTo(String.format("%06d", i));
                    assertThat(resp.getString(Fields.RESPONSE_CODE)).isEqualTo("00");
                }
                // header que anuncia 65535 bytes: el gateway corta la conexion sin reservar memoria
                out.write(new byte[] {(byte) 0xFF, (byte) 0xFF});
                out.flush();
                assertThat(in.read()).isEqualTo(-1);
            }
        }
    }

    @Test
    void unErrorInesperadoDelProcesadorCierraEsaConexionYElServidorSigueAtendiendo() throws Exception {
        boolean[] fallar = {true};
        IsoTcpServer.FrameHandler handler = (frame, peer) -> {
            if (fallar[0]) {
                throw new IllegalStateException("falla simulada");
            }
            return java.util.Optional.of(frame);
        };
        FrameCodec frames = new FrameCodec(2048);
        try (IsoTcpServer server = new IsoTcpServer(handler, frames, 4, 5_000)) {
            int port = server.start("127.0.0.1", 0);
            try (Socket s = new Socket("127.0.0.1", port)) {
                s.setSoTimeout(5_000);
                frames.write(s.getOutputStream(), new byte[] {1, 2, 3});
                assertThat(s.getInputStream().read()).isEqualTo(-1);
            }
            fallar[0] = false;
            try (Socket s = new Socket("127.0.0.1", port)) {
                s.setSoTimeout(5_000);
                frames.write(s.getOutputStream(), new byte[] {4, 5});
                assertThat(frames.read(s.getInputStream())).containsExactly(4, 5);
            }
        }
    }

    private static MessageProcessor echoOnly() {
        HsmMock hsm = HsmMock.withAllDevKeys();
        return new MessageProcessor(new MessageAuthentication(hsm), hsm, pan -> new PanToken("4111110000001112"),
                (req, t) -> new AuthorizationResponse(ResponseCode.APPROVED, "ABC123", req.rrn(), req.stan(), 1L, false),
                KeyAlias.zonePinKey("switch-issuer"), Duration.ofSeconds(1));
    }

    @Test
    void lasConexionesQueExcedenElLimiteSeCierranDeInmediato() throws Exception {
        try (IsoTcpServer server = new IsoTcpServer(echoOnly()::process, new FrameCodec(2048), 1, 5_000)) {
            int port = server.start("127.0.0.1", 0);
            try (Socket primera = new Socket("127.0.0.1", port)) {
                primera.getOutputStream().flush();
                Thread.sleep(200); // la primera ocupa el unico permiso
                try (Socket segunda = new Socket("127.0.0.1", port)) {
                    segunda.setSoTimeout(3_000);
                    assertThat(segunda.getInputStream().read()).as("rechazada por backpressure").isEqualTo(-1);
                }
                assertThat(primera.isClosed()).isFalse();
            }
        }
    }

    @Test
    void unaConexionInactivaSeCierraPorTimeoutYLosMensajesDescartadosNoRespondenNada() throws Exception {
        FrameCodec frames = new FrameCodec(2048);
        try (IsoTcpServer server = new IsoTcpServer(echoOnly()::process, frames, 4, 300)) {
            int port = server.start("127.0.0.1", 0);
            try (Socket s = new Socket("127.0.0.1", port)) {
                s.setSoTimeout(5_000);
                frames.write(s.getOutputStream(), "basura".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                long t0 = System.nanoTime();
                assertThat(s.getInputStream().read()).as("sin respuesta y cierre por inactividad").isEqualTo(-1);
                assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(4));
            }
        }
    }

    @Test
    void cerrarElServidorAntesDeArrancarNoFalla() throws Exception {
        var server = new IsoTcpServer(echoOnly()::process, new FrameCodec(2048), 1, 1_000);
        org.assertj.core.api.Assertions.assertThatCode(server::close).doesNotThrowAnyException();
    }
}
