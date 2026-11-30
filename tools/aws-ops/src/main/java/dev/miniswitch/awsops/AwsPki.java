package dev.miniswitch.awsops;

import dev.miniswitch.aws.AwsClients;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.pkcs.jcajce.JcaPKCS10CertificationRequestBuilder;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.acmpca.AcmPcaClient;
import software.amazon.awssdk.services.acmpca.model.GeneralName;
import software.amazon.awssdk.services.acmpca.model.RevocationReason;
import software.amazon.awssdk.services.acmpca.model.SigningAlgorithm;
import software.amazon.awssdk.services.acmpca.model.ValidityPeriodType;
import software.amazon.awssdk.services.s3.S3Client;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Certificados mTLS (ADR 0018) emitidos por ACM Private CA (M6, ADR 0035). Mismo resultado que
 * {@code scripts/dev-pki.sh}: un directorio por identidad con {@code cert.pem}, {@code key.pem} (+ {@code key.pk8} y
 * {@code bundle.pem}), {@code ca.pem} y {@code terminal-ca.pem}, y el CRL de las dos CA. Las identidades SPIFFE no
 * cambian, asi que {@code switch-tls} no cambia.
 *
 * <p>La clave privada se genera aca y nunca viaja: a la CA solo va el CSR. Los nombres (SAN URI SPIFFE, DNS, IP) los
 * pone la plantilla {@code EndEntityCertificate_APIPassthrough/V1}; la CA ignora los del CSR.
 */
public final class AwsPki {

    static final String TEMPLATE = "arn:aws:acm-pca:::template/EndEntityCertificate_APIPassthrough/V1";
    static final String DOMAIN = "mini-switch.local";

    private final AcmPcaClient pca;
    private final S3Client s3;

    public AwsPki(AcmPcaClient pca, S3Client s3) {
        this.pca = pca;
        this.s3 = s3;
    }

    public static AwsPki of(AwsClients clients) {
        return new AwsPki(clients.configure(AcmPcaClient.builder()).build(), clients.s3());
    }

    /** Certificado emitido: clave (local) y certificado (de la CA). */
    public record Issued(KeyPair key, String certPem) {
        public X509Certificate certificate() {
            return parse(certPem);
        }
    }

