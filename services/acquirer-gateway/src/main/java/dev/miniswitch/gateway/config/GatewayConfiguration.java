package dev.miniswitch.gateway.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.miniswitch.api.Topics;
import dev.miniswitch.crypto.KeyAlias;
import dev.miniswitch.gateway.adapter.HttpTokenVaultClient;
import dev.miniswitch.gateway.adapter.FileReversalJournal;
import dev.miniswitch.gateway.adapter.KafkaReversalSink;
import dev.miniswitch.gateway.adapter.KafkaRouterClient;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.kafka.core.KafkaTemplate;
import java.time.Duration;
import dev.miniswitch.gateway.processing.MessageProcessor;
import dev.miniswitch.gateway.processing.RouterClient;
import dev.miniswitch.gateway.processing.TokenizationClient;
import dev.miniswitch.gateway.tcp.IsoTcpServer;
import dev.miniswitch.hsm.HsmMock;
import dev.miniswitch.iso8583.FrameCodec;
import dev.miniswitch.iso8583.MessageAuthentication;
import dev.miniswitch.observability.SwitchTelemetry;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.kafka.requestreply.ReplyingKafkaTemplate;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.UUID;

@Configuration(proxyBeanMethods = false)
public class GatewayConfiguration {

    /** hsm-mock en proceso (M1). En el emulador AWS: Payment Cryptography detras de las mismas interfaces. */
    @Bean
    HsmMock hsm() {
        return HsmMock.withAllDevKeys();
    }

    @Bean
    TokenizationClient tokenizationClient(GatewayProperties props, RestClient.Builder http) {
        // Builder de Spring Boot: instrumentado (span HTTP + traceparent/baggage hacia token-vault).
        return new HttpTokenVaultClient(http.baseUrl(props.tokenVaultUrl()).build());
    }

    /**
     * Cada instancia escucha respuestas con su propio group id para recibir solo las suyas
     * (la correlacion la hace ReplyingKafkaTemplate por header).
     */
    @Bean
    ConcurrentMessageListenerContainer<String, String> repliesContainer(ConsumerFactory<String, String> cf) {
        var factory = new org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory<String, String>();
        factory.setConsumerFactory(cf);
        var container = factory.createContainer(Topics.AUTH_RESPONSES);
        container.getContainerProperties().setGroupId("gateway-replies-" + UUID.randomUUID());
        container.getContainerProperties().setObservationEnabled(true);
        container.setAutoStartup(false);
        return container;
    }

    @Bean
    ReplyingKafkaTemplate<String, String, String> replyingTemplate(ProducerFactory<String, String> pf,
            ConcurrentMessageListenerContainer<String, String> replies) {
        ReplyingKafkaTemplate<String, String, String> t = new ReplyingKafkaTemplate<>(pf, replies);
        t.setSharedReplyTopic(true);
        t.setObservationEnabled(true);
        return t;
    }

    @Bean
    RouterClient routerClient(ReplyingKafkaTemplate<String, String, String> template, ObjectMapper json) {
        return new KafkaRouterClient(template, json);
    }

    /** Template propio para el SAF de reversos (bean: asi Spring le inyecta la observacion y propaga la traza). */
    @Bean
    KafkaTemplate<String, String> reversalTemplate(ProducerFactory<String, String> pf) {
        KafkaTemplate<String, String> t = new KafkaTemplate<>(pf);
        t.setObservationEnabled(true);
        return t;
    }

    @Bean(destroyMethod = "close")
    KafkaReversalSink reversalSink(KafkaTemplate<String, String> reversalTemplate, ObjectMapper json,
                                   MeterRegistry meters, GatewayProperties p) {
        FileReversalJournal journal = p.safDir().isBlank() ? null : new FileReversalJournal(java.nio.file.Path.of(p.safDir()));
        if (journal == null) {
            org.slf4j.LoggerFactory.getLogger(GatewayConfiguration.class)
                    .warn("SAF de reversos sin journal (gateway.saf-dir vacio): no sobrevive a un reinicio");
        }
        return new KafkaReversalSink(reversalTemplate, json, meters, p.safCapacity(), Duration.ofSeconds(5),
                Duration.ofSeconds(30), journal);
    }

    @Bean
    MessageProcessor messageProcessor(HsmMock hsm, TokenizationClient vault, RouterClient router, GatewayProperties p,
                                      SwitchTelemetry telemetry, KafkaReversalSink reversals) {
        return new MessageProcessor(new MessageAuthentication(hsm), hsm, vault, router,
                new KeyAlias(p.zonePinKey()), p.routerTimeout(), telemetry, reversals);
    }

    @Bean
    SmartLifecycle isoServer(MessageProcessor processor, GatewayProperties p,
                             dev.miniswitch.tls.spring.SwitchTls tls) {
        return new SmartLifecycle() {
            private IsoTcpServer server;

            @Override
            public void start() {
                // mTLS de terminales (ADR 0018): necesita la CA de terminales (SWITCH_TLS_TERMINAL_CA).
                server = new IsoTcpServer(processor, new FrameCodec(p.maxFrameLength()), p.maxConnections(),
                        (int) p.idleTimeout().toMillis(), tls.materialOrNull());
                try {
                    server.start(p.host(), p.port());
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }

            @Override
            public void stop() {
                try {
                    if (server != null) {
                        server.close();
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                } finally {
                    server = null;
                }
            }

            @Override
            public boolean isRunning() {
                return server != null;
            }
        };
    }
}
