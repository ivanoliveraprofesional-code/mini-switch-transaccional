package dev.miniswitch.awsops;

import dev.miniswitch.aws.AwsClients;
import dev.miniswitch.recon.adapter.S3FileSink;
import dev.miniswitch.tls.PeerIdentity;
import dev.miniswitch.tls.RevocationList;
import dev.miniswitch.tls.TlsMaterial;
import dev.miniswitch.vault.KmsKeyEncryptionService;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.ChecksumMode;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

/**
 * Smoke tests de M6 (spec M6-aws A11) contra el Terraform aplicado, con los <b>mismos adaptadores</b> que usan los
 * servicios: {@link KmsKeyEncryptionService} (token-vault) y {@link S3FileSink} (clearing-recon). Lo corre
 * {@code scripts/aws.sh} despues de {@code terraform apply} y de {@code scripts/aws-pki.sh}. Sale con codigo 1 si
 * algo falla. Nunca imprime un secreto ni una clave.
 *
 * <p>Variables: {@code SMOKE_KMS_ALIAS}, {@code SMOKE_CLEARING_BUCKET}, {@code SMOKE_PKI_DIR}, {@code SMOKE_SECRETS}
 * (nombres separados por coma) y las de AWS.
 */
public final class AwsSmoke {

    private static final SecureRandom RANDOM = new SecureRandom();
    private final List<String> failures = new ArrayList<>();

    public static void main(String[] args) {
        var clients = AwsClients.of(System.getenv().getOrDefault("AWS_REGION", "us-east-1"),
                System.getenv("AWS_ENDPOINT_URL"), System.getenv("AWS_CA_BUNDLE"));
        AwsSmoke smoke = new AwsSmoke();
        smoke.run("S1 KMS: solo el rol del vault, y solo con su contexto, usa la KEK", () -> smoke.kms(clients,
                env("SMOKE_KMS_ALIAS"), env("SMOKE_VAULT_ROLE")));
        smoke.run("S2 S3: el archivo de clearing queda retenido en COMPLIANCE y cifrado con su CMK", () -> smoke
                .clearing(assume(clients, env("SMOKE_RECON_ROLE"), "smoke-clearing-recon").s3(), clients.s3(),
                        env("SMOKE_CLEARING_BUCKET")));
        smoke.run("S3 PKI: cada certificado tiene su identidad y el CRL es vigente", () -> smoke.pki(
                Path.of(env("SMOKE_PKI_DIR"))));
        smoke.run("S4 Secrets Manager: los secretos existen y no estan vacios", () -> smoke.secrets(
                clients.configure(SecretsManagerClient.builder()).build(), env("SMOKE_SECRETS").split(",")));
        // M6b (spec M6b-despliegue B2-B5): la topologia completa, si esta aplicada
        String cluster = System.getenv("SMOKE_ECS_CLUSTER");
        if (cluster != null && !cluster.isBlank()) {
            TopologySmoke topo = new TopologySmoke(clients);
            smoke.run("S5 ECS: secretos solo por ARN, solo lectura, no root, dos tareas", () -> topo.taskDefinitions(
                    cluster));
            smoke.run("S6 RDS: cifradas, TLS forzado, privadas, el vault en la CDE", () -> topo.databases(
                    json("SMOKE_DB_INSTANCES")));
            smoke.run("S7a RDS por TLS 1.3", () -> topo.rdsTls(json("SMOKE_DB_INSTANCES"),
                    json("SMOKE_DB_MASTER_SECRETS"), Path.of(env("AWS_CA_BUNDLE"))));
            smoke.run("S7b MSK por TLS", () -> topo.kafkaTls(env("SMOKE_KAFKA_BOOTSTRAP"),
                    Path.of(env("SMOKE_PKI_DIR"), "qr-service"), Path.of(env("AWS_CA_BUNDLE"))));
            smoke.run("S8 security groups: lo publico son solo los balanceadores", () -> topo.securityGroups(
                    env("SMOKE_VPC"), List.of(env("SMOKE_PUBLIC_SGS").split(","))));
            smoke.run("S9 cada tarea lee solo su certificado", () -> topo.tlsSecretsIsolation(clients,
                    json("SMOKE_EXECUTION_ROLES"), json("SMOKE_TLS_SECRETS")));
        }
        if (!smoke.failures.isEmpty()) {
            System.out.println("SMOKE FALLA: " + smoke.failures);
            System.exit(1);
        }
        System.out.println("SMOKE OK");
    }

