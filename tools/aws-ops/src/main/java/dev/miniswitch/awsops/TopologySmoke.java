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
                boolean cde = db.dbSubnetGroup().dbSubnetGroupName().endsWith("-cde");
                require(cde == e.getKey().equals("vault"), e.getKey() + (cde ? " en" : " fuera de") + " la CDE");
            }
            return instances.size() + " bases cifradas, TLS forzado, privadas; vault en la CDE";
        }
    }

    /** B4: RDS acepta TLS 1.3 (con la contrasena que administra RDS en Secrets Manager). */
    String rdsTls(Map<String, String> instances, Map<String, String> masterSecrets) throws Exception {
        try (RdsClient rds = aws.configure(RdsClient.builder()).build();
             SecretsManagerClient sm = aws.configure(SecretsManagerClient.builder()).build()) {
            String name = "issuer";
            var db = rds.describeDBInstances(r -> r.dbInstanceIdentifier(instances.get(name))).dbInstances().getFirst();
            var secret = JsonMapper.builder().build().readTree(sm.getSecretValue(r -> r.secretId(masterSecrets.get(name)))
                    .secretString());
            String url = "jdbc:postgresql://127.0.0.1:" + db.endpoint().port() + "/postgres?sslmode=require";
            try (var c = java.sql.DriverManager.getConnection(url, secret.get("username").asString(),
                    secret.get("password").asString()); var st = c.createStatement();
                 var rs = st.executeQuery("select ssl, version from pg_stat_ssl where pid = pg_backend_pid()")) {
                require(rs.next() && rs.getBoolean(1), "la conexion a RDS no es TLS");
                require("TLSv1.3".equals(rs.getString(2)), "RDS no negocio TLS 1.3: " + rs.getString(2));
            }
            return "RDS " + name + " por TLS 1.3 con la contrasena administrada por RDS";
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