    /**
     * Emite una hoja {@code spiffe://mini-switch.local/<spiffePath>} con CN {@code cn} (CN == rol para las bases),
     * los DNS dados y 127.0.0.1, EKU servidor + cliente, por {@code days} dias.
     */
    public Issued issue(String caArn, String spiffePath, String cn, List<String> dns, int days) {
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
            g.initialize(new ECGenParameterSpec("secp256r1"));
            KeyPair kp = g.generateKeyPair();
            var csr = new JcaPKCS10CertificationRequestBuilder(new X500Name("CN=" + cn), kp.getPublic())
                    .build(new JcaContentSignerBuilder("SHA256withECDSA").build(kp.getPrivate()));
            String csrPem = pem("CERTIFICATE REQUEST", csr.getEncoded());
            List<GeneralName> sans = new ArrayList<>();
            sans.add(GeneralName.builder().uniformResourceIdentifier("spiffe://" + DOMAIN + "/" + spiffePath).build());
            dns.forEach(d -> sans.add(GeneralName.builder().dnsName(d).build()));
            sans.add(GeneralName.builder().ipAddress("127.0.0.1").build());
            String arn = pca.issueCertificate(r -> r.certificateAuthorityArn(caArn)
                    .csr(SdkBytes.fromString(csrPem, StandardCharsets.US_ASCII))
                    .signingAlgorithm(SigningAlgorithm.SHA256_WITHECDSA).templateArn(TEMPLATE)
                    .validity(v -> v.type(ValidityPeriodType.DAYS).value((long) days))
                    .apiPassthrough(a -> a.extensions(e -> e.subjectAlternativeNames(sans))))
                    .certificateArn();
            pca.waiter().waitUntilCertificateIssued(r -> r.certificateAuthorityArn(caArn).certificateArn(arn));
            String cert = pca.getCertificate(r -> r.certificateAuthorityArn(caArn).certificateArn(arn)).certificate();
            return new Issued(kp, cert.strip() + "\n");
        } catch (GeneralSecurityException | IOException | org.bouncycastle.operator.OperatorCreationException e) {
            throw new IllegalStateException("no se pudo generar la clave o el CSR", e);
        }
    }

    public String caCertificate(String caArn) {
        return pca.getCertificateAuthorityCertificate(r -> r.certificateAuthorityArn(caArn)).certificate().strip()
                + "\n";
    }

    public void revoke(String caArn, X509Certificate cert, RevocationReason reason) {
        pca.revokeCertificate(r -> r.certificateAuthorityArn(caArn)
                .certificateSerial(cert.getSerialNumber().toString(16)).revocationReason(reason));
    }

    /**
     * CRL de las CA en PEM, concatenados (lo que monta cada servidor que verifica clientes). ACM Private CA los publica
     * en DER en {@code crl/<id de la CA>.crl} del bucket de su configuracion de revocacion.
     */
    public String crlPem(String bucket, List<String> caArns) {
        return new dev.miniswitch.aws.CrlFetcher(s3, bucket, caArns).pem();
    }

    /** Escribe el material como dev-pki.sh. Todo de solo lectura para el contenedor (nonroot). */
    public static void write(Path dir, Issued issued, String servicesCa, String terminalsCa) throws IOException {
        Files.createDirectories(dir);
        String key = pem("PRIVATE KEY", issued.key().getPrivate().getEncoded());
        atomic(dir.resolve("key.pem"), key.getBytes(StandardCharsets.US_ASCII));
        atomic(dir.resolve("key.pk8"), issued.key().getPrivate().getEncoded());
        atomic(dir.resolve("cert.pem"), issued.certPem().getBytes(StandardCharsets.US_ASCII));
        atomic(dir.resolve("bundle.pem"), (key + issued.certPem()).getBytes(StandardCharsets.US_ASCII));
        atomic(dir.resolve("ca.pem"), servicesCa.getBytes(StandardCharsets.US_ASCII));
        atomic(dir.resolve("terminal-ca.pem"), terminalsCa.getBytes(StandardCharsets.US_ASCII));
    }

    static void atomic(Path target, byte[] content) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        Files.write(tmp, content);
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    static String pem(String type, byte[] der) {
        return "-----BEGIN " + type + "-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(der)
                + "\n-----END " + type + "-----\n";
    }

    static X509Certificate parse(String pem) {
        try {
            return (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(new ByteArrayInputStream(pem.getBytes(StandardCharsets.US_ASCII)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("certificado invalido de la CA", e);
        }
    }

    /**
     * Linea de comandos ({@code scripts/aws-pki.sh}). Por stdin, una identidad por linea:
     * {@code <dir> <services|terminals> <ruta-spiffe> <dias> <cn> [dns,...]}. Variables: {@code AWS_PKI_OUT},
     * {@code AWS_PKI_SERVICES_CA}, {@code AWS_PKI_TERMINALS_CA}, {@code AWS_PKI_CRL_BUCKET}, y las de AWS.
     */
    public static void main(String[] args) throws IOException {
        Path out = Path.of(env("AWS_PKI_OUT"));
        Map<String, String> cas = new LinkedHashMap<>();
        cas.put("services", env("AWS_PKI_SERVICES_CA"));
        cas.put("terminals", env("AWS_PKI_TERMINALS_CA"));
        AwsPki pki = of(AwsClients.of(System.getenv().getOrDefault("AWS_REGION", "us-east-1"),
                System.getenv("AWS_ENDPOINT_URL"), System.getenv("AWS_CA_BUNDLE")));
        String servicesCa = pki.caCertificate(cas.get("services"));
        String terminalsCa = pki.caCertificate(cas.get("terminals"));
        int n = 0;
        try (var in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            for (String line; (line = in.readLine()) != null; ) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                Line l = Line.parse(line);
                write(out.resolve(l.dir()), pki.issue(cas.get(l.ca()), l.spiffe(), l.cn(), l.dns(), l.days()),
                        servicesCa, terminalsCa);
                System.out.println("certificado: " + l.spiffe() + " CN=" + l.cn() + " (" + l.days()
                        + " dias, ACM Private CA)");
                n++;
            }
        }
        String bucket = System.getenv("AWS_PKI_CRL_BUCKET");
        if (bucket != null && !bucket.isBlank()) {
            Path crl = out.resolve("crl/crl.pem");
            Files.createDirectories(crl.getParent());
            atomic(crl, pki.crlPem(bucket, List.copyOf(cas.values())).getBytes(StandardCharsets.US_ASCII));
            System.out.println("CRL: " + crl);
        }
        System.out.println(n + " certificados en " + out);
        // M6b (ADR 0036): el material de cada tarea de ECS a su secreto (pki-sync lo deja en archivos). Formato
        // AWS_PKI_TLS_SECRETS="servicio=arn,servicio=arn".
        String targets = System.getenv("AWS_PKI_TLS_SECRETS");
        if (targets != null && !targets.isBlank()) {
            var sm = AwsClients.of(System.getenv().getOrDefault("AWS_REGION", "us-east-1"),
                    System.getenv("AWS_ENDPOINT_URL"), System.getenv("AWS_CA_BUNDLE"))
                    .configure(software.amazon.awssdk.services.secretsmanager.SecretsManagerClient.builder()).build();
            int up = 0;
            for (String pair : targets.split(",")) {
                String[] kv = pair.trim().split("=", 2);
                if (kv.length != 2 || kv[0].contains("..")) {
                    throw new IllegalArgumentException("AWS_PKI_TLS_SECRETS invalido");
                }
                String json = tlsSecret(out.resolve(kv[0]));
                sm.putSecretValue(r -> r.secretId(kv[1]).secretString(json));
                up++;
            }
            System.out.println(up + " secretos TLS de tareas subidos a Secrets Manager");
        }
    }

    /** {@code {"cert","key","ca","terminalCa"}} del directorio de una identidad (lo que espera pki-sync). */
    static String tlsSecret(Path dir) throws IOException {
        var m = new java.util.LinkedHashMap<String, String>();
        m.put("cert", Files.readString(dir.resolve("cert.pem")));
        m.put("key", Files.readString(dir.resolve("key.pem")));
        m.put("ca", Files.readString(dir.resolve("ca.pem")));
        m.put("terminalCa", Files.readString(dir.resolve("terminal-ca.pem")));
        return tools.jackson.databind.json.JsonMapper.builder().build().writeValueAsString(m);
    }

    /** Una identidad: {@code <dir> <services|terminals> <ruta-spiffe> <dias> <cn> [dns,...]}. */
    record Line(String dir, String ca, String spiffe, int days, String cn, List<String> dns) {
        static Line parse(String line) {
            String[] f = line.trim().split("\\s+");
            if (f.length < 5 || f.length > 6 || !(f[1].equals("services") || f[1].equals("terminals"))
                    || f[0].contains("..") || f[0].startsWith("/") || !f[3].matches("\\d{1,4}")
                    || !f[2].matches("(svc|terminal)/[A-Za-z0-9_-]+")) {
                throw new IllegalArgumentException("linea invalida: " + line);
            }
            int days = Integer.parseInt(f[3]);
            if (days < 1) {
                throw new IllegalArgumentException("vigencia invalida: " + line);
            }
            return new Line(f[0], f[1], f[2], days, f[4], f.length == 6 ? List.of(f[5].split(",")) : List.of());
        }
    }

    private static String env(String name) {
        String v = System.getenv(name);
        if (v == null || v.isBlank()) {
            throw new IllegalStateException("falta " + name);
        }
        return v;
    }
}
