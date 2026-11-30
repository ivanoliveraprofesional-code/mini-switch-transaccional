package dev.miniswitch.awsops;

import dev.miniswitch.aws.AwsClients;
import org.apache.kafka.clients.CommonClientConfigs;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.config.SslConfigs;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ecs.EcsClient;
import software.amazon.awssdk.services.ecs.model.ContainerDefinition;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.regex.Pattern;

import static dev.miniswitch.awsops.AwsSmoke.require;

/**
 * Smoke de la topologia de M6b (spec M6b-despliegue B2-B5) contra lo DESPLEGADO (las APIs, no el plan): la
 * configuracion que importa para la seguridad y los planos de datos que el emulador tiene de verdad.
 */
final class TopologySmoke {

    /** Nombres de variable que son secretos; un valor que es una ruta de archivo (el material mTLS) no lo es. */
    static final Pattern SECRET_NAME = Pattern.compile(".*(PASSWORD|SECRET|TOKEN|KEK|_KEY|_JSON)$");

    private final AwsClients aws;

    TopologySmoke(AwsClients aws) {
        this.aws = aws;
    }

    /** B2: ninguna task definition lleva un secreto en {@code environment}; todos van por {@code secrets} (ARN). */
    String taskDefinitions(String cluster) {
        try (EcsClient ecs = aws.configure(EcsClient.builder()).build()) {
            var services = ecs.listServices(r -> r.cluster(cluster)).serviceArns();
            require(!services.isEmpty(), "el cluster no tiene servicios");
            var described = ecs.describeServices(r -> r.cluster(cluster).services(services)).services();
            int containers = 0;
            int secrets = 0;
            for (var svc : described) {
                require(svc.desiredCount() >= 2, svc.serviceName() + " con menos de dos tareas");
                var td = ecs.describeTaskDefinition(r -> r.taskDefinition(svc.taskDefinition())).taskDefinition();
                for (ContainerDefinition c : td.containerDefinitions()) {
                    containers++;
                    for (var env : c.environment()) {
                        boolean secretLike = SECRET_NAME.matcher(env.name()).matches();
                        require(!secretLike || env.value().startsWith("/run/secrets/"),
                                "secreto en claro en " + svc.serviceName() + "/" + c.name() + ": " + env.name());
                    }
                    for (var s : c.secrets()) {
                        require(s.valueFrom().startsWith("arn:aws:secretsmanager:"),
                                "secreto que no es de Secrets Manager: " + s.name());
                        secrets++;
                    }
                    require(Boolean.TRUE.equals(c.readonlyRootFilesystem()), c.name() + " con el filesystem escribible");
                    require(c.user() != null && !c.user().equals("0") && !c.user().equals("root"),
                            c.name() + " corre como root");
                }
            }
            return described.size() + " servicios con 2 tareas, " + containers + " contenedores sin secretos en claro ("
                    + secrets + " por ARN), solo lectura, no root";
        }
    }

    /** B3: bases cifradas con CMK, TLS forzado, sin acceso publico; la del vault en la subred de la CDE. */
    String databases(Map<String, String> instances) {
        try (RdsClient rds = aws.configure(RdsClient.builder()).build()) {
            for (var e : instances.entrySet()) {
                var db = rds.describeDBInstances(r -> r.dbInstanceIdentifier(e.getValue())).dbInstances().getFirst();
                require(Boolean.TRUE.equals(db.storageEncrypted()) && db.kmsKeyId() != null, e.getKey() + " sin cifrar");
                require(!Boolean.TRUE.equals(db.publiclyAccessible()), e.getKey() + " con acceso publico");
                String group = db.dbParameterGroups().getFirst().dbParameterGroupName();
                var params = rds.describeDBParameters(r -> r.dbParameterGroupName(group)).parameters();
                require(params.stream().anyMatch(p -> p.parameterName().equals("rds.force_ssl")
                        && "1".equals(p.parameterValue())), e.getKey() + " sin TLS forzado");
                require(params.stream().anyMatch(p -> p.parameterName().equals("ssl_min_protocol_version")
                        && "TLSv1.3".equals(p.parameterValue())), e.getKey() + " sin TLS 1.3 como minimo");
                boolean cde = db.dbSubnetGroup().dbSubnetGroupName().endsWith("-cde");
                require(cde == e.getKey().equals("vault"), e.getKey() + (cde ? " en" : " fuera de") + " la CDE");
            }
            return instances.size() + " bases cifradas, TLS forzado (minimo 1.3), privadas; vault en la CDE";
        }
    }

