package dev.miniswitch.awsops;

import dev.miniswitch.aws.AwsClients;
import dev.miniswitch.tls.testing.AwsEmulator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ecs.EcsClient;
import software.amazon.awssdk.services.ecs.model.Compatibility;
import software.amazon.awssdk.services.ecs.model.KeyValuePair;
import software.amazon.awssdk.services.ecs.model.LaunchType;
import software.amazon.awssdk.services.ecs.model.NetworkMode;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Smoke de la topologia (spec M6b B2, B5) y el cleanup previo al destroy contra aws-emulator, con recursos minimos
 * creados por la API (lo que hace el Terraform, en chico).
 */
class TopologySmokeIT {

    static AwsEmulator emulator;
    static AwsClients aws;
    static Ec2Client ec2;
    static EcsClient ecs;
    static String vpc;
    static String subnet;

    @BeforeAll
    static void start() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        emulator = AwsEmulator.start();
        aws = new AwsClients(AwsEmulator.REGION, emulator.endpoint(), emulator.caBundle(), StaticCredentialsProvider
                .create(AwsBasicCredentials.create(emulator.accessKeyId(), emulator.secretAccessKey())));
        ec2 = aws.configure(Ec2Client.builder()).build();
        ecs = aws.configure(EcsClient.builder()).build();
        vpc = ec2.createVpc(r -> r.cidrBlock("10.40.0.0/16")).vpc().vpcId();
        subnet = ec2.createSubnet(r -> r.vpcId(vpc).cidrBlock("10.40.1.0/24")).subnet().subnetId();
    }

    @AfterAll
    static void stop() {
        if (emulator != null) {
            ec2.close();
            ecs.close();
            emulator.close();
        }
    }

    static String securityGroup(String name) {
        return ec2.createSecurityGroup(r -> r.vpcId(vpc).groupName(name).description(name)).groupId();
    }

    static void openToInternet(String group, int port) {
        ec2.authorizeSecurityGroupIngress(r -> r.groupId(group).ipPermissions(p -> p.ipProtocol("tcp")
                .fromPort(port).toPort(port).ipRanges(ip -> ip.cidrIp("0.0.0.0/0"))));
    }

    @Test
    void b5_soloLosBalanceadoresTienenEntradaDesdeInternet() {
        String alb = securityGroup("test-test-alb");
        String app = securityGroup("test-test-app");
        openToInternet(alb, 443);
        var smoke = new TopologySmoke(aws);
        assertThat(smoke.securityGroups(vpc, List.of(alb))).contains("1 entradas publicas");

        openToInternet(app, 8092);
        assertThatThrownBy(() -> smoke.securityGroups(vpc, List.of(alb)))
                .isInstanceOf(AssertionError.class).hasMessageContaining("entrada desde internet en " + app);
    }

    /** Cluster con un servicio Fargate de dos tareas; {@code env} va al contenedor tal cual. */
    static String cluster(String name, String group, List<KeyValuePair> env, String user) {
        String cluster = ecs.createCluster(r -> r.clusterName(name)).cluster().clusterArn();
        String td = ecs.registerTaskDefinition(r -> r.family(name).networkMode(NetworkMode.AWSVPC)
                .requiresCompatibilities(Compatibility.FARGATE).cpu("256").memory("512")
                .executionRoleArn("arn:aws:iam::000000000000:role/" + name + "-execution")
                .containerDefinitions(c -> c.name(name).image("000000000000.dkr.ecr.us-east-1.amazonaws.com/" + name)
                        .essential(true).readonlyRootFilesystem(true).user(user).environment(env)
                        .secrets(s -> s.name("DB_PASSWORD").valueFrom(
                                "arn:aws:secretsmanager:us-east-1:000000000000:secret:" + name + "-db")))
        ).taskDefinition().taskDefinitionArn();
        ecs.createService(r -> r.cluster(cluster).serviceName(name).taskDefinition(td).desiredCount(2)
                .launchType(LaunchType.FARGATE).networkConfiguration(n -> n.awsvpcConfiguration(a -> a
                        .subnets(subnet).securityGroups(group))));
        return cluster;
    }

    @Test
    void b2_losSecretosVanPorArnYUnoEnClaroFalla() {
        var smoke = new TopologySmoke(aws);
        String ok = cluster("b2-ok", securityGroup("test-b2-ok"),
                List.of(KeyValuePair.builder().name("SWITCH_TLS_CERT").value("/run/secrets/tls/cert.pem").build()),
                "1000");
        assertThat(smoke.taskDefinitions(ok)).startsWith("1 servicios con 2 tareas, 1 contenedores")
                .contains("(1 por ARN)");

        String claro = cluster("b2-claro", securityGroup("test-b2-claro"),
                List.of(KeyValuePair.builder().name("VALKEY_PASSWORD").value("hunter2-de-prueba").build()), "1000");
        assertThatThrownBy(() -> smoke.taskDefinitions(claro)).isInstanceOf(AssertionError.class)
                .hasMessageContaining("secreto en claro en b2-claro/b2-claro: VALKEY_PASSWORD");

        String root = cluster("b2-root", securityGroup("test-b2-root"), List.of(), "0");
        assertThatThrownBy(() -> smoke.taskDefinitions(root)).isInstanceOf(AssertionError.class)
                .hasMessageContaining("corre como root");
    }

    @Test
    void elCleanupInformaLoQueRetienenLasInterfacesDeEcsQueElEmuladorNoLibera() throws Exception {
        String group = securityGroup("test-cleanup");
        String cluster = cluster("cleanup", group, List.of(), "1000");
        // las tareas no bajan su imagen (el ECR esta vacio) y paran solas: esas son las que dejan la interfaz
        // (~30 s); las que para StopTask, en cambio, si la liberan
        long until = System.nanoTime() + Duration.ofMinutes(4).toNanos();
        while (System.nanoTime() < until && ecs.listTasks(r -> r.cluster(cluster)
                .desiredStatus(software.amazon.awssdk.services.ecs.model.DesiredStatus.STOPPED)).taskArns().isEmpty()) {
            Thread.sleep(2_000);
        }

        var result = AwsCleanup.run(ecs, ec2, cluster, vpc, Duration.ofSeconds(30));

        assertThat(result.services()).isEqualTo(1);
        assertThat(ecs.describeServices(r -> r.cluster(cluster).services("cleanup")).services().getFirst()
                .desiredCount()).isZero();
        // aws-emulator 1.0.826: con las tareas paradas las interfaces siguen ahi (ADR 0036); el cleanup lo informa
        assertThat(result.interfaces()).isPositive();
        assertThat(result.retained()).contains(group, subnet, vpc);
    }
}
