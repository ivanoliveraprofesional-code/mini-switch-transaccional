package dev.miniswitch.tls.spring;

import dev.miniswitch.tls.PeerIdentity;
import jakarta.servlet.http.HttpServletRequest;

import java.security.cert.X509Certificate;
import java.util.Optional;

/**
 * Identidad del llamador de una request HTTP (ADR 0018): con TLS, la del certificado de cliente; sin TLS (modo
 * inseguro de desarrollo), el header {@code X-Caller} ({@code svc/x}, {@code terminal/x} o un nombre de servicio).
 */
public final class HttpCallers {

    public static final String INSECURE_HEADER = "X-Caller";
    private static final String CERT_ATTRIBUTE = "jakarta.servlet.request.X509Certificate";

    private final SwitchTls tls;

    public HttpCallers(SwitchTls tls) {
        this.tls = tls;
    }

    public Optional<PeerIdentity> of(HttpServletRequest request) {
        if (tls.enabled()) {
            return request.getAttribute(CERT_ATTRIBUTE) instanceof X509Certificate[] chain
                    ? tls.verifier().identify(chain)
                    : Optional.empty();
        }
        String header = request.getHeader(INSECURE_HEADER);
        if (header == null || header.isBlank()) {
            return Optional.empty();
        }
        return header.contains("/") ? PeerIdentity.fromShort(header) : safeService(header);
    }

    /** ¿El llamador es alguno de estos servicios? */
    public boolean isService(HttpServletRequest request, String... services) {
        Optional<PeerIdentity> caller = of(request);
        if (caller.isEmpty()) {
            return false;
        }
        for (String s : services) {
            if (caller.get().isService(s)) {
                return true;
            }
        }
        return false;
    }

    /** ¿El llamador es exactamente esta terminal? */
    public boolean isTerminal(HttpServletRequest request, String terminalId) {
        return of(request).map(p -> p.isTerminal(terminalId)).orElse(false);
    }

    private static Optional<PeerIdentity> safeService(String name) {
        try {
            return Optional.of(PeerIdentity.service(name));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
