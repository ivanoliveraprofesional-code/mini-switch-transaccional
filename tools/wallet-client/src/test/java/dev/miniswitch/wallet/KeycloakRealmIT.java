package dev.miniswitch.wallet;

import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jwt.SignedJWT;
import dev.miniswitch.tls.testing.TestPki;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.MountableFile;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * K1-K6 (spec wallet-fapi-rate-limit): el realm del Compose ({@code deploy/compose/keycloak}) contra un Keycloak real
 * con HTTPS de una PKI efimera. Lo que se prueba es lo que se despliega: el mismo archivo de realm.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class KeycloakRealmIT {

    static final String IMAGE = "quay.io/keycloak/keycloak:26.8.2";
    static final String USER = "wallet-demo-1";
    static final String PASSWORD = "clave-de-prueba-" + UUID.randomUUID();

    static TestPki pki;
    static TestPki.Material app;
    static GenericContainer<?> keycloak;
    static WalletClient wallet;
    static String issuer;

    @BeforeAll
    @SuppressWarnings("resource")
    static void start() throws Exception {
        pki = TestPki.create(Files.createTempDirectory("kc-pki"));
        TestPki.Material server = pki.service("keycloak");
        app = pki.service("wallet-app");
        Path realm = repo().resolve("deploy/compose/keycloak/realm-mini-switch.json");
        keycloak = new GenericContainer<>(IMAGE)
                .withCopyFileToContainer(MountableFile.forHostPath(realm), "/opt/keycloak/data/import/realm-mini-switch.json")
                .withCopyFileToContainer(MountableFile.forHostPath(server.cert(), 0644), "/etc/kc/cert.pem")
                .withCopyFileToContainer(MountableFile.forHostPath(server.key(), 0644), "/etc/kc/key.pem")
                .withEnv(Map.of(
                        "KC_DB", "dev-file", "KC_CACHE", "local",
                        "KC_HTTPS_CERTIFICATE_FILE", "/etc/kc/cert.pem", "KC_HTTPS_CERTIFICATE_KEY_FILE", "/etc/kc/key.pem",
                        "KC_HOSTNAME_STRICT", "false",   // el iss sale del pedido (puerto mapeado del test)
                        "WALLET_CLIENT_CERT", der(app.cert()), "WALLET_DEMO_PASSWORD", PASSWORD))
                .withCommand("start", "--import-realm")
                .withExposedPorts(8443)
                .waitingFor(Wait.forLogMessage(".*Listening on: https.*", 1))   // despues del import del realm
                .withStartupTimeout(Duration.ofMinutes(5));
        keycloak.start();
        issuer = "https://localhost:" + keycloak.getMappedPort(8443) + "/realms/mini-switch";
        wallet = freshBrowser();
    }

    /** Un navegador nuevo (sin la cookie de sesion SSO de los tests anteriores). */
    static WalletClient freshBrowser() throws Exception {
        return new WalletClient(issuer, WalletClient.trusting(pki.servicesCa()),
                WalletClient.clientKey(app.key(), app.cert()));
    }

    @AfterAll
    static void stop() {
        if (keycloak != null) {
            keycloak.stop();
        }
    }

    static Path repo() {
        Path p = Path.of("").toAbsolutePath();
        while (p != null && !Files.exists(p.resolve("deploy/compose/keycloak"))) {
            p = p.getParent();
        }
        if (p == null) {
            throw new IllegalStateException("no se encontro deploy/compose/keycloak");
        }
        return p;
    }

    static String der(Path certPem) throws Exception {
        return Files.readString(certPem).replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", "");
    }

    static String requestUri(String parResponse) {
        return tools.jackson.databind.json.JsonMapper.builder().build().readTree(parResponse).path("request_uri")
                .asString();
    }

    /** PAR correcto para pasos sueltos: devuelve request_uri, verifier y state. */
    record Pushed(String requestUri, String verifier, String state) {
    }

    static Pushed pushed(ECKey dpop) {
        String verifier = Fapi.random(48);
        String state = Fapi.random(16);
        var par = wallet.par(Map.of("code_challenge", Fapi.challenge(verifier), "code_challenge_method", "S256",
                "state", state, "dpop_jkt", Fapi.thumbprint(dpop)), WalletClient.ClientAuth.PRIVATE_KEY_JWT);
        assertThat(par.status()).as(par.body()).isEqualTo(201);
        String uri = requestUri(par.body());
        return new Pushed(uri, verifier, state);
    }

    static String code(Pushed p) {
        URI cb = wallet.authorize(Map.of("client_id", WalletClient.CLIENT_ID, "request_uri", p.requestUri()),
                USER, PASSWORD);
        return Fapi.code(cb, WalletClient.REDIRECT_URI, p.state(), issuer);
    }

    @Test
    @Order(1)
    void k1_elFlujoFapiCompletoDaUnTokenDpopDeCincoMinutosParaQrService() throws Exception {
        var login = wallet.login(USER, PASSWORD);
        assertThat(login.tokenType()).isEqualToIgnoringCase("DPoP");
        var c = login.claims();
        assertThat(c.path("iss").asString()).isEqualTo(issuer);
        assertThat(c.path("cnf").path("jkt").asString()).isEqualTo(Fapi.thumbprint(login.dpopKey()));
        assertThat(c.path("aud").toString()).contains("qr-service");
        assertThat(c.path("wallet_id").asString()).isEqualTo("W-DEMO-1");
        assertThat(c.path("sub").asString()).isNotBlank();
        assertThat(c.path("scope").asString()).contains("qr:withdraw", "qr:deposit", "qr:read");
        assertThat(c.path("exp").asLong() - c.path("iat").asLong()).isEqualTo(300);
        assertThat(SignedJWT.parse(login.accessToken()).getHeader().getAlgorithm().getName()).isEqualTo("ES256");
    }

    @Test
    @Order(2)
    void k2_sinParLaAutorizacionSeRechaza() {
        String verifier = Fapi.random(48);
        Map<String, String> direct = Map.of("client_id", WalletClient.CLIENT_ID, "response_type", "code",
                "redirect_uri", WalletClient.REDIRECT_URI, "scope", WalletClient.SCOPES, "state", "s",
                "code_challenge", Fapi.challenge(verifier), "code_challenge_method", "S256");
        try {
            URI r = wallet.authorize(direct, USER, PASSWORD);
            assertThat(r.toString()).contains("error=").doesNotContain("code=");
        } catch (IllegalStateException rechazada) {
            assertThat(rechazada).hasMessageContaining("rechazad");
        }
    }

    @Test
    @Order(3)
    void k3_elTokenExigeElCodeVerifierCorrecto() {
        ECKey dpop = WalletClient.newKey();
        Pushed p = pushed(dpop);
        String code = code(p);
        assertThat(wallet.token(code, Fapi.random(48), dpop, WalletClient.ClientAuth.PRIVATE_KEY_JWT).status())
                .isEqualTo(400);
        Pushed p2 = pushed(dpop);
        assertThat(wallet.token(code(p2), null, dpop, WalletClient.ClientAuth.PRIVATE_KEY_JWT).status())
                .isEqualTo(400);
    }

    @Test
    @Order(4)
    void k4_sinPrivateKeyJwtElClienteNoSeAutentica() {
        ECKey dpop = WalletClient.newKey();
        Map<String, String> pkce = Map.of("code_challenge", Fapi.challenge(Fapi.random(48)),
                "code_challenge_method", "S256", "state", "s", "dpop_jkt", Fapi.thumbprint(dpop));
        assertThat(wallet.par(pkce, WalletClient.ClientAuth.NONE).status()).isBetween(400, 401);
        assertThat(wallet.par(pkce, WalletClient.ClientAuth.SECRET).status()).isBetween(400, 401);
    }

    @Test
    @Order(5)
    void k5_sinProofDpopNoHayToken() {
        ECKey dpop = WalletClient.newKey();
        Pushed p = pushed(dpop);
        assertThat(wallet.token(code(p), p.verifier(), null, WalletClient.ClientAuth.PRIVATE_KEY_JWT).status())
                .isEqualTo(400);
        // y con un proof de otra clave que la del dpop_jkt del PAR tampoco
        Pushed p2 = pushed(dpop);
        assertThat(wallet.token(code(p2), p2.verifier(), WalletClient.newKey(), WalletClient.ClientAuth.PRIVATE_KEY_JWT)
                .status()).isEqualTo(400);
    }

    /** Ultimo: bloquea al usuario de prueba. */
    @Test
    @Order(6)
    void k6_cincoContrasenasIncorrectasBloqueanAlUsuario() throws Exception {
        for (int i = 0; i < 5; i++) {
            WalletClient browser = freshBrowser();
            ECKey dpop = WalletClient.newKey();
            String state = Fapi.random(16);
            var par = browser.par(Map.of("code_challenge", Fapi.challenge(Fapi.random(48)),
                    "code_challenge_method", "S256", "state", state, "dpop_jkt", Fapi.thumbprint(dpop)),
                    WalletClient.ClientAuth.PRIVATE_KEY_JWT);
            String uri = requestUri(par.body());
            assertThatThrownBy(() -> browser.authorize(Map.of("client_id", WalletClient.CLIENT_ID,
                    "request_uri", uri), USER, "incorrecta-" + UUID.randomUUID()))
                    .hasMessageContaining("login rechazado");
        }
        WalletClient browser = freshBrowser();
        assertThatThrownBy(() -> browser.login(USER, PASSWORD)).as("ni con la contrasena correcta")
                .hasMessageContaining("login rechazado");
    }
}
