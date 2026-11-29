package dev.miniswitch.awsops;

import dev.miniswitch.tls.testing.TestPki;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Partes de tools/aws-ops que no necesitan AWS: las lineas de identidades y el smoke de la PKI sobre archivos. */
class AwsOpsTest {

    @TempDir
    Path dir;

    @Test
    void lasLineasDeIdentidadSeValidan() {
        var l = AwsPki.Line.parse("  qr-service services svc/qr-service 30 qr-service qr-service,localhost ");
        assertThat(l).isEqualTo(new AwsPki.Line("qr-service", "services", "svc/qr-service", 30, "qr-service",
                List.of("qr-service", "localhost")));
        assertThat(AwsPki.Line.parse("keycloak/db/keycloak_owner services svc/keycloak 30 keycloak_owner").dns())
                .isEmpty();
        for (String mala : List.of("qr-service otra svc/qr-service 30 qr", "../x services svc/x 30 x",
                "/etc services svc/x 30 x", "x services spiffe://otro/x 30 x", "x services svc/x 0 x",
                "x services svc/x treinta x", "x services svc/x", "x services svc/x 30 x a b")) {
            assertThatThrownBy(() -> AwsPki.Line.parse(mala)).as(mala).isInstanceOf(IllegalArgumentException.class);
        }
    }

    static void copy(TestPki.Material m, Path to) throws Exception {
        Files.createDirectories(to);
        Files.copy(m.cert(), to.resolve("cert.pem"), StandardCopyOption.REPLACE_EXISTING);
        Files.copy(m.key(), to.resolve("key.pem"), StandardCopyOption.REPLACE_EXISTING);
        Files.copy(m.ca(), to.resolve("ca.pem"), StandardCopyOption.REPLACE_EXISTING);
        Files.copy(m.terminalCa(), to.resolve("terminal-ca.pem"), StandardCopyOption.REPLACE_EXISTING);
    }

    @Test
    void elSmokeDeLaPkiVerificaIdentidadPorDirectorioYElCrl() throws Exception {
        TestPki pki = TestPki.create(dir.resolve("ca"));
        Path out = dir.resolve("pki");
        copy(pki.service("qr-service"), out.resolve("qr-service"));
        copy(pki.terminal("ATM00001"), out.resolve("ATM00001"));
        copy(pki.database("keycloak", "keycloak_owner"), out.resolve("keycloak/db/keycloak_owner"));
        AwsSmoke smoke = new AwsSmoke();
        assertThatThrownBy(() -> smoke.pki(out)).hasMessageContaining("falta el CRL");

        Files.createDirectories(out.resolve("crl"));
        Files.copy(pki.crl(), out.resolve("crl/crl.pem"));
        assertThat(smoke.pki(out)).isEqualTo("3 certificados");

        // un certificado en el directorio de otra identidad (o revocado) falla
        copy(pki.service("clearing-recon"), out.resolve("qr-service"));
        assertThatThrownBy(() -> smoke.pki(out)).hasMessageContaining("identidad");
        copy(pki.service("qr-service"), out.resolve("qr-service"));
        TestPki.Material atm = pki.terminal("ATM00002");
        copy(atm, out.resolve("ATM00002"));
        pki.revoke(atm);
        Files.copy(pki.crl(), out.resolve("crl/crl.pem"), StandardCopyOption.REPLACE_EXISTING);
        assertThatThrownBy(() -> smoke.pki(out)).hasMessageContaining("sin identidad: ATM00002");
    }

    @Test
    void unaVerificacionQueFallaQuedaRegistradaYNoCortaLasDemas() {
        AwsSmoke smoke = new AwsSmoke();
        smoke.run("falla", () -> {
            throw new IllegalStateException("x", new RuntimeException("causa de AWS"));
        });
        smoke.run("anda", () -> "ok");
        smoke.run("assert", () -> {
            AwsSmoke.require(false, "no");
            return "";
        });
        assertThat(smoke.failures()).containsExactly("falla", "assert");
    }
}
