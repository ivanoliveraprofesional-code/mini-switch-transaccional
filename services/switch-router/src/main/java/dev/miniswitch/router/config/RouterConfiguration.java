package dev.miniswitch.router.config;

import dev.miniswitch.router.adapter.GrpcIssuerGateway;
import dev.miniswitch.router.routing.RouterService;
import dev.miniswitch.router.routing.RoutingTable;
import io.grpc.ManagedChannel;
import io.micrometer.core.instrument.binder.grpc.ObservationGrpcClientInterceptor;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.beans.factory.ObjectProvider;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import org.springframework.boot.autoconfigure.kafka.ConcurrentKafkaListenerContainerFactoryConfigurer;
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

@Configuration(proxyBeanMethods = false)
public class RouterConfiguration {

    @Bean
    RoutingTable routingTable(RouterProperties p) {
        return new RoutingTable(p.tableVersion(),
                p.routes().stream().map(r -> new RoutingTable.Route(r.prefix(), r.issuer())).toList());
    }

    @Bean(destroyMethod = "close")
    GrpcIssuerGateway issuerGateway(RouterProperties p, ObjectProvider<ObservationRegistry> observations) {
        // Interceptor de Micrometer: span de cliente gRPC + traceparent/baggage en la metadata.
        var tracing = new ObservationGrpcClientInterceptor(observations.getIfAvailable(() -> ObservationRegistry.NOOP));
        Map<String, ManagedChannel> channels = new HashMap<>();
        p.issuers().forEach((id, target) -> channels.put(id,
                NettyChannelBuilder.forTarget(target).usePlaintext().intercept(tracing).build()));
        return new GrpcIssuerGateway(channels);
    }

    /**
     * STIP (spec M2): limites reducidos y nunca con PIN. El advice se guarda en Kafka antes de responder 00.
     */
    @Bean
    RouterService routerService(RoutingTable table, GrpcIssuerGateway issuers, RouterProperties p,
            KafkaTemplate<Object, Object> template, com.fasterxml.jackson.databind.ObjectMapper json,
            @Value("${router.stip.enabled:true}") boolean stipEnabled,
            @Value("${router.stip.per-transaction-limit:20000}") long perTxn,
            @Value("${router.stip.daily-limit:50000}") long daily,
            @Value("${router.stip.business-zone:America/Argentina/Buenos_Aires}") String zone) {
        var stip = new dev.miniswitch.router.routing.StandInProcessor(stipEnabled, perTxn, daily,
                java.time.Clock.system(java.time.ZoneId.of(zone)));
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
                com.fasterxml.jackson.core.JsonProcessingException.class, IllegalArgumentException.class);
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
