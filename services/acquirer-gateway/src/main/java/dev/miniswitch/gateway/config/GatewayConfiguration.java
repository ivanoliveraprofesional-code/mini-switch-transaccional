package dev.miniswitch.gateway.config;

import tools.jackson.databind.ObjectMapper;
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
    TokenizationClient tokenizationClient(GatewayProperties props, RestClient.Builder http,
                                          org.springframework.beans.factory.ObjectProvider<io.micrometer.core.instrument.MeterRegistry> meters) {
        // Builder de Spring Boot: instrumentado (span HTTP + traceparent/baggage hacia token-vault). Con respaldo en
        // la cache de tokens recientes si el vault no responde (ADR 0032).
        return new dev.miniswitch.gateway.processing.CachingTokenizationClient(
                new HttpTokenVaultClient(http.baseUrl(props.tokenVaultUrl()).build()),
                new dev.miniswitch.gateway.processing.TokenCache(props.tokenCacheTtl(), props.tokenCacheMaxEntries(),
                        java.time.Clock.systemUTC()),
                meters.getIfAvailable());
    }

    /** Warm-up (spec preparacion-m4): handshake mTLS con el vault, sin tokenizar nada. */
    @Bean
    dev.miniswitch.observability.WarmUp gatewayVaultWarmUp(TokenizationClient vault) {
        return dev.miniswitch.observability.WarmUp.of("vault", () -> {
            TokenizationClient real = vault instanceof dev.miniswitch.gateway.processing.CachingTokenizationClient c
                    ? c.delegate() : vault;
            if (real instanceof dev.miniswitch.gateway.adapter.HttpTokenVaultClient http) {
                http.warmUp();
            }
            return null;
        });
    }

    /**
     * Warm-up: conexion SASL_SSL del productor, metadatos de auth.requests y, sobre todo, la asignacion de las
     * particiones de auth.responses al contenedor de respuestas: sin ella la primera respuesta no llega a tiempo.
     */
    @Bean
    dev.miniswitch.observability.WarmUp gatewayKafkaWarmUp(ReplyingKafkaTemplate<String, String, String> template) {
        return dev.miniswitch.observability.WarmUp.of("kafka", () -> {
            template.partitionsFor(Topics.AUTH_REQUESTS);
            if (!template.waitForAssignment(Duration.ofSeconds(50))) {
                throw new java.util.concurrent.TimeoutException("auth.responses sin particiones asignadas");
            }
            return null;
        });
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

    /** Estado de las terminales (ADR 0030): alimentado desde terminal.status, entero antes de aceptar terminales. */
    @Bean
    dev.miniswitch.terminal.TerminalStatusBoard terminalStatusBoard() {
        return new dev.miniswitch.terminal.TerminalStatusBoard();
    }

    @Bean(destroyMethod = "close")
    dev.miniswitch.terminal.KafkaTerminalStatusFeed terminalStatusFeed(ConsumerFactory<String, String> cf,
            dev.miniswitch.terminal.TerminalStatusBoard board, ObjectMapper json) {
        return dev.miniswitch.terminal.KafkaTerminalStatusFeed.started(cf.getConfigurationProperties(), board, json);
    }

    @Bean(destroyMethod = "close")
    org.apache.kafka.clients.producer.Producer<String, String> terminalStatusProducer(ProducerFactory<String, String> pf) {
        return pf.createProducer();
    }

    @Bean
    dev.miniswitch.gateway.terminal.TerminalGuard terminalGuard(dev.miniswitch.terminal.TerminalStatusBoard board,
            org.apache.kafka.clients.producer.Producer<String, String> terminalStatusProducer, ObjectMapper json,
            MeterRegistry meters) {
        java.time.Clock clock = java.time.Clock.systemUTC();
        return new dev.miniswitch.gateway.terminal.TerminalGuard(board,
                new dev.miniswitch.gateway.terminal.TerminalRiskDetector(clock),
                dev.miniswitch.terminal.TerminalStatusPublisher.kafka(terminalStatusProducer, json, Duration.ofSeconds(5)),
                clock, meters);
    }

    @Bean
    MessageProcessor messageProcessor(HsmMock hsm, TokenizationClient vault, RouterClient router, GatewayProperties p,
                                      SwitchTelemetry telemetry, KafkaReversalSink reversals,
                                      dev.miniswitch.gateway.terminal.TerminalGuard guard) {
        return new MessageProcessor(new MessageAuthentication(hsm), hsm, vault, router,
                new KeyAlias(p.zonePinKey()), p.routerTimeout(), telemetry, reversals, guard);
    }

    @Bean
    SmartLifecycle isoServer(MessageProcessor processor, GatewayProperties p,
                             dev.miniswitch.tls.spring.SwitchTls tls, dev.miniswitch.gateway.terminal.TerminalGuard guard) {
        return new SmartLifecycle() {
            private IsoTcpServer server;

            @Override
            public void start() {
                // ADR 0030: no se aceptan terminales hasta conocer su estado (un reinicio no olvida una cuarentena).
                try {
                    if (!guard.board().awaitCaughtUp(p.terminalStatusTimeout())) {
                        throw new IllegalStateException("no se pudo leer el estado de las terminales (terminal.status) en "
                                + p.terminalStatusTimeout() + ": el gateway no acepta terminales sin conocerlo");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrumpido esperando el estado de las terminales", e);
                }
                // mTLS de terminales (ADR 0018): necesita la CA de terminales (SWITCH_TLS_TERMINAL_CA).
                server = new IsoTcpServer(processor, new FrameCodec(p.maxFrameLength()), p.maxConnections(),
                        (int) p.idleTimeout().toMillis(), tls.materialOrNull(), guard);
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