    List<String> failures() {
        return List.copyOf(failures);
    }

    interface Check {
        String run() throws Exception;
    }

    void run(String name, Check check) {
        try {
            System.out.println("    OK    " + name + ": " + check.run());
        } catch (Exception | AssertionError e) {
            failures.add(name);
            // la causa de AWS (codigo y mensaje del servicio) no lleva secretos: ayuda a diagnosticar
            String cause = e.getCause() != null ? " <- " + e.getCause().getMessage() : "";
            System.out.println("    FALLA " + name + ": " + e.getClass().getSimpleName() + " " + e.getMessage() + cause);
        }
    }

    String kms(AwsClients operator, String alias, String vaultRole) {
        // sin el rol del vault: la politica de la clave no deja cifrar
        try {
            new KmsKeyEncryptionService(operator.kms(), alias).wrap(new byte[32]);
            throw new AssertionError("un principal que no es el vault cifro con la KEK");
        } catch (IllegalStateException e) {
            require(e.getCause() instanceof software.amazon.awssdk.services.kms.model.KmsException k
                    && k.statusCode() == 400 && String.valueOf(k.getMessage()).contains("not authorized"),
                    "sin el rol se esperaba AccessDenied y fue " + e.getCause());
        }
        // con el rol (lo que hace ECS con la tarea)
        AwsClients clients = assume(operator, vaultRole, "smoke-token-vault");
        var kek = new KmsKeyEncryptionService(clients.kms(), alias);
        kek.check();
        // ... pero solo para sus DEK: otro contexto de cifrado tampoco
        try {
            clients.kms().encrypt(r -> r.keyId(alias).plaintext(software.amazon.awssdk.core.SdkBytes.fromByteArray(
                    new byte[32])).encryptionContext(java.util.Map.of("purpose", "otra-cosa")));
            throw new AssertionError("el rol del vault cifro con otro contexto");
        } catch (software.amazon.awssdk.services.kms.model.KmsException e) {
            require(String.valueOf(e.getMessage()).contains("not authorized"), "otro contexto: " + e.getMessage());
        }
        byte[] dek = new byte[32];
        RANDOM.nextBytes(dek);
        byte[] wrapped = kek.wrap(dek);
        byte[] back = kek.unwrap(kek.keyId(), wrapped);
        require(Arrays.equals(dek, back), "la DEK no vuelve igual");
        require(!Arrays.equals(Arrays.copyOf(wrapped, 32), dek), "la DEK envuelta contiene la DEK");
        Arrays.fill(dek, (byte) 0);
        Arrays.fill(back, (byte) 0);
        return kek.keyId() + ", " + wrapped.length + " bytes envueltos; sin el rol o con otro contexto: denegado";
    }

    /** Credenciales de la tarea: el principal del smoke asume su rol, como ECS. */
    static AwsClients assume(AwsClients operator, String role, String session) {
        var creds = operator.configure(software.amazon.awssdk.services.sts.StsClient.builder()).build()
                .assumeRole(r -> r.roleArn(role).roleSessionName(session)).credentials();
        return new AwsClients(operator.region(), operator.endpoint(), operator.caBundle(),
                software.amazon.awssdk.auth.credentials.StaticCredentialsProvider.create(
                        software.amazon.awssdk.auth.credentials.AwsSessionCredentials.create(creds.accessKeyId(),
                                creds.secretAccessKey(), creds.sessionToken())));
    }

