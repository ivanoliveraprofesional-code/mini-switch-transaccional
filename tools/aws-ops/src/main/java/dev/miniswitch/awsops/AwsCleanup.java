package dev.miniswitch.awsops;

import dev.miniswitch.aws.AwsClients;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ecs.EcsClient;
import software.amazon.awssdk.services.ecs.model.DesiredStatus;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

/**
 * Antes del {@code terraform destroy} en aws-emulator (scripts/aws.sh): baja los servicios a cero, para las tareas e
 * informa que recursos retienen las interfaces de red de las tareas de ECS.
 *
 * <p>aws-emulator 1.0.826 nunca libera esas interfaces ({@code requester=amazon-ecs}, {@code DeleteOnTermination=true}),
 * ni con las tareas paradas ni con el servicio borrado, y no deja desadjuntarlas ni borrarlas (como AWS: son
 * administradas). Sus security groups, subredes y la VPC fallan con DependencyViolation y el provider reintenta cada
 * uno hasta su timeout (el destroy pasaba la hora). Las tareas nunca corren en el emulador (el ECR esta vacio). Imprime
 * una linea {@code retenido <id>} por recurso retenido: el script los saca del estado antes del destroy y mueren con el
 * emulador; todo lo demas se destruye y se verifica. En AWS ECS libera las interfaces solo.
 *
 * <p>Variables: {@code CLEANUP_ECS_CLUSTER}, {@code CLEANUP_VPC} y las de AWS.
 */
public final class AwsCleanup {

    private AwsCleanup() {
    }

    public static void main(String[] args) throws InterruptedException {
        var aws = AwsClients.of(System.getenv().getOrDefault("AWS_REGION", "us-east-1"),
                System.getenv("AWS_ENDPOINT_URL"), System.getenv("AWS_CA_BUNDLE"));
        String cluster = System.getenv("CLEANUP_ECS_CLUSTER");
        String vpc = System.getenv("CLEANUP_VPC");
        try (EcsClient ecs = aws.configure(EcsClient.builder()).build();
             Ec2Client ec2 = aws.configure(Ec2Client.builder()).build()) {
            var services = ecs.listServices(r -> r.cluster(cluster)).serviceArns();
            for (String s : services) {
                ecs.updateService(r -> r.cluster(cluster).service(s).desiredCount(0));
            }
            List<String> tasks = new ArrayList<>();
            for (var status : List.of(DesiredStatus.RUNNING, DesiredStatus.PENDING)) {
                tasks.addAll(ecs.listTasks(r -> r.cluster(cluster).desiredStatus(status)).taskArns());
            }
            for (String t : tasks) {
                ecs.stopTask(r -> r.cluster(cluster).task(t).reason("terraform destroy (scripts/aws.sh)"));
            }
            long until = System.nanoTime() + 120_000_000_000L;
            while (System.nanoTime() < until && !tasks.isEmpty()) {
                var described = ecs.describeTasks(r -> r.cluster(cluster).tasks(tasks)).tasks();
                if (described.stream().allMatch(t -> "STOPPED".equals(t.lastStatus()))) {
                    break;
                }
                Thread.sleep(2_000);
            }
            var enis = ec2.describeNetworkInterfaces(r -> r.filters(f -> f.name("vpc-id").values(vpc)))
                    .networkInterfaces().stream().filter(e -> "amazon-ecs".equals(e.requesterId())).toList();
            var retained = new TreeSet<String>();
            for (var eni : enis) {
                eni.groups().forEach(g -> retained.add(g.groupId()));
                retained.add(eni.subnetId());
            }
            if (!enis.isEmpty()) {
                retained.add(vpc);
            }
            System.out.println("cleanup: " + services.size() + " servicios a 0, " + tasks.size() + " tareas paradas; "
                    + enis.size() + " interfaces de tareas que el emulador no libera retienen " + retained.size()
                    + " recursos");
            retained.forEach(id -> System.out.println("retenido " + id));
        }
    }
}
