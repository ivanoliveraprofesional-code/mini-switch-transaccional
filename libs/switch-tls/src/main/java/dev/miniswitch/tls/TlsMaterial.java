package dev.miniswitch.tls;

import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Material de mTLS de un servicio (ADR 0018), leido de archivos PEM montados como secreto: certificado propio (con su
 * cadena), clave privada PKCS#8 y las CA de servicios y de terminales.
 *
 * <p>Los mensajes de error nunca incluyen el contenido de los archivos (es material de claves).
 */
public final class TlsMaterial {

    /** Solo TLS 1.3 (ADR 0018). */
    public static final String PROTOCOL = "TLSv1.3";

    /** A que CA se le cree del otro lado de la conexion. */
    public enum Trust { SERVICES, TERMINALS, SERVICES_AND_TERMINALS }

    private static final Pattern PRIVATE_KEY = Pattern.compile(
            "-----BEGIN PRIVATE KEY-----([A-Za-z0-9+/=\\s]+)-----END PRIVATE KEY-----");

    private final PrivateKey key;
    private final X509Certificate[] chain;
    private final X509Certificate serviceCa;
    private final X509Certificate terminalCa;
    /** Clave del keystore efimero en memoria: aleatoria por instancia, nunca sale del proceso ni se persiste. */
    private final char[] storePassword = randomPassword();
    /** CRL de las CA del switch (ADR 0018, etapa 3); {@code null} = sin revocacion (solo tests y desarrollo). */
    private volatile RevocationList revocation;

    private TlsMaterial(PrivateKey key, X509Certificate[] chain, X509Certificate serviceCa, X509Certificate terminalCa) {
        this.key = key;
        this.chain = chain;
        this.serviceCa = serviceCa;
        this.terminalCa = terminalCa;
    }

    /** {@code terminalCa} es opcional: solo lo necesitan los servicios que atienden terminales. */
    public static TlsMaterial load(Path cert, Path key, Path serviceCa, Path terminalCa) {
        List<X509Certificate> certs = readCertificates(cert, "certificado");
        X509Certificate sca = single(readCertificates(serviceCa, "CA de servicios"), "CA de servicios");
        X509Certificate tca = terminalCa == null ? null
                : single(readCertificates(terminalCa, "CA de terminales"), "CA de terminales");
        return new TlsMaterial(readPrivateKey(key), certs.toArray(X509Certificate[]::new), sca, tca);
    }

    public X509Certificate certificate() {
        return chain[0];
    }

    /**
     * Aplica el CRL a todo lo que se arme despues con este material: los trust managers rechazan el handshake de un
     * certificado revocado y el {@link #verifier()} deja sin identidad al par revocado (chequeo por mensaje o request,
     * asi una conexion ya abierta no sobrevive a la revocacion).
     */
    public TlsMaterial withRevocation(RevocationList crl) {
        this.revocation = crl;
        return this;
    }

    public java.util.Optional<RevocationList> revocation() {
        return java.util.Optional.ofNullable(revocation);
    }

    /** Las CA del switch (las que pueden firmar un CRL). */
    public List<X509Certificate> authorities() {
        return terminalCa == null ? List.of(serviceCa) : List.of(serviceCa, terminalCa);
    }

    public IdentityVerifier verifier() {
        return new IdentityVerifier(serviceCa, terminalCa, revocation);
    }

    public KeyManagerFactory keyManagerFactory() {
        try {
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(keyStore(), storePassword);
            return kmf;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("no se pudo armar el key manager de TLS", e);
        }
    }

    public TrustManagerFactory trustManagerFactory(Trust trust) {
        try {
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(trustStore(trust));
            return tmf;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("no se pudo armar el trust manager de TLS", e);
        }
    }

    public KeyManager[] keyManagers() {
        return keyManagerFactory().getKeyManagers();
    }

    public TrustManager[] trustManagers(Trust trust) {
        TrustManager[] tms = trustManagerFactory(trust).getTrustManagers();
        RevocationList crl = revocation;
        if (crl == null) {
            return tms;
        }
        for (int i = 0; i < tms.length; i++) {
            if (tms[i] instanceof javax.net.ssl.X509ExtendedTrustManager x) {
                tms[i] = new RevocationTrustManager(x, crl);
            }
        }
        return tms;
    }

