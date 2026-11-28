package dev.miniswitch.tls.testing;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * PKI efimera para tests de mTLS (ADR 0018): una CA de servicios y otra de terminales (ECDSA P-256) y certificados
 * con identidad SPIFFE en el SAN URI. Escribe PEM en un directorio temporal. <b>Solo tests.</b>
 */
public final class TestPki {

    public static final String TRUST_DOMAIN = "mini-switch.local";

    /** Rutas del material de un participante: lo que se le pasa en {@code switch.tls.*}. */
    /** {@code bundle}: clave + certificado en un PEM (keystore PEM de Kafka). */
    public record Material(Path cert, Path key, Path ca, Path terminalCa, Path bundle, Path crl) {

        /** Propiedades Spring {@code switch.tls.*} con TLS habilitado. */
        public Map<String, String> springProperties() {
            Map<String, String> p = new LinkedHashMap<>();
            p.put("switch.tls.enabled", "true");
            p.put("switch.tls.cert", cert.toString());
            p.put("switch.tls.key", key.toString());
            p.put("switch.tls.ca", ca.toString());
            p.put("switch.tls.terminal-ca", terminalCa.toString());
            p.put("switch.tls.crl", crl.toString());
            p.put("switch.tls.crl-reload", "200ms");
            return p;
        }

        /** Lo mismo en formato {@code clave=valor} para {@code @SpringBootTest(properties=...)}. */
        public String[] springPropertyArray() {
            return springProperties().entrySet().stream().map(e -> e.getKey() + "=" + e.getValue())
                    .toArray(String[]::new);
        }
    }

    private record Ca(KeyPair keys, X509Certificate cert, X500Name name) {
    }

    private final Path dir;
    private final Ca services;
    private final Ca terminals;
    private final AtomicLong serial = new AtomicLong(System.nanoTime());
    private final List<X509Certificate> revoked = new java.util.concurrent.CopyOnWriteArrayList<>();

    private TestPki(Path dir) {
        this.dir = dir;
        this.services = ca("mini-switch services CA (test)");
        this.terminals = ca("mini-switch terminals CA (test)");
        write("services-ca.crt", pem("CERTIFICATE", encoded(services.cert())));
        write("terminals-ca.crt", pem("CERTIFICATE", encoded(terminals.cert())));
        writeCrl(Duration.ofDays(1));
    }

    /** CRL vigente de las dos CA (un PEM con dos CRL), como el que publica scripts/revoke-terminal.sh. */
    public Path crl() {
        return dir.resolve("crl.pem");
    }

    /** Revoca el certificado del material y regenera el CRL (reemplazo atomico del archivo). */
    public synchronized void revoke(Material m) {
        try (var in = Files.newInputStream(m.cert())) {
            revoked.add((X509Certificate) java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(in));
        } catch (Exception e) {
            throw new IllegalStateException("no se pudo leer el certificado a revocar", e);
        }
        writeCrl(Duration.ofDays(1));
    }

    /** Negativo: CRL ya vencido ({@code nextUpdate} en el pasado), con las revocaciones actuales. */
    public synchronized void publishStaleCrl() {
        writeCrl(Duration.ofHours(-1));
    }

    /** Negativo: un archivo de CRL firmado por una CA ajena al switch. */
    public Path foreignCrl() {
        Ca otra = ca("otra CA");
        return write("foreign-crl.pem", pem("X509 CRL", crlDer(otra, List.of(), Duration.ofDays(1))));
    }

