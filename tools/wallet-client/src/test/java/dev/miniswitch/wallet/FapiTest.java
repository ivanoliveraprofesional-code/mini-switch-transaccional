package dev.miniswitch.wallet;

import com.nimbusds.jose.crypto.ECDSAVerifier;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Las piezas del flujo FAPI 2.0 sin red (ADR 0019). */
class FapiTest {

    static final String ISS = "https://localhost:8443/realms/mini-switch";
    static final String CB = WalletClient.REDIRECT_URI;

    @Test
    void pkceS256ComoElEjemploDeLaRfc7636() {
        assertThat(Fapi.challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"))
                .isEqualTo("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM");
        assertThat(Fapi.random(32)).hasSize(43).doesNotContain("=", "+", "/");
    }

    @Test
    void laAsercionDelClienteYElProofVanFirmadosConSuClave() throws Exception {
        ECKey client = WalletClient.newKey();
        SignedJWT a = SignedJWT.parse(Fapi.clientAssertion(client, "wallet-app", ISS));
        assertThat(a.verify(new ECDSAVerifier(client.toPublicJWK()))).isTrue();
        assertThat(a.getJWTClaimsSet().getIssuer()).isEqualTo("wallet-app");
        assertThat(a.getJWTClaimsSet().getSubject()).isEqualTo("wallet-app");
        assertThat(a.getJWTClaimsSet().getAudience()).containsExactly(ISS);
        assertThat(a.getJWTClaimsSet().getJWTID()).isNotBlank();

        ECKey dpop = WalletClient.newKey();
        SignedJWT p = SignedJWT.parse(Fapi.proof(dpop, "POST", "https://x/v1", "token"));
        assertThat(p.getHeader().getType().getType()).isEqualTo("dpop+jwt");
        assertThat(p.getHeader().getJWK().toPublicJWK()).isEqualTo(dpop.toPublicJWK());
        assertThat(p.verify(new ECDSAVerifier(dpop.toPublicJWK()))).isTrue();
        assertThat(p.getJWTClaimsSet().getStringClaim("htm")).isEqualTo("POST");
        assertThat(p.getJWTClaimsSet().getStringClaim("ath")).isEqualTo(
                java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(Fapi.sha256("token")));
        assertThat(SignedJWT.parse(Fapi.proof(dpop, "GET", "https://x", null)).getJWTClaimsSet()
                .getClaim("ath")).isNull();
        assertThat(Fapi.thumbprint(dpop)).isEqualTo(dpop.computeThumbprint().toString());
    }

    @Test
    void elFormularioDeLoginSeEncuentraYSeDesescapa() {
        String html = "<html><form id=\"kc-form-login\" class=\"x\" action=\"https://kc/login?a=1&amp;b=2\" "
                + "method=\"post\"></form></html>";
        assertThat(Fapi.loginAction(html)).isEqualTo("https://kc/login?a=1&b=2");
        assertThatThrownBy(() -> Fapi.loginAction("<html>error</html>")).isInstanceOf(IllegalStateException.class);
        assertThat(Fapi.form(Map.of("a b", "c&d"))).isEqualTo("a+b=c%26d");
    }

    @Test
    void elCodeSoloSeAceptaConNuestraRedirectNuestroStateYElIssDelRealm() {
        String iss = java.net.URLEncoder.encode(ISS, java.nio.charset.StandardCharsets.UTF_8);
        assertThat(Fapi.code(URI.create(CB + "?state=s1&iss=" + iss + "&code=abc"), CB, "s1", ISS)).isEqualTo("abc");
        assertThatThrownBy(() -> Fapi.code(URI.create("https://otra/cb?code=abc"), CB, "s1", ISS))
                .hasMessageContaining("redirect");
        assertThatThrownBy(() -> Fapi.code(URI.create(CB + "?state=otro&iss=" + iss + "&code=abc"), CB, "s1", ISS))
                .hasMessageContaining("state");
        assertThatThrownBy(() -> Fapi.code(URI.create(CB + "?state=s1&iss=https%3A%2F%2Fmal&code=abc"), CB, "s1",
                ISS)).hasMessageContaining("iss");
        assertThatThrownBy(() -> Fapi.code(URI.create(CB + "?error=access_denied&state=s1"), CB, "s1", ISS))
                .hasMessageContaining("access_denied");
        assertThatThrownBy(() -> Fapi.code(URI.create(CB + "?state=s1&iss=" + iss), CB, "s1", ISS))
                .hasMessageContaining("code");
        assertThat(Fapi.query(URI.create("https://x"))).isEmpty();
        assertThat(Fapi.query(URI.create("https://x?flag"))).containsEntry("flag", "");
    }

    @Test
    void losClaimsDelTokenSeLeenYUnTokenQueNoEsJwtSeRechaza() {
        String jwt = "e30." + java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"wallet_id\":\"W-1\"}".getBytes()) + ".sig";
        assertThat(WalletClient.claims(jwt).path("wallet_id").asString()).isEqualTo("W-1");
        assertThatThrownBy(() -> WalletClient.claims("opaco")).isInstanceOf(IllegalStateException.class);
    }
}
