package dev.miniswitch.router.config;

import dev.miniswitch.router.adapter.GrpcIssuerGateway;
import dev.miniswitch.router.routing.RouterService;
import dev.miniswitch.router.routing.RoutingTable;
import io.grpc.ManagedChannel;
import io.micrometer.core.instrument.binder.grpc.ObservationGrpcClientInterceptor;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.kafka.autoconfigure.ConcurrentKafkaListenerContainerFactoryConfigurer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.ExponentialBackOff;
import org.springframework.beans.factory.annotation.Value;
import dev.miniswitch.api.Topics;
import dev.miniswitch.router.routing.IssuerGateway;

import java.util.HashMap;
import java.util.Map;

@org.springframework.scheduling.annotation.EnableScheduling
@Configuration(proxyBeanMethods = false)
public class RouterConfiguration {

    @Bean
    RoutingTable routingTable(RouterProperties p) {
        return new RoutingTable(p.tableVersion(),
                p.routes().stream().map(r -> new RoutingTable.Route(r.prefix(), r.issuer())).toList());
    }

    @Bean(destroyMethod = "close")
    GrpcIssuerGateway issuerGateway(RouterProperties p, ObjectProvider<ObservationRegistry> observations,
                                     dev.miniswitch.tls.spring.SwitchTls tls) {
        // Interceptor de Micrometer: span de cliente gRPC + traceparent/baggage en la metadata.
        var tracing = new ObservationGrpcClientInterceptor(observations.getIfAvailable(() -> ObservationRegistry.NOOP));
        Map<String, ManagedChannel> channels = new HashMap<>();
        p.issuers().forEach((id, target) -> channels.put(id,
                dev.miniswitch.tls.grpc.GrpcTls.channel(target, tls.materialOrNull()).intercept(tracing).build()));
        return new GrpcIssuerGateway(channels);
    }

    /**
     * Warm-up (spec preparacion-m4): el router no esta listo hasta que sus consumidores de Kafka tienen TODAS las
     * particiones de sus topics asignadas. En un arranque en frio la asignacion tardo 85 s y el primer retiro, que
     * esperaba en auth.requests, dio 91 (lo atrapo el demo del pipeline).
     */
    @Bean
    dev.miniswitch.observability.WarmUp routerKafkaWarmUp(
            org.springframework.kafka.config.KafkaListenerEndpointRegistry registry, KafkaTemplate<Object, Object> template) {
        return dev.miniswitch.observability.WarmUp.of("kafka-listeners", () -> {
            long deadline = System.nanoTime() + java.time.Duration.ofSeconds(50).toNanos();
            for (var container : registry.getListenerContainers()) {
                String[] topics = container.getContainerProperties().getTopics();
                int expected = 0;
                for (String topic : topics == null ? new String[0] : topics) {
                    expected += template.partitionsFor(topic).size();
                }
                while (container.getAssignedPartitions() == null || container.getAssignedPartitions().size() < expected) {
                    if (System.nanoTime() > deadline) {
                        throw new java.util.concurrent.TimeoutException("sin particiones asignadas: "
                                + container.getListenerId());
                    }
                    Thread.sleep(200);
                }
            }
            return null;
        });
    }

    /** Warm-up (spec preparacion-m4): el primer retiro no paga el handshake mTLS con el emisor. */
    @Bean
    dev.miniswitch.observability.WarmUp routerIssuerWarmUp(GrpcIssuerGateway gateway) {
        return dev.miniswitch.observability.WarmUp.of("issuer-grpc", () -> {
            gateway.connectAll(java.time.Duration.ofSeconds(30));
            return null;
        });
    }

    /**
     * Acumulado diario de STIP (ADR 0027): compartido en Postgres por defecto. Sin base configurada el router no
     * arranca; {@code router.stip.shared-counter=false} usa memoria (una sola instancia: desarrollo y tests).
     */
    @Bean
    dev.miniswitch.router.routing.StipCounter stipCounter(
            @Value("${router.stip.shared-counter:true}") boolean shared,
            ObjectProvider<javax.sql.DataSource> dataSource) {
        if (!shared) {
            org.slf4j.LoggerFactory.getLogger(RouterConfiguration.class).warn("STIP con acumulado EN MEMORIA "
                    + "(router.stip.shared-counter=false): con varias instancias el limite diario se multiplica");
            return new dev.miniswitch.router.routing.StipCounter.InMemory();
        }
        javax.sql.DataSource ds = dataSource.getIfAvailable();
        if (ds == null) {
            throw new IllegalStateException("router.stip.shared-counter=true necesita la base del router "
                    + "(ROUTER_DB_URL); solo en desarrollo: router.stip.shared-counter=false");
        }
        return new dev.miniswitch.router.adapter.JdbcStipCounter(
                org.springframework.jdbc.core.simple.JdbcClient.create(ds));
    }

