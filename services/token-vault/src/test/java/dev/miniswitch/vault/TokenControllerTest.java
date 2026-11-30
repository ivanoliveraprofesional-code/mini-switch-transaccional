package dev.miniswitch.vault;

import dev.miniswitch.common.pan.Pan;
import dev.miniswitch.common.pan.PanToken;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** API HTTP de la boveda: contratos, errores sin PAN, rate limit y metricas de destokenizacion. */
class TokenControllerTest {

    static final String PAN = "4111111111111111";
    static final String TOKEN = "4111119876543210";

    TokenVault vault = mock(TokenVault.class);
    SimpleMeterRegistry meters = new SimpleMeterRegistry();
    MockMvc http;

    static final dev.miniswitch.tls.spring.HttpCallers CALLERS =
            new dev.miniswitch.tls.spring.HttpCallers(dev.miniswitch.tls.spring.SwitchTls.insecure("token-vault"));

    /** Con una allowlist de destokenizacion de prueba, para ejercitar el resto de las reglas. */
    MockMvc mvc(int perSecond) {
        return MockMvcBuilders.standaloneSetup(new TokenController(vault, new VaultProperties("k1", null, null, null, perSecond),
                meters, CALLERS, java.util.Set.of(dev.miniswitch.tls.PeerIdentity.service("acquirer-gateway")))).build();
    }

    /** La configuracion real: nadie puede destokenizar por HTTP. */
    MockMvc productionMvc() {
        return MockMvcBuilders.standaloneSetup(new TokenController(vault, new VaultProperties("k1", null, null, null, 50),
                meters, CALLERS)).build();
    }

    @BeforeEach
    void setUp() {
        http = mvc(50);
    }

    double detokenizations(String caller, String outcome) {
        var c = meters.find("switch.vault.detokenize").tags("caller", caller, "outcome", outcome).counter();
        return c == null ? 0 : c.count();
    }

    @Test
    void tokenizaYDevuelveSoloElToken() throws Exception {
        when(vault.tokenize(any(Pan.class))).thenReturn(new PanToken(TOKEN));
        http.perform(post("/v1/tokens").header("X-Caller", "acquirer-gateway")
                .contentType(MediaType.APPLICATION_JSON).content("{\"pan\":\"" + PAN + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.token").value(TOKEN));
    }

    @Test
    void unPanInvalidoEsBadRequestSinEcoDelValor() throws Exception {
        String body = http.perform(post("/v1/tokens").header("X-Caller", "acquirer-gateway")
                .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"pan\":\"4111111111111112\"}"))
                .andExpect(status().isBadRequest())
                .andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain("4111111111111112");
    }

    @Test
    void destokenizaSoloConPropositoYCuentaPorLlamador() throws Exception {
        when(vault.detokenize(eq(new PanToken(TOKEN)), eq("acquirer-gateway"), anyString()))
                .thenReturn(Optional.of(Pan.of(PAN)));
        http.perform(post("/v1/detokenize").header("X-Caller", "acquirer-gateway")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + TOKEN + "\",\"purpose\":\"reverso\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pan").value(PAN));
        assertThat(detokenizations("acquirer-gateway", "found")).isEqualTo(1);

        http.perform(post("/v1/detokenize").header("X-Caller", "acquirer-gateway")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"token\":\"" + TOKEN + "\",\"purpose\":\" \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("purpose obligatorio")));
        assertThat(detokenizations("acquirer-gateway", "bad_request")).isEqualTo(1);
    }

    @Test
    void tokenDesconocidoEs404YUnLlamadorDesconocidoNoInflaLaCardinalidad() throws Exception {
        when(vault.detokenize(any(), anyString(), anyString())).thenReturn(Optional.empty());
        http.perform(post("/v1/detokenize").header("X-Caller", "acquirer-gateway")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + TOKEN + "\",\"purpose\":\"auditoria\"}"))
                .andExpect(status().isNotFound());
        assertThat(detokenizations("acquirer-gateway", "not_found")).isEqualTo(1);
        http.perform(post("/v1/detokenize").header("X-Caller", "x".repeat(200))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + TOKEN + "\",\"purpose\":\"auditoria\"}"))
                .andExpect(status().isForbidden());
        assertThat(detokenizations("other", "forbidden")).isEqualTo(1);
        assertThat(meters.find("switch.vault.detokenize").tag("caller", "x".repeat(200)).counter()).isNull();
    }

    @Test
    void elRateLimitDevuelve429() throws Exception {
        MockMvc limited = mvc(1);
        when(vault.detokenize(any(), anyString(), anyString())).thenReturn(Optional.empty());
        String body = "{\"token\":\"" + TOKEN + "\",\"purpose\":\"p\"}";
        int tooMany = 0;
        for (int i = 0; i < 5; i++) {
            int s = limited.perform(post("/v1/detokenize").header("X-Caller", "acquirer-gateway")
                    .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andReturn().getResponse().getStatus();
            if (s == 429) {
                tooMany++;
            }
        }
        assertThat(tooMany).isGreaterThanOrEqualTo(3);
        assertThat(detokenizations("acquirer-gateway", "rate_limited")).isEqualTo(tooMany);
    }

    @Test
    void elRequestNoExponeElPanEnToString() {
        assertThat(new TokenController.TokenizeRequest(PAN).toString()).doesNotContain(PAN);
    }

    @Test
    void rateLimiterReiniciaLaVentanaCadaSegundo() throws Exception {
        TokenController.RateLimiter rl = new TokenController.RateLimiter(2);
        assertThat(rl.tryAcquire()).isTrue();
        assertThat(rl.tryAcquire()).isTrue();
        assertThat(rl.tryAcquire()).isFalse();
        Thread.sleep(1_050);
        assertThat(rl.tryAcquire()).isTrue();
    }

    @Test
    void enLaConfiguracionRealNadieDestokenizaPorHttpYCadaIntentoSeCuenta() throws Exception {
        when(vault.detokenize(any(), anyString(), anyString())).thenReturn(Optional.of(Pan.of(PAN)));
        productionMvc().perform(post("/v1/detokenize").header("X-Caller", "acquirer-gateway")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + TOKEN + "\",\"purpose\":\"reverso\"}"))
                .andExpect(status().isForbidden())
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString(PAN))));
        org.mockito.Mockito.verify(vault, org.mockito.Mockito.never()).detokenize(any(), anyString(), anyString());
        assertThat(detokenizations("other", "forbidden")).isEqualTo(1);
    }

    @Test
    void soloElGatewayYElProvisionadorTokenizan() throws Exception {
        when(vault.tokenize(any(Pan.class))).thenReturn(new PanToken(TOKEN));
        String body = "{\"pan\":\"" + PAN + "\"}";
        productionMvc().perform(post("/v1/tokens").header("X-Caller", "demo-provisioner")
                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isOk());
        productionMvc().perform(post("/v1/tokens").header("X-Caller", "issuer-authorizer")
                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isForbidden());
        productionMvc().perform(post("/v1/tokens").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden());
        org.mockito.Mockito.verify(vault, org.mockito.Mockito.times(1)).tokenize(any(Pan.class));
    }
}