    public SSLContext sslContext(Trust trust) {
        try {
            SSLContext ctx = SSLContext.getInstance(PROTOCOL);
            ctx.init(keyManagers(), trustManagers(trust), new SecureRandom());
            return ctx;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("no se pudo armar el contexto TLS", e);
        }
    }

    /** Keystore efimero en memoria con la clave y la cadena propias (para APIs que piden un KeyStore). */
    public KeyStore keyStore() {
        try {
            KeyStore ks = KeyStore.getInstance("PKCS12");
            ks.load(null, null);
            ks.setKeyEntry("switch", key, storePassword, chain);
            return ks;
        } catch (GeneralSecurityException | IOException e) {
            throw new IllegalStateException("no se pudo armar el keystore de TLS", e);
        }
    }

    /** Para APIs que piden la clave del keystore de {@link #keyStore()} (p. ej. un SslBundle de Spring). */
    public String keyStorePassword() {
        return new String(storePassword);
    }

    private static final SecureRandom RANDOM = new SecureRandom();

    private static char[] randomPassword() {
        byte[] b = new byte[24];
        RANDOM.nextBytes(b);
        return java.util.Base64.getEncoder().withoutPadding().encodeToString(b).toCharArray();
    }

    public KeyStore trustStore(Trust trust) {
        try {
            KeyStore ts = KeyStore.getInstance("PKCS12");
            ts.load(null, null);
            if (trust != Trust.TERMINALS) {
                ts.setCertificateEntry("services-ca", serviceCa);
            }
            if (trust != Trust.SERVICES) {
                if (terminalCa == null) {
                    throw new IllegalStateException("se pidio confiar en terminales y falta la CA de terminales");
                }
                ts.setCertificateEntry("terminals-ca", terminalCa);
            }
            return ts;
        } catch (GeneralSecurityException | IOException e) {
            throw new IllegalStateException("no se pudo armar el truststore de TLS", e);
        }
    }

    private static List<X509Certificate> readCertificates(Path path, String what) {
        try (var in = Files.newInputStream(path)) {
            Collection<? extends Certificate> certs = CertificateFactory.getInstance("X.509").generateCertificates(in);
            List<X509Certificate> out = new ArrayList<>();
            for (Certificate c : certs) {
                out.add((X509Certificate) c);
            }
            if (out.isEmpty()) {
                throw new IllegalStateException("el archivo de " + what + " no tiene certificados");
            }
            return out;
        } catch (IOException e) {
            throw new UncheckedIOException("no se pudo leer el archivo de " + what, e);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("el archivo de " + what + " no es un PEM X.509 valido", e);
        }
    }

    private static X509Certificate single(List<X509Certificate> certs, String what) {
        if (certs.size() != 1) {
            throw new IllegalStateException("el archivo de " + what + " debe tener exactamente un certificado");
        }
        return certs.get(0);
    }

    private static PrivateKey readPrivateKey(Path path) {
        String pem;
        try {
            pem = Files.readString(path, StandardCharsets.US_ASCII);
        } catch (IOException e) {
            throw new UncheckedIOException("no se pudo leer la clave privada de TLS", e);
        }
        Matcher m = PRIVATE_KEY.matcher(pem);
        if (!m.find()) {
            throw new IllegalStateException("la clave privada de TLS tiene que ser PKCS#8 PEM (BEGIN PRIVATE KEY)");
        }
        byte[] der = Base64.getMimeDecoder().decode(m.group(1));
        for (String algorithm : List.of("EC", "RSA")) {
            try {
                return KeyFactory.getInstance(algorithm).generatePrivate(new PKCS8EncodedKeySpec(der));
            } catch (GeneralSecurityException ignored) {
                // se prueba el siguiente algoritmo
            }
        }
        throw new IllegalStateException("la clave privada de TLS no es EC ni RSA");
    }
}