    private void writeCrl(Duration validity) {
        String content = pem("X509 CRL", crlDer(services, revoked, validity))
                + pem("X509 CRL", crlDer(terminals, revoked, validity));
        try {
            Files.createDirectories(dir);
            Path tmp = Files.writeString(dir.resolve("crl.pem.tmp"), content, StandardCharsets.US_ASCII);
            Files.move(tmp, crl(), java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private byte[] crlDer(Ca ca, List<X509Certificate> certs, Duration validity) {
        try {
            Instant now = Instant.now();
            Instant thisUpdate = validity.isNegative() ? now.minus(Duration.ofDays(1)) : now.minus(Duration.ofMinutes(5));
            var b = new org.bouncycastle.cert.X509v2CRLBuilder(ca.name(), Date.from(thisUpdate));
            b.setNextUpdate(Date.from(now.plus(validity)));
            for (X509Certificate c : certs) {
                if (c.getIssuerX500Principal().equals(ca.cert().getSubjectX500Principal())) {
                    b.addCRLEntry(c.getSerialNumber(), Date.from(now.minus(Duration.ofMinutes(1))),
                            org.bouncycastle.asn1.x509.CRLReason.keyCompromise);
                }
            }
            return b.build(new JcaContentSignerBuilder("SHA256withECDSA").build(ca.keys().getPrivate())).getEncoded();
        } catch (Exception e) {
            throw new IllegalStateException("no se pudo emitir el CRL de prueba", e);
        }
    }

    public static TestPki create(Path dir) {
        return new TestPki(dir);
    }

    public Path servicesCa() {
        return dir.resolve("services-ca.crt");
    }

    public Path terminalsCa() {
        return dir.resolve("terminals-ca.crt");
    }

    /** Servicio {@code svc/<name>}, valido para {@code localhost}, {@code 127.0.0.1} y {@code <name>}. */
    public Material service(String name) {
        return issue("svc-" + name, services, "svc/" + name, List.of("localhost", name), Duration.ofDays(1));
    }

    /**
     * Certificado de base de datos del servicio {@code svc/<service>} para el rol {@code role} (ADR 0018 etapa 3): SAN
     * con la identidad del servicio, CN == rol (Postgres con {@code clientcert=verify-full} exige CN == usuario).
     */
    public Material database(String service, String role) {
        return issue("db-" + service + "-" + role, services, "svc/" + service, List.of("localhost"), Duration.ofDays(1),
                role);
    }

    /** Terminal {@code terminal/<id>}, firmada por la CA de terminales. */
    public Material terminal(String id) {
        return issue("terminal-" + id, terminals, "terminal/" + id, List.of("localhost"), Duration.ofDays(1));
    }

    /** Negativo: un certificado de la CA de terminales que dice ser un servicio. */
    public Material serviceSignedByTerminalCa(String name) {
        return issue("forged-svc-" + name, terminals, "svc/" + name, List.of("localhost"), Duration.ofDays(1));
    }

    /** Negativo: identidad de servicio vencida. */
    public Material expiredService(String name) {
        return issue("expired-svc-" + name, services, "svc/" + name, List.of("localhost"), Duration.ofHours(-1));
    }

    /** Negativo: certificado de la CA de servicios sin SAN URI (sin identidad). */
    public Material serviceWithoutIdentity(String name) {
        return issue("noid-" + name, services, null, List.of("localhost", name), Duration.ofDays(1));
    }

    private Material issue(String file, Ca ca, String spiffePath, List<String> dns, Duration validity) {
        return issue(file, ca, spiffePath, dns, validity, cn(file, spiffePath));
    }

    private Material issue(String file, Ca ca, String spiffePath, List<String> dns, Duration validity, String cn) {
        try {
            KeyPair keys = keyPair();
            Instant now = Instant.now();
            Instant notBefore = validity.isNegative() ? now.minus(Duration.ofDays(2)) : now.minus(Duration.ofHours(1));
            Instant notAfter = now.plus(validity); // validez negativa = certificado ya vencido
            var b = new JcaX509v3CertificateBuilder(ca.name(), BigInteger.valueOf(serial.incrementAndGet()),
                    Date.from(notBefore), Date.from(notAfter), new X500Name("CN=" + cn),
                    keys.getPublic());
            List<GeneralName> sans = new ArrayList<>();
            if (spiffePath != null) {
                sans.add(new GeneralName(GeneralName.uniformResourceIdentifier,
                        "spiffe://" + TRUST_DOMAIN + "/" + spiffePath));
            }
            for (String d : dns) {
                sans.add(new GeneralName(GeneralName.dNSName, d));
            }
            sans.add(new GeneralName(GeneralName.iPAddress, "127.0.0.1"));
            b.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(sans.toArray(GeneralName[]::new)));
            b.addExtension(Extension.basicConstraints, true, new BasicConstraints(false));
            b.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.digitalSignature));
            b.addExtension(Extension.extendedKeyUsage, false, new ExtendedKeyUsage(
                    new KeyPurposeId[] {KeyPurposeId.id_kp_serverAuth, KeyPurposeId.id_kp_clientAuth}));
            X509Certificate cert = new JcaX509CertificateConverter().getCertificate(
                    b.build(new JcaContentSignerBuilder("SHA256withECDSA").build(ca.keys().getPrivate())));
            // Un archivo por emision (con el serial): volver a emitir la misma identidad no pisa un certificado anterior
            // (p. ej. uno revocado que un test sigue usando).
            String name = file + "-" + cert.getSerialNumber().toString(16);
            Path certPath = write(name + ".crt", pem("CERTIFICATE", cert.getEncoded()));
            Path keyPath = write(name + ".key", pem("PRIVATE KEY", keys.getPrivate().getEncoded()));
            Path bundlePath = write(name + ".bundle.pem", Files.readString(keyPath) + Files.readString(certPath));
            return new Material(certPath, keyPath, servicesCa(), terminalsCa(), bundlePath, crl());
        } catch (Exception e) {
            throw new IllegalStateException("no se pudo emitir el certificado de prueba " + file, e);
        }
    }

    /**
     * CN == nombre de la identidad (el de su SPIFFE ID), como en scripts/dev-pki.sh: Kafka solo mapea el DN, asi el
     * principal es User:<servicio>.
     */
    private static String cn(String file, String spiffePath) {
        return spiffePath == null ? file : spiffePath.substring(spiffePath.indexOf('/') + 1);
    }

    private Ca ca(String cn) {
        try {
            KeyPair keys = keyPair();
            X500Name name = new X500Name("CN=" + cn);
            Instant now = Instant.now();
            var b = new JcaX509v3CertificateBuilder(name, BigInteger.valueOf(serial.incrementAndGet()),
                    Date.from(now.minus(Duration.ofHours(1))), Date.from(now.plus(Duration.ofDays(2))), name,
                    keys.getPublic());
            b.addExtension(Extension.basicConstraints, true, new BasicConstraints(0));
            b.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.keyCertSign | KeyUsage.cRLSign));
            X509Certificate cert = new JcaX509CertificateConverter().getCertificate(
                    b.build(new JcaContentSignerBuilder("SHA256withECDSA").build(keys.getPrivate())));
            return new Ca(keys, cert, name);
        } catch (Exception e) {
            throw new IllegalStateException("no se pudo crear la CA de prueba", e);
        }
    }

    private static KeyPair keyPair() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"), new SecureRandom());
        return g.generateKeyPair();
    }

    private static byte[] encoded(X509Certificate c) {
        try {
            return c.getEncoded();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String pem(String type, byte[] der) {
        return "-----BEGIN " + type + "-----\n" + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                .encodeToString(der) + "\n-----END " + type + "-----\n";
    }

    private Path write(String name, String content) {
        try {
            Files.createDirectories(dir);
            return Files.writeString(dir.resolve(name), content, StandardCharsets.US_ASCII);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