    /**
     * B4: cada base RDS negocia TLS 1.3 y rechaza menos. A nivel de protocolo (SSLRequest de Postgres + handshake): el
     * Postgres del emulador es SQLite por detras y no acepta ni el {@code application_name} que manda pgjdbc al
     * conectar, pero el TLS lo hace de verdad. La contrasena del owner existe en Secrets Manager (la administra RDS).
     */
    String rdsTls(Map<String, String> instances, Map<String, String> masterSecrets, Path caBundle) throws Exception {
        try (RdsClient rds = aws.configure(RdsClient.builder()).build();
             SecretsManagerClient sm = aws.configure(SecretsManagerClient.builder()).build()) {
            var ctx = trusting(caBundle);
            int accepts12 = 0;
            for (var e : instances.entrySet()) {
                var db = rds.describeDBInstances(r -> r.dbInstanceIdentifier(e.getValue())).dbInstances().getFirst();
                var secret = JsonMapper.builder().build().readTree(sm.getSecretValue(r -> r.secretId(
                        masterSecrets.get(e.getKey()))).secretString());
                require(secret.get("password") != null && secret.get("password").asString().length() >= 16,
                        "sin contrasena administrada para " + e.getKey());
                require("TLSv1.3".equals(negotiate(ctx, db.endpoint().port(), "TLSv1.3")),
                        e.getKey() + " no negocio TLS 1.3");
                try {
                    negotiate(ctx, db.endpoint().port(), "TLSv1.2");
                    accepts12++;
                } catch (javax.net.ssl.SSLException expected) {
                    // solo 1.3 (ssl_min_protocol_version)
                }
            }
            // aws-emulator 1.0.826 no aplica el parameter group (acepta 1.2 aunque diga TLSv1.3): se informa, no se
            // esconde. En AWS lo aplica RDS; que el parameter group lo pida lo verifica S6.
            return instances.size() + " bases RDS negocian TLS 1.3, contrasena del owner administrada por RDS"
                    + (accepts12 == 0 ? "; 1.2 rechazado"
                    : "; el emulador acepta 1.2 en " + accepts12 + " (no aplica ssl_min_protocol_version)");
        }
    }

