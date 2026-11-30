package dev.miniswitch.pkisync;

import dev.miniswitch.tls.testing.TestPki;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** pki-sync sin AWS: el secreto TLS a archivos y el CRL (con una fuente falsa). */
class PkiSyncTest {

    @TempDir
    Path dir;

    static final class Reloj extends Clock {
        Instant now = Instant.parse("2026-11-30T00:00:00Z");

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    String secret(TestPki.Material m, boolean terminalCa) throws Exception {
        Map<String, String> s = new LinkedHashMap<>();
        s.put("cert", Files.readString(m.cert()));
        s.put("key", Files.readString(m.key()));
        s.put("ca", Files.readString(m.ca()));
        if (terminalCa) {
            s.put("terminalCa", Files.readString(m.terminalCa()));
        }
        return JsonMapper.builder().build().writeValueAsString(s);
    }

    @Test
    void escribeElCertificadoYElCrlYQuedaListoMientrasElCrlEsReciente() throws Exception {
        TestPki pki = TestPki.create(dir.resolve("ca"));
        TestPki.Material qr = pki.service("qr-service");
        Reloj clock = new Reloj();
        AtomicReference<String> crl = new AtomicReference<>(Files.readString(pki.crl()));
        PkiSync sync = new PkiSync(dir.resolve("tls"), dir.resolve("crl/crl.pem"), crl::get, Duration.ofMinutes(5),
                clock);
        assertThat(sync.ready()).isFalse();

        sync.writeTls(secret(qr, true));
        assertThat(sync.ready()).as("falta el CRL").isFalse();
        sync.refreshCrl();
        assertThat(sync.ready()).isTrue();
        assertThat(dir.resolve("tls/cert.pem")).hasSameTextualContentAs(qr.cert());
        assertThat(dir.resolve("tls/key.pem")).hasSameTextualContentAs(qr.key());
        assertThat(dir.resolve("tls/terminal-ca.pem")).hasSameTextualContentAs(qr.terminalCa());
        assertThat(dir.resolve("crl/crl.pem")).hasSameTextualContentAs(pki.crl());
        // el material lo lee switch-tls tal cual
        dev.miniswitch.tls.TlsMaterial.load(dir.resolve("tls/cert.pem"), dir.resolve("tls/key.pem"),
                dir.resolve("tls/ca.pem"), dir.resolve("tls/terminal-ca.pem"));

        clock.now = clock.now.plus(Duration.ofMinutes(14));
        assertThat(sync.ready()).isTrue();
        clock.now = clock.now.plus(Duration.ofMinutes(2));
        assertThat(sync.ready()).as("tres intervalos sin CRL nuevo").isFalse();
        crl.set("<html>error</html>");
        assertThatThrownBy(sync::refreshCrl).hasMessageContaining("no es PEM");
        assertThat(dir.resolve("crl/crl.pem")).as("el anterior queda").hasSameTextualContentAs(pki.crl());
    }

    @Test
    void unSecretoTlsInvalidoNoArrancaYNoMuestraElContenido() throws Exception {
        TestPki pki = TestPki.create(dir.resolve("ca"));
        PkiSync sync = new PkiSync(dir.resolve("tls"), dir.resolve("crl.pem"), () -> "", Duration.ofMinutes(5),
                Clock.systemUTC());
        assertThatThrownBy(() -> sync.writeTls(" ")).hasMessageContaining("falta el secreto");
        assertThatThrownBy(() -> sync.writeTls("{no es json PRIVATE")).hasMessage("el secreto TLS no es JSON valido");
        assertThatThrownBy(() -> sync.writeTls("{\"cert\":\"x\"}")).hasMessageContaining("le falta");
        String sinTerminal = secret(pki.service("token-vault"), false);
        sync.writeTls(sinTerminal); // terminalCa es opcional
        assertThat(dir.resolve("tls/terminal-ca.pem")).doesNotExist();
        String claveMala = sinTerminal.replace("BEGIN PRIVATE KEY", "BEGIN OTRA COSA");
        assertThatThrownBy(() -> sync.writeTls(claveMala)).hasMessage("el campo key del secreto TLS no es PEM");
    }
}
