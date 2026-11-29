package dev.miniswitch.e2e;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.zaxxer.hikari.HikariDataSource;
import dev.miniswitch.api.Topics;
import dev.miniswitch.common.pan.Pan;
import dev.miniswitch.gateway.GatewayApplication;
import dev.miniswitch.issuer.IssuerAuthorizerApplication;
import dev.miniswitch.issuer.adapter.grpc.GrpcServerLifecycle;
import dev.miniswitch.issuer.adapter.jdbc.JdbcLedgerReader;
import dev.miniswitch.issuer.domain.FundingService;
import dev.miniswitch.router.RouterApplication;
import dev.miniswitch.simulator.Terminal;
import dev.miniswitch.vault.TokenVaultApplication;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.slf4j.LoggerFactory;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.web.client.RestClient;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.lifecycle.Startables;

import java.io.IOException;
import java.net.ServerSocket;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Pruebas de punta a punta sin mocks: Kafka y dos Postgres reales (Testcontainers) y los cuatro servicios con su
 * configuracion real, en el mismo proceso. La terminal simulada habla ISO 8583 por TCP con MAC y PIN block.
 *
 * <pre>terminal ─TCP─▶ gateway ─HTTP─▶ token-vault
 *                    gateway ─Kafka auth.requests─▶ router ─gRPC─▶ issuer ─▶ Postgres (ledger) ─outbox─▶ Kafka ledger.events
 *                    gateway ◀─Kafka auth.responses─ router</pre>
 *
 * Los servicios no leen su application.yml (en un mismo classpath se pisarian): cada uno recibe su configuracion
 * completa por propiedades, igual que en el contenedor por variables de entorno.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SwitchEndToEndIT {

    static final Pan PAN = Pan.of("4111111111111111");
    static final Pan PAN_SIN_FONDOS = Pan.of("5500000000000004");
    static final Pan PAN_SIN_RUTA = Pan.of("6011000000000004");
    /** Tarjeta solo para el bloqueo por intentos de PIN (no afecta a los demas escenarios). */
    static final Pan PAN_BLOQUEO = Pan.of("411111222222222" + dev.miniswitch.common.pan.Luhn.checkDigit("411111222222222"));
    static final char[] PIN = "1234".toCharArray();
    static final String ARS = "032";
    static final String APP_PASSWORD = "issuer-app-e2e-only";

    dev.miniswitch.tls.testing.TlsContainers.Kafka kafka;
    PostgreSQLContainer issuerDb;
    PostgreSQLContainer vaultDb;
    HikariDataSource issuerOwner;
    ConfigurableApplicationContext vault;
    ConfigurableApplicationContext issuer;
    ConfigurableApplicationContext router;
    ConfigurableApplicationContext gateway;
    int gatewayPort;
    JdbcClient db;
    final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    final AtomicInteger stans = new AtomicInteger(1);
    /** Reloj de la terminal fijo: dos mensajes con el mismo STAN tienen la misma clave y la misma huella. */
    final Clock terminalClock = Clock.fixed(Instant.parse("2026-11-25T15:00:00Z"),
            ZoneId.of("America/Argentina/Buenos_Aires"));

    @BeforeAll
    @SuppressWarnings("resource")
    void startSwitch() throws Exception {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        issuerDb = dev.miniswitch.tls.testing.TlsContainers.postgres(E2eTls.PKI, "issuer");
        vaultDb = dev.miniswitch.tls.testing.TlsContainers.postgres(E2eTls.PKI, "vault");
        Startables.deepStart(issuerDb, vaultDb).join();

        // Kafka con TLS y las ACL del switch: los topics los crea kafka/init.sh, igual que en el Compose.
        kafka = dev.miniswitch.tls.testing.TlsContainers.Kafka.start(E2eTls.PKI);

        // Base del emisor como en produccion: el owner migra, la app se conecta con un rol sin UPDATE/DELETE.
        issuerOwner = new HikariDataSource();
        issuerOwner.setJdbcUrl(E2eTls.jdbc(issuerDb, "issuer-authorizer", "issuer_owner"));
        issuerOwner.setUsername(issuerDb.getUsername());
        issuerOwner.setPassword(issuerDb.getPassword());
        db = JdbcClient.create(issuerOwner);
        db.sql("CREATE ROLE issuer_app LOGIN PASSWORD '" + APP_PASSWORD + "'").update();
        Flyway.configure().dataSource(issuerOwner).locations("classpath:db/migration/issuer").load().migrate();

        Map<String, String> vaultProps = E2eTls.httpsService("token-vault", "need", "services");
        vaultProps.putAll(Map.of(
                "spring.application.name", "token-vault",
                "spring.datasource.url", E2eTls.jdbc(vaultDb, "token-vault", "vault_owner"),
                "spring.datasource.username", vaultDb.getUsername(),
                "spring.datasource.password", vaultDb.getPassword(),
                "spring.flyway.enabled", "true",
                "spring.flyway.locations", "classpath:db/migration/vault",
                "vault.kek-base64", "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
                "vault.index-key-base64", "ZmVkY2JhOTg3NjU0MzIxMGZlZGNiYTk4NzY1NDMyMTA=")); // gitleaks:allow (clave fija solo de test)
        vault = start(TokenVaultApplication.class, vaultProps);
        int vaultPort = Integer.parseInt(vault.getEnvironment().getProperty("local.server.port"));

        int grpcPort = freePort();
        Map<String, String> issuerProps = E2eTls.service("issuer-authorizer");
        issuerProps.put("spring.application.name", "issuer-authorizer");
        issuerProps.put("spring.datasource.url", E2eTls.jdbc(issuerDb, "issuer-authorizer", "issuer_app"));
        issuerProps.put("spring.datasource.username", "issuer_app");
        issuerProps.put("spring.datasource.password", APP_PASSWORD);
        issuerProps.put("spring.flyway.enabled", "false");
        issuerProps.put("spring.kafka.bootstrap-servers", kafka.bootstrapServers());
        issuerProps.put("issuer.business-zone", "America/Argentina/Buenos_Aires");
        issuerProps.put("issuer.grpc-port", String.valueOf(grpcPort));
        issuerProps.put("issuer.outbox.relay-enabled", "true");
        issuerProps.put("issuer.outbox.poll-millis", "200");
        issuerProps.put("issuer.outbox.batch-size", "100");
        issuerProps.put("issuer.pin.vault-url", E2eTls.https(vaultPort));
        issuer = start(IssuerAuthorizerApplication.class, issuerProps);

        Map<String, String> routerProps = E2eTls.service("switch-router");
        routerProps.put("spring.application.name", "switch-router");
        // Base propia del router (acumulado de STIP compartido, ADR 0027): otra base en el mismo Postgres del emisor
        // para no sumar un contenedor; como en produccion, el owner migra y la app entra con router_app.
        // Con certificado de cliente (pg_ident): el router solo entra como router_owner (migra) o router_app.
        db.sql("CREATE ROLE router_owner LOGIN PASSWORD 'router-owner-e2e-only'").update();
        db.sql("CREATE DATABASE router OWNER router_owner").update();
        db.sql("CREATE ROLE router_app LOGIN PASSWORD 'router-app-e2e-only'").update();
        String routerDbUrl = E2eTls.jdbc(issuerDb, "switch-router", "router_app").replace("/issuer", "/router");
        routerProps.put("spring.datasource.url", routerDbUrl);
        routerProps.put("spring.datasource.username", "router_app");
        routerProps.put("spring.datasource.password", "router-app-e2e-only");
        routerProps.put("spring.flyway.enabled", "true");
        routerProps.put("spring.flyway.locations", "classpath:db/migration/router");
        routerProps.put("spring.flyway.url", E2eTls.jdbc(issuerDb, "switch-router", "router_owner").replace("/issuer", "/router"));
        routerProps.put("spring.flyway.user", "router_owner");
        routerProps.put("spring.flyway.password", "router-owner-e2e-only");
        routerProps.put("spring.kafka.bootstrap-servers", kafka.bootstrapServers());
        routerProps.put("spring.kafka.consumer.group-id", "switch-router");
        routerProps.put("spring.kafka.consumer.auto-offset-reset", "earliest");
        routerProps.put("router.issuer-deadline", "8s");
        routerProps.put("router.table-version", "e2e-1");
        routerProps.put("router.routes[0].prefix", "411111");
        routerProps.put("router.routes[0].issuer", "issuer-a");
        routerProps.put("router.routes[1].prefix", "550000");
        routerProps.put("router.routes[1].issuer", "issuer-a");
        routerProps.put("router.issuers.issuer-a", "localhost:" + grpcPort);
        routerProps.put("router.reversals.backoff-initial", "200ms");
        routerProps.put("router.reversals.backoff-max", "1s");
        router = start(RouterApplication.class, routerProps);

        gatewayPort = freePort();
        Map<String, String> gatewayProps = E2eTls.service("acquirer-gateway");
        gatewayProps.putAll(Map.of(
                "spring.application.name", "acquirer-gateway",
                "spring.autoconfigure.exclude", NO_DATABASE,
                "spring.kafka.bootstrap-servers", kafka.bootstrapServers(),
                "spring.kafka.consumer.auto-offset-reset", "latest",
                "gateway.host", "127.0.0.1",
                "gateway.port", String.valueOf(gatewayPort),
                "gateway.router-timeout", "12s",
                "gateway.token-vault-url", E2eTls.https(vaultPort)));
        gateway = start(GatewayApplication.class, gatewayProps);

        waitForKafkaAssignments();

        // Alta de tarjetas: el emisor conoce el token (nunca el PAN), como en la emision real.
        // El alta la hace el provisionador (unico ademas del gateway que puede tokenizar, ADR 0018).
        RestClient vaultApi = E2eTls.client(E2eTls.PKI.service("demo-provisioner"), E2eTls.https(vaultPort));
        customer("ACC-E2E-1", PAN, tokenize(vaultApi, PAN), 50_000, 200_000);
        customer("ACC-E2E-2", PAN_SIN_FONDOS, tokenize(vaultApi, PAN_SIN_FONDOS), 1_000, 500_000);
        customer("ACC-E2E-3", PAN_BLOQUEO, tokenize(vaultApi, PAN_BLOQUEO), 10_000, 500_000);

        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        logs.start();
        root.addAppender(logs);
    }

    /** Sin base (gateway, router sin acumulado) y, como todo servicio que no es qr-service, sin Spring Security. */
    static final String NO_DATABASE = String.join(",",
            "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
            "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration", E2eTls.NO_SECURITY);

    private ConfigurableApplicationContext start(Class<?> app, Map<String, String> props) {
        Map<String, Object> all = new HashMap<>(props);
        all.put("spring.config.location", "optional:classpath:/e2e-sin-config/");
        all.put("server.port", "0");
        all.put("management.server.port", "0");
        all.put("spring.main.banner-mode", "off");
        all.put("spring.threads.virtual.enabled", "true");
        all.put("spring.kafka.producer.acks", "all");
        all.put("spring.kafka.producer.key-serializer", "org.apache.kafka.common.serialization.StringSerializer");
        all.put("spring.kafka.producer.value-serializer", "org.apache.kafka.common.serialization.StringSerializer");
        all.put("spring.kafka.consumer.key-deserializer", "org.apache.kafka.common.serialization.StringDeserializer");
        all.put("spring.kafka.consumer.value-deserializer", "org.apache.kafka.common.serialization.StringDeserializer");
        // Como argumentos (maxima precedencia), igual que las variables de entorno del contenedor.
        String[] args = all.entrySet().stream().map(e -> "--" + e.getKey() + "=" + e.getValue()).toArray(String[]::new);
        return new SpringApplicationBuilder(app).run(args);
    }

    private void waitForKafkaAssignments() {
        @SuppressWarnings("unchecked")
        ConcurrentMessageListenerContainer<String, String> replies =
                gateway.getBean("repliesContainer", ConcurrentMessageListenerContainer.class);
        KafkaListenerEndpointRegistry registry = router.getBean(KafkaListenerEndpointRegistry.class);
        await().atMost(Duration.ofSeconds(60)).until(() ->
                replies.getAssignedPartitions() != null && !replies.getAssignedPartitions().isEmpty()
                        && registry.getListenerContainers().stream().allMatch(c ->
                        c.getAssignedPartitions() != null && !c.getAssignedPartitions().isEmpty()));
    }

    private static String tokenize(RestClient vaultApi, Pan pan) {
        @SuppressWarnings("unchecked")
        Map<String, String> r = vaultApi.post().uri("/v1/tokens").body(Map.of("pan", pan.reveal()))
                .retrieve().body(Map.class);
        return r.get("token");
    }

    /**
     * Alta de tarjeta como en la emision: el emisor guarda el token y el PVV (calculado en el HSM a partir del PIN
     * cifrado; el PIN y el PAN nunca llegan al emisor). PIN de todas las tarjetas de prueba: 1234.
     */
    private void customer(String account, Pan pan, String token, long balance, long dailyLimit) {
        db.sql("INSERT INTO account (account_id, kind, currency, daily_limit_minor) VALUES (:a, 'CUSTOMER', '032', :l)")
                .param("a", account).param("l", dailyLimit).update();
        db.sql("INSERT INTO card (pan_token, account_id) VALUES (:t, :a)").param("t", token).param("a", account).update();
        dev.miniswitch.hsm.HsmMock hsm = dev.miniswitch.hsm.HsmMock.withAllDevKeys();
        var tpk = dev.miniswitch.crypto.KeyAlias.terminalPinKey("EMISION1");
        var zpk = dev.miniswitch.crypto.KeyAlias.zonePinKey("switch-issuer");
        String pvv = hsm.generatePvv(hsm.translate(hsm.encryptPinAtTerminal(PIN, pan, tpk), pan, tpk, zpk), pan, zpk,
                new dev.miniswitch.crypto.KeyAlias("pvk/issuer-a"), 1);
        db.sql("INSERT INTO card_pin (pan_token, pvv, pvki) VALUES (:t, :p, 1)").param("t", token).param("p", pvv).update();
        issuer.getBean(FundingService.class).fund(account, balance, "alta-" + account);
    }

    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    private Terminal terminal(String id, int firstStan) throws IOException {
        return new Terminal(id, "localhost", gatewayPort, 30_000, firstStan, terminalClock, E2eTls.terminal(id));
    }

    private long holds(String account) {
        return db.sql("SELECT count(*) FROM hold WHERE account_id = :a").param("a", account).query(Long.class).single();
    }

    private long available(String account) {
        return db.sql("SELECT coalesce(sum(amount_minor), 0) FROM ledger_entry WHERE account_id = :a")
                .param("a", account).query(Long.class).single();
    }

    @AfterAll
    void stopSwitch() {
        ((Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)).detachAppender(logs);
        for (ConfigurableApplicationContext c : new ConfigurableApplicationContext[]{gateway, router, issuer, vault}) {
            if (c != null) {
                c.close();
            }
        }
        if (issuerOwner != null) {
            issuerOwner.close();
        }
        if (kafka != null) {
            kafka.close();
        }
        for (var c : List.of(Optional.ofNullable(issuerDb), Optional.ofNullable(vaultDb))) {
            c.ifPresent(org.testcontainers.lifecycle.Startable::stop);
        }
    }

    // ---------------------------------------------------------------------------------------------------------

    @Test
    @Order(1)
    void retiroAprobadoDePuntaAPunta() throws Exception {
        long antes = available("ACC-E2E-1");
        Terminal.Result r;
        try (Terminal t = terminal("ATME2E01", stans.getAndAdd(10))) {
            r = t.withdraw(PAN, PIN, 10_000, ARS);
        }
        assertThat(r.responseCode()).isEqualTo("00");
        assertThat(r.macValid()).as("0210 firmado con la TAK de la terminal").isTrue();
        assertThat(r.authId()).isNotBlank();

        assertThat(available("ACC-E2E-1")).isEqualTo(antes - 10_000);
        assertThat(holds("ACC-E2E-1")).isEqualTo(1);
        JdbcLedgerReader ledger = issuer.getBean(JdbcLedgerReader.class);
        assertThat(ledger.totalSum()).as("doble entrada").isZero();
        assertThat(ledger.verifyChain().valid()).as("cadena de hash").isTrue();
    }

    @Test
    @Order(2)
    void laRetransmisionDeLaTerminalDevuelveLaMismaRespuestaSinSegundoEfecto() throws Exception {
        long holdsAntes = holds("ACC-E2E-1");
        long antes = available("ACC-E2E-1");
        try (Terminal t = terminal("ATME2E02", stans.getAndAdd(10))) {
            Terminal.Result original = t.withdraw(PAN, PIN, 2_500, ARS);
            Terminal.Result reintento = t.retransmitLast();
            assertThat(original.responseCode()).isEqualTo("00");
            assertThat(reintento.responseCode()).isEqualTo("00");
            assertThat(reintento.authId()).isEqualTo(original.authId());
        }
        assertThat(holds("ACC-E2E-1")).isEqualTo(holdsAntes + 1);
        assertThat(available("ACC-E2E-1")).isEqualTo(antes - 2_500);
    }

    @Test
    @Order(3)
    void fondosInsuficientesConsultaDeSaldoYLimites() throws Exception {
        try (Terminal t = terminal("ATME2E03", stans.getAndAdd(10))) {
            Terminal.Result sinFondos = t.withdraw(PAN_SIN_FONDOS, PIN, 5_000, ARS);
            assertThat(sinFondos.responseCode()).isEqualTo("51");
            assertThat(sinFondos.macValid()).isTrue();

            long journalsAntes = db.sql("SELECT count(*) FROM ledger_journal").query(Long.class).single();
            Terminal.Result consulta = t.balanceInquiry(PAN, PIN, ARS);
            assertThat(consulta.responseCode()).isEqualTo("00");
            assertThat(db.sql("SELECT count(*) FROM ledger_journal").query(Long.class).single())
                    .as("la consulta no genera asientos").isEqualTo(journalsAntes);
        }
        assertThat(holds("ACC-E2E-2")).isZero();
    }

    @Test
    @Order(4)
    void macAdulteradoSeRechazaSinLlegarAlEmisor() throws Exception {
        long procesadosAntes = db.sql("SELECT count(*) FROM processed_message").query(Long.class).single();
        try (Terminal t = terminal("ATME2E04", stans.getAndAdd(10))) {
            Terminal.Result r = t.withdrawWithTamperedMac(PAN, PIN, 1_000, ARS);
            assertThat(r.responseCode()).isEqualTo("63");
            assertThat(r.macValid()).as("los rechazos de seguridad no se firman").isFalse();
        }
        assertThat(db.sql("SELECT count(*) FROM processed_message").query(Long.class).single())
                .as("teorema 7: MAC invalido no tiene efecto").isEqualTo(procesadosAntes);
    }

    @Test
    @Order(5)
    void binSinRutaResponde92() throws Exception {
        try (Terminal t = terminal("ATME2E05", stans.getAndAdd(10))) {
            assertThat(t.withdraw(PAN_SIN_RUTA, PIN, 1_000, ARS).responseCode()).isEqualTo("92");
        }
    }

    @Test
    @Order(6)
    void elOutboxPublicaLosEventosDelLedgerEnKafka() {
        // El test lee como kafka-admin: ningun servicio tiene permiso de leer ledger.events salvo la conciliacion.
        Properties p = new Properties();
        p.putAll(kafka.clientProperties(E2eTls.PKI.service("kafka-admin"), "kafka-admin"));
        p.put(ConsumerConfig.GROUP_ID_CONFIG, "e2e-ledger-" + System.nanoTime());
        p.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        p.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        p.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        List<ConsumerRecord<String, String>> received = new ArrayList<>();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(p)) {
            consumer.subscribe(List.of(Topics.LEDGER_EVENTS));
            await().atMost(Duration.ofSeconds(30)).until(() -> {
                consumer.poll(Duration.ofMillis(500)).forEach(received::add);
                return received.stream().filter(r -> "ACC-E2E-1".equals(r.key())).count() >= 2;
            });
        }
        assertThat(received).allSatisfy(r -> {
            assertThat(r.headers().lastHeader("event-id")).isNotNull();
            assertThat(r.value()).doesNotContain(PAN.reveal());
        });
        assertThat(received).anySatisfy(r ->
                assertThat(new String(r.headers().lastHeader("event-type").value())).isEqualTo("HoldPlaced"));
        await().atMost(Duration.ofSeconds(10)).until(() ->
                db.sql("SELECT count(*) FROM outbox_event WHERE published_at IS NULL").query(Long.class).single() == 0);
    }

    @Test
    @Order(7)
    void unaTransaccionSeSigueEnLosLogsDeTodosLosServiciosPorTraceIdYRrn() throws Exception {
        logs.list.clear();
        Terminal.Result r;
        try (Terminal t = terminal("ATME2E07", stans.getAndAdd(10))) {
            r = t.withdraw(PAN, PIN, 1_000, ARS);
        }
        assertThat(r.responseCode()).isEqualTo("00");

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            List<ILoggingEvent> deLaTransaccion = List.copyOf(logs.list).stream()
                    .filter(e -> r.rrn().equals(e.getMDCPropertyMap().get("rrn")))
                    .toList();
            Set<String> servicios = deLaTransaccion.stream().map(e -> serviceOf(e.getLoggerName()))
                    .collect(Collectors.toSet());
            assertThat(servicios).as("logs con el mismo rrn").contains("gateway", "router", "issuer");
            Set<String> traceIds = deLaTransaccion.stream().map(e -> e.getMDCPropertyMap().get("traceId"))
                    .collect(Collectors.toCollection(HashSet::new));
            assertThat(traceIds).as("una sola traza atraviesa Kafka y gRPC").hasSize(1).doesNotContainNull();
        });
    }

    /**
     * P1 (spec preparacion-m4): el HoldPlaced de un retiro llega a ledger.events con el traceparent de la misma traza
     * que la autorizacion (antes el relay abria una traza nueva y no se podia seguir hasta la conciliacion).
     */
    @Test
    @Order(8)
    void elEventoDelOutboxSigueLaTrazaDeLaAutorizacion() throws Exception {
        logs.list.clear();
        Terminal.Result r;
        try (Terminal t = terminal("ATME2E08", stans.getAndAdd(10))) {
            r = t.withdraw(PAN, PIN, 1_000, ARS);
        }
        assertThat(r.responseCode()).isEqualTo("00");
        String traceId = await().atMost(Duration.ofSeconds(5)).until(() -> List.copyOf(logs.list).stream()
                .filter(e -> r.rrn().equals(e.getMDCPropertyMap().get("rrn"))
                        && e.getLoggerName().startsWith("dev.miniswitch.issuer"))
                .map(e -> e.getMDCPropertyMap().get("traceId")).filter(java.util.Objects::nonNull)
                .findFirst().orElse(null), java.util.Objects::nonNull);

        Properties p = new Properties();
        p.putAll(kafka.clientProperties(E2eTls.PKI.service("kafka-admin"), "kafka-admin"));
        p.put(ConsumerConfig.GROUP_ID_CONFIG, "e2e-traza-" + System.nanoTime());
        p.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        p.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        p.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        java.util.concurrent.atomic.AtomicReference<ConsumerRecord<String, String>> hold = new java.util.concurrent.atomic.AtomicReference<>();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(p)) {
            consumer.subscribe(List.of(Topics.LEDGER_EVENTS));
            await().atMost(Duration.ofSeconds(30)).until(() -> {
                consumer.poll(Duration.ofMillis(500)).forEach(rec -> {
                    // jsonb::text escribe {"rrn": "..."} (con espacio): se busca el RRN, que es unico
                    if (rec.value().contains(r.rrn())
                            && "HoldPlaced".equals(new String(rec.headers().lastHeader("event-type").value()))) {
                        hold.set(rec);
                    }
                });
                return hold.get() != null;
            });
        }
        var header = hold.get().headers().lastHeader("traceparent");
        assertThat(header).as("el evento lleva traceparent").isNotNull();
        assertThat(new String(header.value()).split("-")[1]).as("misma traza que la autorizacion").isEqualTo(traceId);
    }

    private static String serviceOf(String logger) {
        if (logger.startsWith("dev.miniswitch.gateway")) {
            return "gateway";
        }
        if (logger.startsWith("dev.miniswitch.router")) {
            return "router";
        }
        if (logger.startsWith("dev.miniswitch.issuer")) {
            return "issuer";
        }
        return logger;
    }

    @Test
    @Order(20)
    void elPanNuncaApareceEnLosLogsDeNingunServicio() {
        assertThat(List.copyOf(logs.list)).allSatisfy(e -> {
            assertThat(e.getFormattedMessage()).doesNotContain(PAN.reveal()).doesNotContain(PAN_SIN_FONDOS.reveal());
            assertThat(String.valueOf(e.getMDCPropertyMap())).doesNotContain(PAN.reveal());
        });
    }

    @Test
    @Order(12)
    void cadaServicioExponeSusMetricasDeNegocioParaElDashboard() throws Exception {
        Map<String, String> scraped = new HashMap<>();
        for (var e : Map.of("acquirer-gateway", gateway, "switch-router", router, "issuer-authorizer", issuer,
                "token-vault", vault).entrySet()) {
            var env = e.getValue().getEnvironment();
            String port = env.getProperty("local.management.port", env.getProperty("local.server.port"));
            String body = RestClient.create("http://127.0.0.1:" + port).get().uri("/actuator/prometheus")
                    .retrieve().body(String.class);
            scraped.put(e.getKey(), body);
            java.nio.file.Files.createDirectories(java.nio.file.Path.of("target", "metrics"));
            java.nio.file.Files.writeString(java.nio.file.Path.of("target", "metrics", e.getKey() + ".prom"), body);
        }
        assertThat(scraped.get("acquirer-gateway"))
                .contains("switch_gateway_message_seconds_count{")
                .contains("outcome=\"approved\"")
                .contains("response_code=\"63\"")
                .contains("switch_gateway_message_seconds_bucket{")
                .contains("http_client_requests_seconds_count{");
        assertThat(scraped.get("switch-router")).contains("switch_router_route_seconds_count{")
                .contains("response_code=\"92\"");
        assertThat(scraped.get("issuer-authorizer"))
                .contains("switch_issuer_authorization_seconds_count{")
                .contains("transaction_type=\"withdrawal\"")
                .contains("switch_issuer_approved_amount_minor_units_sum{")
                .contains("switch_outbox_pending_events")
                .contains("hikaricp_connections_active");
        assertThat(scraped.get("acquirer-gateway")).contains("switch_gateway_reversals_total{")
                .contains("origin=\"terminal\"").contains("origin=\"issuer_unavailable\"")
                .contains("switch_gateway_saf_pending_reversals");
        assertThat(scraped.get("switch-router")).contains("switch_router_reversal_seconds_count{");
        assertThat(scraped.get("issuer-authorizer")).contains("switch_issuer_reversal_seconds_count{")
                .contains("effect=\"released\"").contains("effect=\"tombstone\"");
        assertThat(scraped.get("token-vault")).contains("http_server_requests_seconds_count{");
        assertThat(scraped.values()).allSatisfy(body -> assertThat(body).doesNotContain(PAN.reveal()));
    }


    // ---------------------------------------------------------------- M2: reversos de punta a punta

    private long holdsWithStatus(String account, String status) {
        return db.sql("SELECT count(*) FROM hold WHERE account_id = :a AND status = :s")
                .param("a", account).param("s", status).query(Long.class).single();
    }

    @Test
    @Order(9)
    void elReversoDeLaTerminalLiberaElHoldAtravesDelSaf() throws Exception {
        long antes = available("ACC-E2E-1");
        long liberadosAntes = holdsWithStatus("ACC-E2E-1", "RELEASED");
        try (Terminal t = terminal("ATME2E11", stans.getAndAdd(10))) {
            assertThat(t.withdraw(PAN, PIN, 4_000, ARS).responseCode()).isEqualTo("00");
            assertThat(available("ACC-E2E-1")).isEqualTo(antes - 4_000);
            // la terminal no pudo dispensar: 0420 con motivo 22
            Terminal.Result ack = t.reverseLast("22");
            assertThat(ack.responseCode()).isEqualTo("00");
            assertThat(ack.macValid()).isTrue();
            // el 0421 (repeticion del SAF de la terminal) es idempotente
            assertThat(t.repeatLastReversal("22").responseCode()).isEqualTo("00");
        }
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            assertThat(available("ACC-E2E-1")).isEqualTo(antes);
            assertThat(holdsWithStatus("ACC-E2E-1", "RELEASED")).isEqualTo(liberadosAntes + 1);
        });
        assertThat(issuer.getBean(JdbcLedgerReader.class).totalSum()).isZero();
        assertThat(issuer.getBean(JdbcLedgerReader.class).verifyChain().valid()).isTrue();
    }

    @Test
    @Order(10)
    void emisorCaido91ReversoAutomaticoYLaOriginalReintentadaSeRechazaCon12() throws Exception {
        GrpcServerLifecycle grpc = issuer.getBean(GrpcServerLifecycle.class);
        long holdsAntes = holds("ACC-E2E-1");
        try (Terminal t = terminal("ATME2E12", stans.getAndAdd(10))) {
            grpc.stop();
            try {
                Terminal.Result caido = t.withdraw(PAN, PIN, 1_000, ARS);
                assertThat(caido.responseCode()).isEqualTo("91");
                assertThat(caido.macValid()).isTrue();
            } finally {
                grpc.start();
            }
            // El 0420 automatico estaba en el SAF (Kafka): el router lo reintenta hasta que el emisor vuelve.
            await().atMost(Duration.ofSeconds(30)).until(() -> db.sql("""
                            SELECT count(*) FROM processed_message
                             WHERE terminal_id = 'ATME2E12' AND mti_base = '0420'""").query(Long.class).single() == 1);
            assertThat(db.sql("""
                            SELECT response_code FROM processed_message
                             WHERE terminal_id = 'ATME2E12' AND mti_base = '0200'""").query(String.class).single())
                    .as("lapida: el emisor nunca vio la original").isEqualTo("12");
            // La terminal reintenta el mismo 0200: se rechaza con 12 sin efecto (teorema 3).
            assertThat(t.retransmitLast().responseCode()).isEqualTo("12");
        }
        assertThat(holds("ACC-E2E-1")).isEqualTo(holdsAntes);
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            try (Terminal t = terminal("ATME2E13", stans.getAndAdd(10))) {
                assertThat(t.withdraw(PAN, PIN, 1_000, ARS).responseCode()).isEqualTo("00");
            }
        });
    }

    // ---------------------------------------------------------------- PIN (propuesta A), STIP y reverso parcial

    @Test
    @Order(13)
    void elPinSeVerificaEnElCdeYTresFallosBloqueanLaTarjeta() throws Exception {
        char[] incorrecto = "9999".toCharArray();
        try (Terminal t = terminal("ATME2E14", stans.getAndAdd(10))) {
            assertThat(t.withdraw(PAN_BLOQUEO, incorrecto, 1_000, ARS).responseCode()).isEqualTo("55");
            assertThat(t.withdraw(PAN_BLOQUEO, PIN, 1_000, ARS).responseCode()).as("el correcto resetea").isEqualTo("00");
            assertThat(t.withdraw(PAN_BLOQUEO, incorrecto, 1_000, ARS).responseCode()).isEqualTo("55");
            assertThat(t.withdraw(PAN_BLOQUEO, incorrecto, 1_000, ARS).responseCode()).isEqualTo("55");
            assertThat(t.withdraw(PAN_BLOQUEO, incorrecto, 1_000, ARS).responseCode()).isEqualTo("75");
            assertThat(t.withdraw(PAN_BLOQUEO, PIN, 1_000, ARS).responseCode())
                    .as("bloqueada: ni el PIN correcto").isEqualTo("75");
        }
        assertThat(available("ACC-E2E-3")).isEqualTo(9_000);
        // cada verificacion paso por el CDE: el vault la audito y la conto
        String port = vault.getEnvironment().getProperty("local.management.port",
                vault.getEnvironment().getProperty("local.server.port"));
        String metrics = RestClient.create("http://127.0.0.1:" + port).get().uri("/actuator/prometheus")
                .retrieve().body(String.class);
        assertThat(metrics).contains("switch_vault_pin_verify_total{").contains("outcome=\"mismatch\"")
                .contains("outcome=\"match\"");
    }

    @Test
    @Order(14)
    void elReversoParcialLiberaSoloLoQueNoSeDispenso() throws Exception {
        long antes = available("ACC-E2E-1");
        try (Terminal t = terminal("ATME2E15", stans.getAndAdd(10))) {
            assertThat(t.withdraw(PAN, PIN, 10_000, ARS).responseCode()).isEqualTo("00");
            Terminal.Result ack = t.partialReversal(4_000);
            assertThat(ack.responseCode()).isEqualTo("00");
            assertThat(ack.macValid()).isTrue();
        }
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            assertThat(available("ACC-E2E-1")).isEqualTo(antes - 4_000);
            assertThat(db.sql("SELECT amount_minor FROM hold WHERE terminal_id = 'ATME2E15'")
                    .query(Long.class).single()).isEqualTo(4_000);
        });
        assertThat(issuer.getBean(JdbcLedgerReader.class).totalSum()).isZero();
    }

    @Test
    @Order(15)
    void conElEmisorCaidoStipApruebaCompraSinPinYElAdviceLlegaAlVolver() throws Exception {
        GrpcServerLifecycle grpc = issuer.getBean(GrpcServerLifecycle.class);
        grpc.stop();
        Terminal.Result compra;
        try (Terminal t = terminal("POSE2E16", stans.getAndAdd(10))) {
            compra = t.purchaseWithoutPin(PAN, 5_000, ARS);
            assertThat(compra.responseCode()).as("STIP").isEqualTo("00");
            assertThat(compra.authId()).startsWith("S");
            assertThat(compra.macValid()).isTrue();
            assertThat(t.withdraw(PAN, PIN, 1_000, ARS).responseCode())
                    .as("con PIN no hay STIP: sin emisor no se puede verificar").isEqualTo("91");
        } finally {
            grpc.start();
        }
        // el advice 0120 estaba en Kafka: al volver el emisor se registra el hold forzado
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(db.sql("SELECT count(*) FROM hold WHERE terminal_id = 'POSE2E16' AND stand_in")
                        .query(Long.class).single()).isEqualTo(1));
        assertThat(db.sql("""
                        SELECT authorization_id FROM processed_message
                         WHERE terminal_id = 'POSE2E16' AND mti_base = '0200' AND stan = :s""").param("s", compra.stan())
                        .query(String.class).single())
                .as("la original queda aprobada por STIP con el mismo codigo").isEqualTo(compra.authId());
        assertThat(issuer.getBean(JdbcLedgerReader.class).totalSum()).isZero();
        assertThat(issuer.getBean(JdbcLedgerReader.class).verifyChain().valid()).isTrue();
    }
}
