package dev.miniswitch.tls;

import dev.miniswitch.tls.testing.TestPki;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Revocacion por CRL (ADR 0018 etapa 3, spec terminal comprometida T9). */
class RevocacionTlsTest {

    @TempDir
    Path dir;
    TestPki pki;
    TlsMaterial gateway;

    @BeforeEach
    void setUp() {
        pki = TestPki.create(dir);
        TestPki.Material m = pki.service("acquirer-gateway");
        gateway = TlsMaterial.load(m.cert(), m.key(), m.ca(), m.terminalCa());
    }

    static X509Certificate cert(TestPki.Material m) throws Exception {
        try (InputStream in = Files.newInputStream(m.cert())) {
            return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
        }
    }

    RevocationList crl() {
        return RevocationList.load(pki.crl(), gateway.authorities(), Clock.systemUTC());
    }

    @Test
    void soloElCertificadoRevocadoQuedaRevocadoYElCrlSeRecargaSinReiniciar() throws Exception {
        TestPki.Material atm1 = pki.terminal("ATM00001");
        TestPki.Material atm2 = pki.terminal("ATM00002");
        RevocationList crl = crl();
        AtomicInteger cambios = new AtomicInteger();
        crl.onChange(c -> cambios.incrementAndGet());
        assertThat(crl.isRevoked(cert(atm1))).isFalse();
        assertThat(crl.revokedCount()).isZero();
        assertThat(crl.reload()).as("mismo archivo: nada que aplicar").isFalse();

        pki.revoke(atm1);
        assertThat(crl.reload()).isTrue();
        assertThat(cambios).hasValue(1);
        assertThat(crl.isRevoked(cert(atm1))).isTrue();
        assertThat(crl.isRevoked(cert(atm2))).isFalse();
        assertThat(crl.revokedCount()).isEqualTo(1);
        assertThat(crl.stale()).isFalse();
    }

    @Test
    void unRevocadoNoTieneIdentidadAunqueLaCadenaSeaValida() throws Exception {
        TestPki.Material atm1 = pki.terminal("ATM00001");
        RevocationList crl = crl();
        gateway.withRevocation(crl);
        assertThat(gateway.verifier().identify(new X509Certificate[] {cert(atm1)})).isPresent();
        pki.revoke(atm1);
        crl.reload();
        assertThat(gateway.verifier().identify(new X509Certificate[] {cert(atm1)})).isEmpty();
    }

    @Test
    void fallaCerradaUnCrlIlegibleOAjenoNoArranca() throws Exception {
        assertThatThrownBy(() -> RevocationList.load(pki.foreignCrl(), gateway.authorities(), Clock.systemUTC()))
                .hasMessageContaining("no es una CA del switch");
        Path roto = Files.writeString(dir.resolve("roto.pem"), "-----BEGIN X509 CRL-----\nAAAA\n-----END X509 CRL-----\n");
        assertThatThrownBy(() -> RevocationList.load(roto, gateway.authorities(), Clock.systemUTC()))
                .isInstanceOf(IllegalStateException.class).hasMessageNotContaining("AAAA");
        assertThatThrownBy(() -> RevocationList.load(dir.resolve("no-existe.pem"), gateway.authorities(),
                Clock.systemUTC())).hasMessageContaining("no se pudo leer");
        assertThatThrownBy(() -> RevocationList.load(null, gateway.authorities(), Clock.systemUTC()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void unaRecargaRotaNoBorraLasRevocacionesVigentes() throws Exception {
        TestPki.Material atm1 = pki.terminal("ATM00001");
        pki.revoke(atm1);
        RevocationList crl = crl();
        assertThat(crl.isRevoked(cert(atm1))).isTrue();
        Files.writeString(pki.crl(), "basura");
        assertThat(crl.reload()).isFalse();
        assertThat(crl.failedReloads()).isEqualTo(1);
        assertThat(crl.isRevoked(cert(atm1))).as("se sigue aplicando el CRL anterior").isTrue();
    }

    @Test
    void unCrlVencidoSeSigueAplicandoYSeMarcaParaAlertar() throws Exception {
        TestPki.Material atm1 = pki.terminal("ATM00001");
        pki.revoke(atm1);
        pki.publishStaleCrl();
        RevocationList crl = crl();
        assertThat(crl.stale()).isTrue();
        assertThat(crl.isRevoked(cert(atm1))).isTrue();
        Clock ayer = Clock.fixed(Instant.now().minus(Duration.ofDays(2)), ZoneOffset.UTC);
        assertThat(RevocationList.load(pki.crl(), gateway.authorities(), ayer).stale()).isFalse();
    }

    @Test
    void elHandshakeConUnCertificadoRevocadoFallaYLaRecargaPeriodicaLoAplica() throws Exception {
        TestPki.Material atm1 = pki.terminal("ATM00001");
        RevocationList crl = crl();
        gateway.withRevocation(crl);
        crl.startReloading(Duration.ofMillis(100));
        try (SSLServerSocket server = (SSLServerSocket) gateway.sslContext(TlsMaterial.Trust.TERMINALS)
                .getServerSocketFactory().createServerSocket(0)) {
            server.setNeedClientAuth(true);
            server.setEnabledProtocols(new String[] {TlsMaterial.PROTOCOL});
            TlsMaterial terminal = TlsMaterial.load(atm1.cert(), atm1.key(), atm1.ca(), atm1.terminalCa());

            assertThat(handshake(server, terminal)).as("antes de revocar").isTrue();
            pki.revoke(atm1);
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            boolean ok = true;
            while (ok && System.nanoTime() < deadline) {
                ok = handshake(server, terminal);
            }
            assertThat(ok).as("despues de revocar, sin reiniciar el servidor").isFalse();
        } finally {
            crl.close();
        }
    }

    /** Un handshake completo cliente/servidor; {@code true} si los dos lados terminaron bien. */
    private static boolean handshake(SSLServerSocket server, TlsMaterial client) throws Exception {
        CompletableFuture<Boolean> side = CompletableFuture.supplyAsync(() -> {
            try (SSLSocket s = (SSLSocket) server.accept()) {
                s.setSoTimeout(5_000);
                s.startHandshake();
                s.getOutputStream().write(1);
                s.getOutputStream().flush();
                return true;
            } catch (IOException e) {
                return false;
            }
        });
        boolean clientOk;
        try (SSLSocket c = (SSLSocket) client.sslContext(TlsMaterial.Trust.SERVICES).getSocketFactory()
                .createSocket("localhost", server.getLocalPort())) {
            c.setSoTimeout(5_000);
            c.setEnabledProtocols(new String[] {TlsMaterial.PROTOCOL});
            c.startHandshake();
            clientOk = c.getInputStream().read() == 1; // en TLS 1.3 el rechazo del cliente llega despues del handshake
        } catch (SSLHandshakeException | java.net.SocketException e) {
            clientOk = false;
        } catch (IOException e) {
            clientOk = false;
        }
        return side.get(10, TimeUnit.SECONDS) && clientOk;
    }
}
