package dev.miniswitch.tls;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Identidad de un par autenticado por mTLS (ADR 0018), tomada del SAN URI del certificado con formato SPIFFE:
 * {@code spiffe://mini-switch.local/svc/<servicio>} o {@code spiffe://mini-switch.local/terminal/<id>}.
 * El CN no se usa para autorizar.
 */
public record PeerIdentity(Kind kind, String name) {

    public enum Kind { SERVICE, TERMINAL }

    public static final String TRUST_DOMAIN = "mini-switch.local";

    private static final Pattern NAME_PATTERN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9-]{0,62}");
    private static final Pattern URI = Pattern.compile(
            "spiffe://" + Pattern.quote(TRUST_DOMAIN) + "/(svc|terminal)/(" + NAME_PATTERN.pattern() + ")");

    public PeerIdentity {
        if (kind == null || name == null || !NAME_PATTERN.matcher(name).matches()) {
            throw new IllegalArgumentException("identidad invalida");
        }
    }

    public static PeerIdentity service(String name) {
        return new PeerIdentity(Kind.SERVICE, name);
    }

    public static PeerIdentity terminal(String id) {
        return new PeerIdentity(Kind.TERMINAL, id);
    }

    /** Parsea un SAN URI; vacio si no es una identidad de este dominio de confianza. */
    public static Optional<PeerIdentity> fromUri(String uri) {
        if (uri == null) {
            return Optional.empty();
        }
        Matcher m = URI.matcher(uri);
        if (!m.matches()) {
            return Optional.empty();
        }
        return Optional.of(new PeerIdentity("svc".equals(m.group(1)) ? Kind.SERVICE : Kind.TERMINAL, m.group(2)));
    }

    /** {@code svc/<nombre>} o {@code terminal/<id>}: la forma corta que se usa en logs, metricas y allowlists. */
    public static Optional<PeerIdentity> fromShort(String value) {
        if (value == null) {
            return Optional.empty();
        }
        return fromUri("spiffe://" + TRUST_DOMAIN + "/" + value);
    }

    public boolean isService(String serviceName) {
        return kind == Kind.SERVICE && name.equals(serviceName);
    }

    public boolean isTerminal(String terminalId) {
        return kind == Kind.TERMINAL && name.equals(terminalId);
    }

    public String uri() {
        return "spiffe://" + TRUST_DOMAIN + "/" + shortForm();
    }

    public String shortForm() {
        return (kind == Kind.SERVICE ? "svc/" : "terminal/") + name;
    }

    @Override
    public String toString() {
        return shortForm();
    }
}