    /** Un contexto TLS que confia solo en los certificados de {@code caBundle} (PEM, uno o varios). */
    static javax.net.ssl.SSLContext trusting(Path caBundle) throws Exception {
        var ks = java.security.KeyStore.getInstance(java.security.KeyStore.getDefaultType());
        ks.load(null, null);
        int i = 0;
        try (var in = Files.newInputStream(caBundle)) {
            for (var c : java.security.cert.CertificateFactory.getInstance("X.509").generateCertificates(in)) {
                ks.setCertificateEntry("ca" + i++, c);
            }
        }
        var tmf = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ks);
        var ctx = javax.net.ssl.SSLContext.getInstance("TLS");
        ctx.init(null, tmf.getTrustManagers(), null);
        return ctx;
    }

    /** SSLRequest de Postgres (8 bytes) y, si el servidor responde 'S', el handshake con solo {@code protocol}. */
    static String negotiate(javax.net.ssl.SSLContext ctx, int port, String protocol) throws Exception {
        try (var raw = new java.net.Socket("127.0.0.1", port)) {
            raw.setSoTimeout(10_000);
            var out = new java.io.DataOutputStream(raw.getOutputStream());
            out.writeInt(8);
            out.writeInt(80877103);
            out.flush();
            int answer = raw.getInputStream().read();
            require(answer == 'S', "el servidor no ofrece TLS (respondio " + answer + ")");
            try (var tls = (javax.net.ssl.SSLSocket) ctx.getSocketFactory().createSocket(raw, "127.0.0.1", port, false)) {
                tls.setEnabledProtocols(new String[]{protocol});
                tls.startHandshake();
                return tls.getSession().getProtocol();
            }
        }
    }

    /** B4: MSK produce y consume por TLS con el certificado de un servicio (CA privada de servicios). */
    String kafkaTls(String bootstrap, Path material, Path emulatorCa) throws Exception {
        String host = bootstrap.split(",")[0].replaceFirst("^[^:]+", "127.0.0.1");
        Properties p = new Properties();
        p.put(CommonClientConfigs.BOOTSTRAP_SERVERS_CONFIG, host);
        p.put(CommonClientConfigs.SECURITY_PROTOCOL_CONFIG, "SSL");
        p.put(SslConfigs.SSL_TRUSTSTORE_TYPE_CONFIG, "PEM");
        p.put(SslConfigs.SSL_TRUSTSTORE_CERTIFICATES_CONFIG, Files.readString(emulatorCa));
        p.put(SslConfigs.SSL_KEYSTORE_TYPE_CONFIG, "PEM");
        p.put(SslConfigs.SSL_KEYSTORE_CERTIFICATE_CHAIN_CONFIG, Files.readString(material.resolve("cert.pem")));
        p.put(SslConfigs.SSL_KEYSTORE_KEY_CONFIG, Files.readString(material.resolve("key.pem")));
        p.put(SslConfigs.SSL_ENDPOINT_IDENTIFICATION_ALGORITHM_CONFIG, ""); // el emulador anuncia 127.0.0.1
        String topic = "smoke-" + UUID.randomUUID();
        try (Admin admin = Admin.create(p)) {
            admin.createTopics(List.of(new NewTopic(topic, 1, (short) 1))).all().get();
        }
        Properties prod = new Properties();
        prod.putAll(p);
        prod.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        prod.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        try (var producer = new KafkaProducer<String, String>(prod)) {
            producer.send(new ProducerRecord<>(topic, "k", "hola")).get();
        }
        Properties cons = new Properties();
        cons.putAll(p);
        cons.put(ConsumerConfig.GROUP_ID_CONFIG, "smoke");
        cons.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        cons.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        cons.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        try (var consumer = new KafkaConsumer<String, String>(cons)) {
            consumer.subscribe(List.of(topic));
            long until = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (System.nanoTime() < until) {
                for (var r : consumer.poll(Duration.ofSeconds(1))) {
                    if ("hola".equals(r.value())) {
                        return "MSK por TLS con certificado de servicio: topic creado, mensaje producido y consumido";
                    }
                }
            }
        }
        throw new AssertionError("no se consumio el mensaje de MSK");
    }

    /** B5: ninguna entrada desde 0.0.0.0/0 salvo los listeners publicos de los balanceadores. */
    String securityGroups(String vpc, List<String> publicGroups) {
        try (Ec2Client ec2 = aws.configure(Ec2Client.builder()).build()) {
            var rules = ec2.describeSecurityGroupRules(r -> r.maxResults(1000)).securityGroupRules();
            var groups = ec2.describeSecurityGroups(r -> r.filters(f -> f.name("vpc-id").values(vpc))).securityGroups()
                    .stream().map(g -> g.groupId()).toList();
            int open = 0;
            for (var rule : rules) {
                if (!groups.contains(rule.groupId()) || Boolean.TRUE.equals(rule.isEgress())) {
                    continue;
                }
                if ("0.0.0.0/0".equals(rule.cidrIpv4()) || "::/0".equals(rule.cidrIpv6())) {
                    require(publicGroups.contains(rule.groupId()), "entrada desde internet en " + rule.groupId()
                            + " puerto " + rule.fromPort());
                    open++;
                }
            }
            return groups.size() + " security groups; " + open + " entradas publicas, todas en los balanceadores";
        }
    }

    /** El rol de ejecucion de una tarea lee SU certificado y no el de otra (el emulador evalua IAM). */
    String tlsSecretsIsolation(AwsClients operator, Map<String, String> executionRoles, Map<String, String> tlsSecrets) {
        AwsClients qr = AwsSmoke.assume(operator, executionRoles.get("qr-service"), "smoke-qr-execution");
        try (SecretsManagerClient sm = qr.configure(SecretsManagerClient.builder()).build()) {
            String own = sm.getSecretValue(r -> r.secretId(tlsSecrets.get("qr-service"))).secretString();
            require(own.contains("BEGIN CERTIFICATE"), "el secreto TLS de qr-service esta vacio");
            try {
                sm.getSecretValue(r -> r.secretId(tlsSecrets.get("token-vault")));
                throw new AssertionError("qr-service leyo el certificado de token-vault");
            } catch (software.amazon.awssdk.services.secretsmanager.model.SecretsManagerException e) {
                require(e.statusCode() == 400 || e.statusCode() == 403, "esperaba AccessDenied: " + e.statusCode());
            }
        }
        return "el rol de ejecucion de qr-service lee su certificado y no el de token-vault";
    }
}