    /** Purga diaria de acumulados viejos (solo con el acumulado compartido). */
    @Bean
    StipPurgeJob stipPurgeJob(dev.miniswitch.router.routing.StipCounter counter,
            @Value("${router.stip.business-zone:America/Argentina/Buenos_Aires}") String zone) {
        return new StipPurgeJob(counter, java.time.ZoneId.of(zone));
    }

    public record StipPurgeJob(dev.miniswitch.router.routing.StipCounter counter, java.time.ZoneId zone) {
        @org.springframework.scheduling.annotation.Scheduled(cron = "${router.stip.purge-cron:0 15 4 * * *}")
        public void run() {
            if (counter instanceof dev.miniswitch.router.adapter.JdbcStipCounter jdbc) {
                try {
                    jdbc.purgeBefore(java.time.LocalDate.now(zone).minusDays(7));
                } catch (RuntimeException e) {
                    org.slf4j.LoggerFactory.getLogger(StipPurgeJob.class)
                            .error("fallo la purga del acumulado STIP", e);
                }
            }
        }
    }

    /**
     * STIP (spec M2): limites reducidos y nunca con PIN. El advice se guarda en Kafka antes de responder 00.
     */
    @Bean
    RouterService routerService(RoutingTable table, GrpcIssuerGateway issuers, RouterProperties p,
            KafkaTemplate<Object, Object> template, tools.jackson.databind.ObjectMapper json,
            @Value("${router.stip.enabled:true}") boolean stipEnabled,
            @Value("${router.stip.per-transaction-limit:20000}") long perTxn,
            @Value("${router.stip.daily-limit:50000}") long daily,
            @Value("${router.stip.business-zone:America/Argentina/Buenos_Aires}") String zone,
            dev.miniswitch.router.routing.StipCounter counter) {
        var stip = new dev.miniswitch.router.routing.StandInProcessor(stipEnabled, perTxn, daily,
                java.time.Clock.system(java.time.ZoneId.of(zone)), counter);
        var advices = new dev.miniswitch.router.adapter.KafkaAdviceSink(template, json, java.time.Duration.ofSeconds(2));
        return new RouterService(() -> table, issuers, p.issuerDeadline(), stip, advices);
    }

    /**
     * Factory de los consumidores SAF (reversos y advices de STIP, ADR 0007): reintento infinito con backoff exponencial sin confirmar
     * el offset; los errores que no se arreglan reintentando (formato, JSON invalido) van a la DLT.
     */
    @Bean
    ConcurrentKafkaListenerContainerFactory<Object, Object> reversalListenerFactory(
            ConcurrentKafkaListenerContainerFactoryConfigurer configurer,
            ConsumerFactory<Object, Object> consumerFactory, KafkaTemplate<Object, Object> template,
            @Value("${router.reversals.backoff-initial:500ms}") java.time.Duration initial,
            @Value("${router.reversals.backoff-max:30s}") java.time.Duration max) {
        var factory = new ConcurrentKafkaListenerContainerFactory<Object, Object>();
        configurer.configure(factory, consumerFactory);
        ExponentialBackOff backOff = new ExponentialBackOff(initial.toMillis(), 2.0);
        backOff.setMaxInterval(max.toMillis());
        backOff.setMaxElapsedTime(Long.MAX_VALUE);
        DefaultErrorHandler errors = new DefaultErrorHandler(
                new DeadLetterPublishingRecoverer(template,
                        (record, e) -> new org.apache.kafka.common.TopicPartition(record.topic() + ".DLT", -1)),
                backOff);
        errors.addNotRetryableExceptions(IssuerGateway.IssuerRejectedRequestException.class,
                tools.jackson.core.JacksonException.class, IllegalArgumentException.class);
        factory.setCommonErrorHandler(errors);
        return factory;
    }

    /** Factory de listeners con template de respuesta para {@code @SendTo} (request/reply). */
    @Bean
    ConcurrentKafkaListenerContainerFactory<Object, Object> kafkaListenerContainerFactory(
            ConcurrentKafkaListenerContainerFactoryConfigurer configurer,
            ConsumerFactory<Object, Object> consumerFactory, KafkaTemplate<Object, Object> template) {
        var factory = new ConcurrentKafkaListenerContainerFactory<Object, Object>();
        configurer.configure(factory, consumerFactory);
        factory.setReplyTemplate(template);
        return factory;
    }
}
