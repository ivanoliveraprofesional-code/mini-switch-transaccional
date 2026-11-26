package dev.miniswitch.vault;

import dev.miniswitch.common.pan.Pan;
import dev.miniswitch.common.pan.PanToken;
import dev.miniswitch.crypto.KeyAlias;
import dev.miniswitch.hsm.HsmMock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.HexFormat;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Verificacion de PIN en el CDE (propuesta A). */
class PinControllerTest {

    static final String PAN = "4111111111111111";
    static final String TOKEN = "4111119876543210";
    final HsmMock hsm = HsmMock.withAllDevKeys();
    final TokenVault vault = mock(TokenVault.class);
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    final PinProperties props = new PinProperties("zpk/switch-issuer", "pvk/issuer-a", 1000);
    final KeyAlias tpk = KeyAlias.terminalPinKey("ATM00001");
    final KeyAlias zpk = new KeyAlias(props.zonePinKey());

    MockMvc mvc(PinProperties p) {
        return MockMvcBuilders.standaloneSetup(new PinController(vault, hsm, p, meters,
                new dev.miniswitch.tls.spring.HttpCallers(dev.miniswitch.tls.spring.SwitchTls.insecure("token-vault")))).build();
    }

    String pinBlockHex(String pin) {
        Pan pan = Pan.of(PAN);
        return HexFormat.of().formatHex(hsm.translate(hsm.encryptPinAtTerminal(pin.toCharArray(), pan, tpk), pan,
                tpk, zpk).bytes());
    }

    String pvvFor(String pin) {
        Pan pan = Pan.of(PAN);
        return hsm.generatePvv(hsm.translate(hsm.encryptPinAtTerminal(pin.toCharArray(), pan, tpk), pan, tpk, zpk),
                pan, zpk, new KeyAlias(props.pvk()), 1);
    }

    String body(String pin, String pvv) {
        return "{\"token\":\"" + TOKEN + "\",\"pinBlock\":\"" + pinBlockHex(pin) + "\",\"pvv\":\"" + pvv + "\",\"pvki\":1}";
    }

    double count(String outcome) {
        var c = meters.find("switch.vault.pin_verify").tag("outcome", outcome).counter();
        return c == null ? 0 : c.count();
    }

    @Test
    void elPinCorrectoVerificaYElIncorrectoNoSinDevolverDatos() throws Exception {
        when(vault.detokenize(eq(new PanToken(TOKEN)), eq("issuer-authorizer"), eq("pin-verify")))
                .thenReturn(Optional.of(Pan.of(PAN)));
        String pvv = pvvFor("1234");
        String ok = mvc(props).perform(post("/v1/pin/verify").header("X-Caller", "issuer-authorizer")
                        .contentType(MediaType.APPLICATION_JSON).content(body("1234", pvv)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.verified").value(true))
                .andReturn().getResponse().getContentAsString();
        assertThat(ok).doesNotContain(PAN).doesNotContain("1234");
        mvc(props).perform(post("/v1/pin/verify").header("X-Caller", "issuer-authorizer")
                        .contentType(MediaType.APPLICATION_JSON).content(body("9999", pvv)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.verified").value(false));
        assertThat(count("match")).isEqualTo(1);
        assertThat(count("mismatch")).isEqualTo(1);
    }

    @Test
    void soloElEmisorPuedeVerificarYNiSiquieraSeDestokeniza() throws Exception {
        mvc(props).perform(post("/v1/pin/verify").header("X-Caller", "acquirer-gateway")
                        .contentType(MediaType.APPLICATION_JSON).content(body("1234", "0000")))
                .andExpect(status().isForbidden());
        verify(vault, never()).detokenize(any(), any(), any());
        assertThat(count("forbidden")).isEqualTo(1);
    }

    @Test
    void tokenDesconocidoEntradaInvalidaYRateLimit() throws Exception {
        when(vault.detokenize(any(), any(), any())).thenReturn(Optional.empty());
        mvc(props).perform(post("/v1/pin/verify").header("X-Caller", "issuer-authorizer")
                        .contentType(MediaType.APPLICATION_JSON).content(body("1234", "0000")))
                .andExpect(status().isNotFound());
        mvc(props).perform(post("/v1/pin/verify").header("X-Caller", "issuer-authorizer")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + TOKEN + "\",\"pinBlock\":\"zz\",\"pvv\":\"0000\",\"pvki\":1}"))
                .andExpect(status().isBadRequest());
        MockMvc limited = mvc(new PinProperties("zpk/switch-issuer", "pvk/issuer-a", 1));
        int tooMany = 0;
        for (int i = 0; i < 5; i++) {
            int s = limited.perform(post("/v1/pin/verify").header("X-Caller", "issuer-authorizer")
                    .contentType(MediaType.APPLICATION_JSON).content(body("1234", "0000")))
                    .andReturn().getResponse().getStatus();
            tooMany += s == 429 ? 1 : 0;
        }
        assertThat(tooMany).isGreaterThanOrEqualTo(3);
        assertThat(new PinController.VerifyRequest(TOKEN, "abcd", "1234", 1).toString()).doesNotContain("1234");
    }
}