    /**
     * Escribe como la tarea de la conciliacion (su rol solo escribe y verifica el lock: ni lee ni borra) y revisa como
     * el operador de la cuenta, que tampoco puede borrar la version retenida.
     */
    String clearing(S3Client recon, S3Client s3, String bucket) throws java.io.IOException {
        var sink = new S3FileSink(recon, bucket);
        int days = sink.verify();
        String name = "smoke-" + System.currentTimeMillis() + ".csv";
        sink.write(name, "HEADER,smoke\nTRAILER,count=0,total_minor=0\n");
        try {
            recon.getObject(r -> r.bucket(bucket).key(S3FileSink.PREFIX + name)).close();
            throw new AssertionError("el rol de la conciliacion leyo el archivo (solo escribe)");
        } catch (software.amazon.awssdk.services.s3.model.S3Exception e) {
            require(e.statusCode() == 403, "leer con el rol dio " + e.statusCode() + " y no 403");
        }
        var head = s3.headObject(r -> r.bucket(bucket).key(S3FileSink.PREFIX + name).checksumMode(ChecksumMode.ENABLED));
        require("COMPLIANCE".equals(String.valueOf(head.objectLockMode())), "sin retencion COMPLIANCE");
        require(head.checksumSHA256() != null, "sin checksum SHA-256");
        require("aws:kms".equals(head.serverSideEncryptionAsString()) && head.ssekmsKeyId() != null,
                "sin SSE-KMS: " + head.serverSideEncryptionAsString());
        try {
            s3.deleteObject(r -> r.bucket(bucket).key(S3FileSink.PREFIX + name).versionId(head.versionId()));
            throw new AssertionError("se pudo borrar una version retenida");
        } catch (software.amazon.awssdk.services.s3.model.S3Exception e) {
            require(e.statusCode() == 403, "borrar dio " + e.statusCode() + " y no 403");
        }
        return days + " dias, retenido hasta " + head.objectLockRetainUntilDate()
                + ", SSE-KMS; el rol no lee; nadie borra la version (403)";
    }

    String pki(Path dir) throws Exception {
        Path crlPem = dir.resolve("crl/crl.pem");
        require(Files.exists(crlPem), "falta el CRL");
        int checked = 0;
        try (Stream<Path> certs = Files.walk(dir)) {
            for (Path cert : certs.filter(p -> p.getFileName().toString().equals("cert.pem")).toList()) {
                Path d = cert.getParent();
                TlsMaterial m = TlsMaterial.load(cert, d.resolve("key.pem"), d.resolve("ca.pem"),
                        d.resolve("terminal-ca.pem"));
                RevocationList crl = RevocationList.load(crlPem, m.authorities(), Clock.systemUTC());
                require(!crl.stale(), "CRL vencido");
                X509Certificate leaf = m.certificate();
                var id = m.withRevocation(crl).verifier().identify(new X509Certificate[]{leaf});
                require(id.isPresent(), "sin identidad: " + dir.relativize(d));
                String expected = id.get().kind() == PeerIdentity.Kind.TERMINAL ? d.getFileName().toString()
                        : dir.relativize(d).getName(0).toString();
                require(id.get().name().equals(expected), "identidad " + id.get() + " en " + dir.relativize(d));
                checked++;
            }
        }
        require(checked > 0, "no hay certificados");
        return checked + " certificados";
    }

    String secrets(SecretsManagerClient sm, String[] names) {
        for (String n : names) {
            String v = sm.getSecretValue(r -> r.secretId(n.trim())).secretString();
            require(v != null && v.length() >= 32, "secreto vacio o corto: " + n);
        }
        return names.length + " secretos";
    }

    static void require(boolean ok, String message) {
        if (!ok) {
            throw new AssertionError(message);
        }
    }

    /** Un {@code terraform output -json} de un mapa de texto. */
    static java.util.Map<String, String> json(String name) {
        var node = tools.jackson.databind.json.JsonMapper.builder().build().readTree(env(name));
        var out = new java.util.LinkedHashMap<String, String>();
        node.properties().forEach(e -> out.put(e.getKey(), e.getValue().asString()));
        return out;
    }

    private static String env(String name) {
        String v = System.getenv(name);
        if (v == null || v.isBlank()) {
            throw new IllegalStateException("falta " + name);
        }
        return v;
    }
}
