package dev.miniswitch.qr.adapter.web;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Spec M6-aws A8/A9 (unidad): X-Forwarded-* solo desde un proxy de confianza. */
class TrustedProxyFilterTest {

    static MockHttpServletRequest pedido(String desde) {
        MockHttpServletRequest r = new MockHttpServletRequest("POST", "/v1/wallets/W1/qr/withdrawals");
        r.setRemoteAddr(desde);
        r.setScheme("https");
        r.setServerName("qr-service");
        r.setServerPort(8092);
        r.addHeader("X-Forwarded-For", "198.51.100.9, 203.0.113.7");
        r.addHeader("X-Forwarded-Proto", "https");
        r.addHeader("X-Forwarded-Port", "443");
        return r;
    }

    static HttpServletRequest pasar(TrustedProxyFilter f, MockHttpServletRequest r) throws Exception {
        AtomicReference<HttpServletRequest> visto = new AtomicReference<>();
        f.doFilter(r, new MockHttpServletResponse(), new MockFilterChain() {
            @Override
            public void doFilter(jakarta.servlet.ServletRequest req, jakarta.servlet.ServletResponse res) {
                visto.set((HttpServletRequest) req);
            }
        });
        return visto.get();
    }

    @Test
    void a8_sinProxyDeConfianzaLosHeadersNoCambianNada() throws Exception {
        for (TrustedProxyFilter f : List.of(new TrustedProxyFilter(List.of()), new TrustedProxyFilter(List.of("")),
                new TrustedProxyFilter(List.of("10.0.1.0/24")))) {
            HttpServletRequest r = pasar(f, pedido("192.0.2.50"));
            assertThat(r.getRemoteAddr()).isEqualTo("192.0.2.50");
            assertThat(r.getRequestURL()).hasToString("https://qr-service:8092/v1/wallets/W1/qr/withdrawals");
        }
    }

    @Test
    void a9_desdeElAlbLaIpEsLaDelClienteYLaUrlLaPublica() throws Exception {
        var f = new TrustedProxyFilter(List.of("10.0.1.0/24", "10.0.2.0/24"));
        HttpServletRequest r = pasar(f, pedido("10.0.1.17"));
        // la de mas a la derecha que no es proxy: 203.0.113.7; 198.51.100.9 lo escribio el cliente y no vale
        assertThat(r.getRemoteAddr()).isEqualTo("203.0.113.7");
        assertThat(r.getRemoteHost()).isEqualTo("203.0.113.7");
        assertThat(r.getRequestURL()).hasToString("https://qr-service/v1/wallets/W1/qr/withdrawals");
        assertThat(r.isSecure()).isTrue();
        assertThat(r.getServerPort()).isEqualTo(443);
    }

    @Test
    void seSaltanLosProxiesEncadenadosYSeCortaEnLoInvalido() {
        var f = new TrustedProxyFilter(List.of("10.0.0.0/16", "fd00::/8"));
        assertThat(f.clientIp(java.util.Collections.enumeration(List.of("203.0.113.7, 10.0.5.1", "10.0.1.2"))))
                .isEqualTo("203.0.113.7");
        assertThat(f.clientIp(java.util.Collections.enumeration(List.of("fd00::1")))).isEqualTo("fd00:0:0:0:0:0:0:1");
        // un valor que no es una IP corta: queda el ultimo proxy, no se adivina mas a la izquierda
        assertThat(f.clientIp(java.util.Collections.enumeration(List.of("1.2.3.4, evil.example, 10.0.0.9"))))
                .isEqualTo("10.0.0.9");
        assertThat(f.clientIp(java.util.Collections.enumeration(List.of("2001:db8::5")))).isEqualTo("2001:db8:0:0:0:0:0:5");
        assertThat(f.clientIp(null)).isNull();
        assertThat(f.isTrusted("10.0.255.255")).isTrue();
        assertThat(f.isTrusted("10.1.0.0")).isFalse();
        assertThat(f.isTrusted("localhost")).as("nunca resuelve nombres").isFalse();
        assertThat(f.isTrusted("::ffff:10.0.0.1")).as("IPv4 mapeada se compara como IPv4").isTrue();
    }

    @Test
    void headersInvalidosSeIgnoranYOtrasRutasNoSeTocan() throws Exception {
        var f = new TrustedProxyFilter(List.of("10.0.1.0/24"));
        MockHttpServletRequest r = new MockHttpServletRequest("GET", "/v1/wallets/W1/qr/sessions/x");
        r.setRemoteAddr("10.0.1.17");
        r.setScheme("http");
        r.setServerName("qr-service");
        r.setServerPort(8092);
        r.addHeader("X-Forwarded-Proto", "gopher");
        r.addHeader("X-Forwarded-Port", "99999");
        HttpServletRequest v = pasar(f, r);
        assertThat(v.getRemoteAddr()).isEqualTo("10.0.1.17");
        assertThat(v.getRequestURL()).hasToString("http://qr-service:8092/v1/wallets/W1/qr/sessions/x");

        MockHttpServletRequest terminal = pedido("10.0.1.17");
        terminal.setRequestURI("/v1/terminals/ATM00001/qr/scan");
        assertThat(pasar(f, terminal).getRemoteAddr()).isEqualTo("10.0.1.17");

        MockHttpServletRequest http = pedido("10.0.1.17");
        http.removeHeader("X-Forwarded-Port");
        http.removeHeader("X-Forwarded-Proto");
        http.addHeader("X-Forwarded-Proto", "http");
        assertThat(pasar(f, http).getRequestURL()).hasToString("http://qr-service/v1/wallets/W1/qr/withdrawals");
    }

    @Test
    void unaListaDeProxiesInvalidaNoArranca() {
        assertThatThrownBy(() -> new TrustedProxyFilter(List.of("alb.internal/24")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TrustedProxyFilter(List.of("10.0.0.0/33")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
