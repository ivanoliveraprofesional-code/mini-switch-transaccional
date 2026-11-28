package dev.miniswitch.e2e;

import dev.miniswitch.common.pan.Pan;
import dev.miniswitch.common.terminal.TerminalStatus;
import dev.miniswitch.gateway.GatewayApplication;
import dev.miniswitch.simulator.Terminal;
import dev.miniswitch.terminal.TerminalStatusBoard;
import dev.miniswitch.terminal.TerminalStatusEvent;
import dev.miniswitch.tls.testing.TlsContainers;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.DockerClientFactory;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.ServerSocket;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Aislamiento de una terminal comprometida de punta a punta (spec terminal comprometida T7 y T8, ADR 0030), con Kafka
 * real (TLS + SCRAM + ACL) y dos instancias del gateway: la que detecta pone en cuarentena, la otra se entera por
 * {@code terminal.status} y corta la conexion que tenia abierta; un gateway que arranca despues ya la conoce; y el
 * release de operaciones (publicado por la conciliacion) la vuelve a habilitar.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TerminalAislamientoEndToEndIT {

    static final Pan PAN = Pan.of("4111111111111111");
    static final char[] PIN = "1234".toCharArray();

    TlsContainers.Kafka kafka;
    ConfigurableApplicationContext gatewayA;
    ConfigurableApplicationContext gatewayB;
    ConfigurableApplicationContext gatewayC;
    int portA;
    int portB;
    int portC;

    @BeforeAll
    void start() throws Exception {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        kafka = TlsContainers.Kafka.start(E2eTls.PKI);
        portA = freePort();
        portB = freePort();
        gatewayA = gateway(portA);
        gatewayB = gateway(portB);
    }

    @AfterAll
    void stop() {
        for (ConfigurableApplicationContext c : new ConfigurableApplicationContext[] {gatewayC, gatewayB, gatewayA}) {
            if (c != null) {
                SpringApplication.exit(c);
            }
        }
        if (kafka != null) {
            kafka.close();
        }
    }

    ConfigurableApplicationContext gateway(int port) {
        Map<String, String> p = E2eTls.service("acquirer-gateway");
        p.put("spring.application.name", "acquirer-gateway");
        p.put("spring.autoconfigure.exclude", SwitchEndToEndIT.NO_DATABASE);
        p.put("spring.kafka.bootstrap-servers", kafka.bootstrapServers());
        p.put("gateway.host", "127.0.0.1");
        p.put("gateway.port", String.valueOf(port));
        p.put("gateway.router-timeout", "3s");
        p.put("gateway.token-vault-url", "https://localhost:1"); // este test no tokeniza: nada llega tan lejos
        p.put("gateway.terminal-status-timeout", "60s");
        Map<String, Object> all = new HashMap<>(p);
        all.put("spring.config.location", "optional:classpath:/e2e-sin-config/");
        all.put("server.port", "0");
        all.put("management.server.port", "0");
        all.put("spring.main.banner-mode", "off");
        all.put("spring.kafka.producer.key-serializer", StringSerializer.class.getName());
        all.put("spring.kafka.producer.value-serializer", StringSerializer.class.getName());
        all.put("spring.kafka.consumer.key-deserializer", "org.apache.kafka.common.serialization.StringDeserializer");
        all.put("spring.kafka.consumer.value-deserializer", "org.apache.kafka.common.serialization.StringDeserializer");
        String[] args = all.entrySet().stream().map(e -> "--" + e.getKey() + "=" + e.getValue()).toArray(String[]::new);
        return new SpringApplicationBuilder(GatewayApplication.class).run(args);
    }

    static TerminalStatusBoard board(ConfigurableApplicationContext gateway) {
        return gateway.getBean(TerminalStatusBoard.class);
    }

    Terminal connect(String fieldTerminalId, String certificateOf, int port) throws IOException {
        return new Terminal(fieldTerminalId, "localhost", port, 3_000, 1, Clock.systemUTC(),
                E2eTls.terminal(certificateOf));
    }

    @Test
    void laCuarentenaDeUnaInstanciaAislaALaTerminalEnTodasYSobreviveAUnReinicio() throws Exception {
        // ATM00001 tiene una conexion abierta con el gateway B.
        Terminal enB = connect("ATM00001", "ATM00001", portB);

        // El certificado de ATM00001 manda, por el gateway A, un mensaje en nombre de ATM00002 (D2).
        try (Terminal suplantando = connect("ATM00002", "ATM00001", portA)) {
            assertThatThrownBy(() -> suplantando.withdraw(PAN, PIN, 10_000, "032")).isInstanceOf(IOException.class);
        }
        assertThat(board(gatewayA).status("ATM00001")).isEqualTo(TerminalStatus.QUARANTINED);
        assertThat(board(gatewayA).status("ATM00002")).isEqualTo(TerminalStatus.ACTIVE);

        // T7: el gateway B se entera por terminal.status y corta la conexion que tenia abierta.
        await().atMost(30, TimeUnit.SECONDS).until(() -> board(gatewayB).status("ATM00001") == TerminalStatus.QUARANTINED);
        assertThat(board(gatewayB).last("ATM00001")).get().satisfies(e -> {
            assertThat(e.reasons()).containsExactly("D2");
            assertThat(e.source()).isEqualTo("acquirer-gateway");
        });
        assertThatThrownBy(() -> enB.withdraw(PAN, PIN, 10_000, "032")).isInstanceOf(IOException.class);
        enB.close();
        try (Terminal nueva = connect("ATM00001", "ATM00001", portB)) {
            assertThatThrownBy(() -> nueva.withdraw(PAN, PIN, 10_000, "032")).as("se cierra sin leer el mensaje")
                    .isInstanceOf(IOException.class);
        }

        // T8: un gateway que arranca despues lee el topic entero antes de aceptar terminales.
        portC = freePort();
        gatewayC = gateway(portC);
        assertThat(board(gatewayC).caughtUp()).isTrue();
        assertThat(board(gatewayC).status("ATM00001")).isEqualTo(TerminalStatus.QUARANTINED);

        // Release de operaciones: lo publica la conciliacion (unica, con el gateway, que escribe terminal.status).
        var json = JsonMapper.builder().build();
        Map<String, Object> cfg = new HashMap<>(kafka.clientProperties(E2eTls.PKI.service("clearing-recon"),
                "clearing-recon"));
        cfg.put("key.serializer", StringSerializer.class.getName());
        cfg.put("value.serializer", StringSerializer.class.getName());
        try (var recon = new KafkaProducer<String, String>(cfg)) {
            recon.send(new ProducerRecord<>("terminal.status", "ATM00001", json.writeValueAsString(
                    new TerminalStatusEvent("ATM00001", TerminalStatus.ACTIVE, List.of(), Instant.now(), "ops"))))
                    .get(30, TimeUnit.SECONDS);
        }
        for (ConfigurableApplicationContext g : List.of(gatewayA, gatewayB, gatewayC)) {
            await().atMost(Duration.ofSeconds(30)).until(() -> board(g).admits("ATM00001"));
        }
    }

    private static int freePort() throws IOException {
        // nosemgrep: java.lang.security.audit.crypto.unencrypted-socket.unencrypted-socket -- solo reserva un puerto
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }
}
