package dev.miniswitch.qr.adapter.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * qr-service detras del ALB (M6, ADR 0035), solo para la API de la wallet. {@code X-Forwarded-For},
 * {@code X-Forwarded-Proto} y {@code X-Forwarded-Port} valen <b>solo</b> si la conexion viene de un proxy de confianza
 * ({@code qr.trusted-proxies}, CIDR; vacio = ninguno). Con eso:
 * <ul>
 *   <li>la IP del rate limiting (ADR 0034) es la del cliente: la primera de {@code X-Forwarded-For} desde la derecha
 *       que no es un proxy de confianza (lo de la izquierda lo escribe el cliente y no vale);</li>
 *   <li>la URL del pedido (el {@code htu} del proof DPoP, RFC 9449) es la publica: esquema y puerto del ALB. El host
 *       es el {@code Host} que el ALB conserva; {@code X-Forwarded-Host} se ignora (el ALB no lo manda).</li>
 * </ul>
 * Sin proxy de confianza, los headers no cambian nada: un cliente no puede elegir su IP ni su {@code htu}.
 */
public final class TrustedProxyFilter extends OncePerRequestFilter {

    private static final Pattern IP_LITERAL = Pattern.compile("[0-9A-Fa-f:.]{2,45}");
    private final List<Cidr> trusted;

    public TrustedProxyFilter(List<String> cidrs) {
        this.trusted = cidrs == null ? List.of()
                : cidrs.stream().filter(c -> c != null && !c.isBlank()).map(Cidr::parse).toList();
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return trusted.isEmpty() || !request.getRequestURI().startsWith("/v1/wallets/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        if (!isTrusted(req.getRemoteAddr())) {
            chain.doFilter(req, res);
            return;
        }
        String client = clientIp(req.getHeaders("X-Forwarded-For"));
        String proto = req.getHeader("X-Forwarded-Proto");
        Integer port = parsePort(req.getHeader("X-Forwarded-Port"));
        if (proto != null && !proto.equals("https") && !proto.equals("http")) {
            proto = null;
        }
        chain.doFilter(new Forwarded(req, client, proto, port), res);
    }

    boolean isTrusted(String ip) {
        InetAddress a = literal(ip);
        return a != null && trusted.stream().anyMatch(c -> c.contains(a));
    }

    /** De derecha a izquierda: la primera que no es un proxy de confianza. Algo invalido corta (no se sigue). */
    String clientIp(java.util.Enumeration<String> headers) {
        List<String> hops = new ArrayList<>();
        while (headers != null && headers.hasMoreElements()) {
            for (String h : headers.nextElement().split(",")) {
                hops.add(h.trim());
            }
        }
        String last = null;
        for (int i = hops.size() - 1; i >= 0; i--) {
            InetAddress a = literal(hops.get(i));
            if (a == null) {
                return last;
            }
            last = a.getHostAddress();
            if (trusted.stream().noneMatch(c -> c.contains(a))) {
                return last;
            }
        }
        return last;
    }

    private static Integer parsePort(String p) {
        if (p == null || !p.matches("\\d{1,5}")) {
            return null;
        }
        int n = Integer.parseInt(p);
        return n >= 1 && n <= 65535 ? n : null;
    }

    /** Solo literales IP: nunca resuelve DNS. */
    static InetAddress literal(String s) {
        if (s == null || !IP_LITERAL.matcher(s).matches()) {
            return null;
        }
        try {
            return InetAddress.getByName(s);
        } catch (UnknownHostException e) {
            return null;
        }
    }

    /** Red de confianza; {@link InetAddress} (no un byte[]) para que el record compare por contenido. */
    record Cidr(InetAddress network, int bits) {
        static Cidr parse(String s) {
            String[] parts = s.trim().split("/", 2);
            InetAddress a = literal(parts[0]);
            if (a == null) {
                throw new IllegalArgumentException("proxy de confianza invalido: " + s);
            }
            int max = a.getAddress().length * 8;
            int bits = parts.length == 2 ? Integer.parseInt(parts[1]) : max;
            if (bits < 0 || bits > max) {
                throw new IllegalArgumentException("prefijo invalido: " + s);
            }
            return new Cidr(a, bits);
        }

        boolean contains(InetAddress a) {
            byte[] b = a.getAddress();
            byte[] net = network.getAddress();
            if (b.length != net.length) {
                return false;
            }
            int full = bits / 8;
            for (int i = 0; i < full; i++) {
                if (b[i] != net[i]) {
                    return false;
                }
            }
            int rest = bits % 8;
            if (rest == 0) {
                return true;
            }
            int mask = (0xFF << (8 - rest)) & 0xFF;
            return (b[full] & mask) == (net[full] & mask);
        }
    }

    static final class Forwarded extends HttpServletRequestWrapper {
        private final String client;
        private final String proto;
        private final Integer port;

        Forwarded(HttpServletRequest req, String client, String proto, Integer port) {
            super(req);
            this.client = client;
            this.proto = proto;
            this.port = port;
        }

        @Override
        public String getRemoteAddr() {
            return client != null ? client : super.getRemoteAddr();
        }

        @Override
        public String getRemoteHost() {
            return getRemoteAddr();
        }

        @Override
        public String getScheme() {
            return proto != null ? proto : super.getScheme();
        }

        @Override
        public boolean isSecure() {
            return proto != null ? proto.equals("https") : super.isSecure();
        }

        @Override
        public int getServerPort() {
            if (port != null) {
                return port;
            }
            return proto != null ? (proto.equals("https") ? 443 : 80) : super.getServerPort();
        }

        @Override
        public StringBuffer getRequestURL() {
            String scheme = getScheme();
            int p = getServerPort();
            StringBuffer url = new StringBuffer(scheme).append("://").append(getServerName());
            if (!(scheme.equals("https") && p == 443) && !(scheme.equals("http") && p == 80)) {
                url.append(':').append(p);
            }
            return url.append(getRequestURI());
        }
    }
}
