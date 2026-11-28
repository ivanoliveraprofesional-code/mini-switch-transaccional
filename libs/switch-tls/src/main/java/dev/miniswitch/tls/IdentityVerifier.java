package dev.miniswitch.tls;

import java.security.GeneralSecurityException;
import java.security.cert.Certificate;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * Resuelve la identidad de un par a partir de la cadena que presento en el handshake (ADR 0018).
 *
 * <p>TLS ya valido la cadena contra el truststore. Aca se agrega la regla que TLS no conoce: la identidad tiene que
 * venir firmada por la CA de su tipo. Un certificado de la CA de terminales que diga {@code svc/...} (o al reves) no
 * tiene identidad. Las CA emiten los certificados directamente (sin intermedias), asi que se verifica la firma de la
 * hoja con la clave publica de la CA.
 */
public final class IdentityVerifier {

    private static final int SAN_URI = 6;

    private final X509Certificate serviceCa;
    private final X509Certificate terminalCa;
    private final RevocationList revocation;

    public IdentityVerifier(X509Certificate serviceCa, X509Certificate terminalCa) {
        this(serviceCa, terminalCa, null);
    }

    /** Con {@code revocation}: un certificado revocado no tiene identidad (ADR 0018, etapa 3). */
    public IdentityVerifier(X509Certificate serviceCa, X509Certificate terminalCa, RevocationList revocation) {
        if (serviceCa == null) {
            throw new IllegalArgumentException("falta la CA de servicios");
        }
        this.serviceCa = serviceCa;
        this.terminalCa = terminalCa;
        this.revocation = revocation;
    }

    public Optional<PeerIdentity> identify(Certificate[] chain) {
        if (chain == null || chain.length == 0 || !(chain[0] instanceof X509Certificate leaf)) {
            return Optional.empty();
        }
        Optional<PeerIdentity> claimed = sanIdentity(leaf);
        if (claimed.isEmpty()) {
            return Optional.empty();
        }
        X509Certificate ca = claimed.get().kind() == PeerIdentity.Kind.SERVICE ? serviceCa : terminalCa;
        if (ca == null) {
            return Optional.empty();
        }
        try {
            leaf.checkValidity();
            leaf.verify(ca.getPublicKey());
            if (revocation != null && revocation.isRevoked(leaf)) {
                return Optional.empty();
            }
            return claimed;
        } catch (GeneralSecurityException e) {
            return Optional.empty();
        }
    }

    /** Exactamente un SAN URI de este dominio de confianza; cero o mas de uno es "sin identidad". */
    static Optional<PeerIdentity> sanIdentity(X509Certificate leaf) {
        Collection<List<?>> sans;
        try {
            sans = leaf.getSubjectAlternativeNames();
        } catch (CertificateParsingException e) {
            return Optional.empty();
        }
        if (sans == null) {
            return Optional.empty();
        }
        Optional<PeerIdentity> found = Optional.empty();
        for (List<?> san : sans) {
            if (san.size() == 2 && Integer.valueOf(SAN_URI).equals(san.get(0)) && san.get(1) instanceof String uri
                    && uri.startsWith("spiffe://")) {
                if (found.isPresent()) {
                    return Optional.empty();
                }
                found = PeerIdentity.fromUri(uri);
                if (found.isEmpty()) {
                    return Optional.empty();
                }
            }
        }
        return found;
    }
}
