package dev.miniswitch.e2e;

import com.zaxxer.hikari.HikariDataSource;
import dev.miniswitch.api.Topics;
import dev.miniswitch.common.pan.Pan;
import dev.miniswitch.gateway.GatewayApplication;
import dev.miniswitch.invariants.InvariantChecker;
import dev.miniswitch.issuer.IssuerAuthorizerApplication;
import dev.miniswitch.issuer.domain.FundingService;
import dev.miniswitch.router.RouterApplication;
import dev.miniswitch.simulator.Terminal;
import dev.miniswitch.tls.testing.TlsContainers;
import dev.miniswitch.vault.TokenVaultApplication;
import eu.rekawek.toxiproxy.Proxy;
import eu.rekawek.toxiproxy.ToxiproxyClient;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.flywaydb.core.Flyway;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.Network;
import org.testcontainers.lifecycle.Startables;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.toxiproxy.ToxiproxyContainer;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.awaitility.Awaitility.await;

/**
 * El switch entero (vault, emisor, router, gateway) con Kafka y Postgres reales con TLS, y un Toxiproxy en cada tramo
 * que un escenario de caos rompe (spec M4, ADR 0031): router → emisor (gRPC), emisor → Postgres, gateway y emisor →
 * vault. Todo por {@code localhost}, que esta en los certificados de la PKI de test: el mTLS se verifica entero.
 * Kafka se "cae" pausando su contenedor. Cada escenario termina con el {@link InvariantChecker}.
 */
final class ChaosHarness implements AutoCloseable {

    static final Pan PAN = Pan.of("4111111111111111");          // con PVV (retiros con PIN)
    static final Pan PAN_SIN_PIN = Pan.of("4111110000000004");  // sin PVV (compras sin PIN, STIP y cache)
    static final Pan PAN_NUEVA = Pan.of("4111112222222220");    // nunca tokenizada: la cache no la conoce
    static final char[] PIN = "1234".toCharArray();
    static final String ARS = "032";
    static final String TOXIPROXY_IMAGE = "ghcr.io/shopify/toxiproxy:2.12.0";

    final Network net = Network.newNetwork();
    final PostgreSQLContainer issuerDb;
    final PostgreSQLContainer vaultDb;
    final TlsContainers.Kafka kafka;
    final ToxiproxyContainer toxi;
    final ToxiproxyClient toxics;
    final Proxy issuerGrpc;
    final Proxy issuerPostgres;
    final Proxy vaultHttp;
    final Proxy gatewayIso;
    final HikariDataSource issuerOwner;
    final JdbcClient db;
    final Path safDir;
    final int grpcPort;
    final int gatewayPort;
    final Map<String, String> gatewayProps;
    final Map<String, String> issuerProps;
    final AtomicInteger stans = new AtomicInteger((int) (System.currentTimeMillis() / 1000 % 500_000) + 1);
    final List<ConfigurableApplicationContext> apps = new ArrayList<>();
    ConfigurableApplicationContext vault;
    ConfigurableApplicationContext issuer;
    ConfigurableApplicationContext router;
    ConfigurableApplicationContext gateway;

    @SuppressWarnings("resource")
    ChaosHarness() throws Exception {
        issuerDb = TlsContainers.postgres(E2eTls.PKI, "issuer").withNetwork(net)
                .withNetworkAliases("issuerdb");
        vaultDb = TlsContainers.postgres(E2eTls.PKI, "vault");
        Startables.deepStart(issuerDb, vaultDb).join();
        kafka = TlsContainers.Kafka.start(E2eTls.PKI);

        issuerOwner = new HikariDataSource();
        issuerOwner.setJdbcUrl(E2eTls.jdbc(issuerDb, "issuer-authorizer", "issuer_owner"));
        issuerOwner.setUsername(issuerDb.getUsername());
        issuerOwner.setPassword(issuerDb.getPassword());
        db = JdbcClient.create(issuerOwner);
        db.sql("CREATE ROLE issuer_app LOGIN PASSWORD 'issuer-app-caos'").update();
        db.sql("CREATE ROLE router_owner LOGIN PASSWORD 'router-owner-caos'").update();
        db.sql("CREATE DATABASE router OWNER router_owner").update();
        db.sql("CREATE ROLE router_app LOGIN PASSWORD 'router-app-caos'").update();
        Flyway.configure().dataSource(issuerOwner).locations("classpath:db/migration/issuer").load().migrate();

        Map<String, String> vaultProps = E2eTls.httpsService("token-vault", "need", "services");
        vaultProps.putAll(Map.of("spring.application.name", "token-vault",
                "spring.datasource.url", E2eTls.jdbc(vaultDb, "token-vault", "vault_owner"),
                "spring.datasource.username", vaultDb.getUsername(),
                "spring.datasource.password", vaultDb.getPassword(),
                "spring.flyway.enabled", "true",
                "spring.flyway.locations", "classpath:db/migration/vault",
                "vault.kek-base64", "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
                "vault.index-key-base64", "ZmVkY2JhOTg3NjU0MzIxMGZlZGNiYTk4NzY1NDMyMTA=")); // gitleaks:allow (clave fija solo de test)
        vault = start(TokenVaultApplication.class, vaultProps);
        int vaultPort = Integer.parseInt(vault.getEnvironment().getProperty("local.server.port"));
        grpcPort = freePort();
        gatewayPort = freePort();

        // Toxiproxy llega a los servicios del proceso del test por el host y a Postgres por la red de Docker.
        org.testcontainers.Testcontainers.exposeHostPorts(grpcPort, vaultPort, gatewayPort);
        toxi = new ToxiproxyContainer(TOXIPROXY_IMAGE).withNetwork(net);
        toxi.start();
        toxics = new ToxiproxyClient(toxi.getHost(), toxi.getControlPort());
        issuerGrpc = toxics.createProxy("issuer-grpc", "0.0.0.0:8666", "host.testcontainers.internal:" + grpcPort);
        issuerPostgres = toxics.createProxy("issuer-postgres", "0.0.0.0:8667", "issuerdb:5432");
        vaultHttp = toxics.createProxy("vault", "0.0.0.0:8668", "host.testcontainers.internal:" + vaultPort);
        gatewayIso = toxics.createProxy("gateway-iso", "0.0.0.0:8669", "host.testcontainers.internal:" + gatewayPort);

        issuerProps = E2eTls.service("issuer-authorizer");
        issuerProps.put("spring.application.name", "issuer-authorizer");
        issuerProps.put("spring.datasource.url", viaProxy(
                E2eTls.jdbc(issuerDb, "issuer-authorizer", "issuer_app"), toxi.getMappedPort(8667)));
        issuerProps.put("spring.datasource.username", "issuer_app");
        issuerProps.put("spring.datasource.password", "issuer-app-caos");
        issuerProps.put("spring.datasource.hikari.connection-timeout", "3000");
        issuerProps.put("spring.flyway.enabled", "false");
        issuerProps.put("spring.kafka.bootstrap-servers", kafka.bootstrapServers());
        issuerProps.put("issuer.business-zone", "America/Argentina/Buenos_Aires");
        issuerProps.put("issuer.grpc-port", String.valueOf(grpcPort));
        issuerProps.put("issuer.outbox.relay-enabled", "true");
        issuerProps.put("issuer.outbox.poll-millis", "200");
        issuerProps.put("issuer.pin.vault-url", "https://localhost:" + toxi.getMappedPort(8668));
        issuer = start(IssuerAuthorizerApplication.class, issuerProps);

        Map<String, String> routerProps = E2eTls.service("switch-router");
        routerProps.put("spring.application.name", "switch-router");
        routerProps.put("spring.datasource.url", E2eTls.jdbc(issuerDb, "switch-router", "router_app").replace("/issuer", "/router"));
        routerProps.put("spring.datasource.username", "router_app");
        routerProps.put("spring.datasource.password", "router-app-caos");
        routerProps.put("spring.flyway.enabled", "true");
        routerProps.put("spring.flyway.locations", "classpath:db/migration/router");
        routerProps.put("spring.flyway.url", E2eTls.jdbc(issuerDb, "switch-router", "router_owner").replace("/issuer", "/router"));
        routerProps.put("spring.flyway.user", "router_owner");
        routerProps.put("spring.flyway.password", "router-owner-caos");
        routerProps.put("spring.kafka.bootstrap-servers", kafka.bootstrapServers());
        routerProps.put("spring.kafka.consumer.group-id", "switch-router");
        routerProps.put("spring.kafka.consumer.auto-offset-reset", "earliest");
        routerProps.put("router.issuer-deadline", "8s");
        routerProps.put("router.table-version", "caos-1");
        routerProps.put("router.routes[0].prefix", "411111");
        routerProps.put("router.routes[0].issuer", "issuer-a");
        routerProps.put("router.issuers.issuer-a", "localhost:" + toxi.getMappedPort(8666));
        routerProps.put("router.reversals.backoff-initial", "200ms");
        routerProps.put("router.reversals.backoff-max", "1s");
        router = start(RouterApplication.class, routerProps);

        safDir = Files.createTempDirectory("caos-saf");
        gatewayProps = E2eTls.service("acquirer-gateway");
        gatewayProps.putAll(Map.of(
                "spring.application.name", "acquirer-gateway",
                "spring.autoconfigure.exclude", String.join(",",
                        "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
                        "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration"),
                "spring.kafka.bootstrap-servers", kafka.bootstrapServers(),
                "spring.kafka.consumer.auto-offset-reset", "latest",
                "gateway.host", "127.0.0.1",
                "gateway.port", String.valueOf(gatewayPort),
                "gateway.router-timeout", "12s",
                "gateway.saf-dir", safDir.toString(),
                "gateway.token-vault-url", "https://localhost:" + toxi.getMappedPort(8668)));
        gateway = start(GatewayApplication.class, gatewayProps);

        RestClient vaultApi = E2eTls.client(
                E2eTls.PKI.service("demo-provisioner"), "https://localhost:" + vaultPort);
        customer("ACC-CAOS-1", PAN, tokenize(vaultApi, PAN), 1_000_000, 10_000_000, true);
        customer("ACC-CAOS-2", PAN_SIN_PIN, tokenize(vaultApi, PAN_SIN_PIN), 1_000_000, 10_000_000, false);
    }

    ConfigurableApplicationContext start(Class<?> app, Map<String, String> props) {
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
        String[] args = all.entrySet().stream().map(e -> "--" + e.getKey() + "=" + e.getValue()).toArray(String[]::new);
        ConfigurableApplicationContext ctx = new SpringApplicationBuilder(app).run(args);
        apps.add(ctx);
        return ctx;
    }

    /** Reinicia el emisor con la misma configuracion (C4). */
    void restartIssuer() {
        issuer.close();
        apps.remove(issuer);
        issuer = start(IssuerAuthorizerApplication.class, issuerProps);
    }

    /** Cliente de captura de la conciliacion (svc/clearing-recon por mTLS) que entra por el proxy del emisor. */
    dev.miniswitch.recon.adapter.Clients.GrpcIssuerClearing clearingClient(Duration deadline) {
        return new dev.miniswitch.recon.adapter.Clients.GrpcIssuerClearing(dev.miniswitch.tls.grpc.GrpcTls.channel(
                "localhost:" + toxi.getMappedPort(8666), E2eTls.material(E2eTls.PKI.service("clearing-recon"))).build(),
                deadline);
    }

    /** Reinicia el gateway con el mismo directorio de SAF (C7). */
    void restartGateway() {
        gateway.close();
        apps.remove(gateway);
        gateway = start(GatewayApplication.class, gatewayProps);
    }

    Terminal terminal(String id) throws IOException {
        return new Terminal(id, "localhost", gatewayPort, 30_000, stans.getAndAdd(50),
                Clock.system(ZoneId.of("America/Argentina/Buenos_Aires")), E2eTls.terminal(id));
    }

    /** Terminal que entra por el proxy del gateway (C2) con un STAN y un reloj dados (misma clave y huella). */
    Terminal terminalViaProxy(String id, int stan, Clock clock) throws IOException {
        return new Terminal(id, "localhost", toxi.getMappedPort(8669), 20_000, stan, clock, E2eTls.terminal(id));
    }

    void pauseKafka() {
        DockerClientFactory.instance().client().pauseContainerCmd(kafka.container().getContainerId()).exec();
    }

    void unpauseKafka() {
        DockerClientFactory.instance().client().unpauseContainerCmd(kafka.container().getContainerId()).exec();
    }

    /** Quita todas las fallas inyectadas: toxicos y proxies cortados. */
    void heal() throws IOException {
        for (Proxy p : List.of(issuerGrpc, issuerPostgres, vaultHttp, gatewayIso)) {
            for (var t : p.toxics().getAll()) {
                t.remove();
            }
            p.enable();
        }
    }

    /** I1–I4 tras drenar: espera hasta {@code max} a que los RRN con 91 queden sin hold activo. */
    List<InvariantChecker.Violation> invariants(Collection<String> rrnsWith91, Duration max) {
        InvariantChecker checker = new InvariantChecker(db);
        try {
            await().atMost(max).pollInterval(Duration.ofMillis(500))
                    .until(() -> checker.noMoneyHeldAfter91(rrnsWith91).isEmpty());
        } catch (org.awaitility.core.ConditionTimeoutException e) {
            // se reporta abajo como I4
        }
        List<InvariantChecker.Violation> out = new ArrayList<>(checker.ledger());
        out.addAll(checker.noMoneyHeldAfter91(rrnsWith91));
        return out;
    }

    /** I5: lee ledger.events entero como kafka-admin y compara con el outbox. */
    List<InvariantChecker.Violation> outboxInvariant(Duration max) {
        InvariantChecker checker = new InvariantChecker(db);
        await().atMost(max).until(() -> db.sql("SELECT count(*) FROM outbox_event WHERE published_at IS NULL")
                .query(Long.class).single() == 0);
        Properties p = new Properties();
        p.putAll(kafka.clientProperties(E2eTls.PKI.service("kafka-admin"), "kafka-admin"));
        p.put(ConsumerConfig.GROUP_ID_CONFIG, "caos-i5-" + UUID.randomUUID());
        p.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        p.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        p.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        Set<UUID> consumed = new HashSet<>();
        long published = db.sql("SELECT count(*) FROM outbox_event").query(Long.class).single();
        try (KafkaConsumer<String, String> c = new KafkaConsumer<>(p)) {
            c.subscribe(List.of(Topics.LEDGER_EVENTS));
            await().atMost(max).until(() -> {
                c.poll(Duration.ofMillis(500)).forEach(r -> consumed.add(UUID.fromString(
                        new String(r.headers().lastHeader("event-id").value()))));
                return consumed.size() >= published;
            });
        } catch (org.awaitility.core.ConditionTimeoutException e) {
            // faltan eventos: lo reporta el verificador
        }
        return checker.outboxDelivered(consumed);
    }

    private void customer(String account, Pan pan, String token, long balance, long dailyLimit, boolean withPin) {
        db.sql("INSERT INTO account (account_id, kind, currency, daily_limit_minor) VALUES (:a, 'CUSTOMER', '032', :l)")
                .param("a", account).param("l", dailyLimit).update();
        db.sql("INSERT INTO card (pan_token, account_id) VALUES (:t, :a)").param("t", token).param("a", account).update();
        if (withPin) {
            var hsm = dev.miniswitch.hsm.HsmMock.withAllDevKeys();
            var tpk = dev.miniswitch.crypto.KeyAlias.terminalPinKey("EMISION1");
            var zpk = dev.miniswitch.crypto.KeyAlias.zonePinKey("switch-issuer");
            String pvv = hsm.generatePvv(hsm.translate(hsm.encryptPinAtTerminal(PIN, pan, tpk), pan, tpk, zpk), pan,
                    zpk, new dev.miniswitch.crypto.KeyAlias("pvk/issuer-a"), 1);
            db.sql("INSERT INTO card_pin (pan_token, pvv, pvki) VALUES (:t, :p, 1)").param("t", token).param("p", pvv)
                    .update();
        }
        issuer.getBean(FundingService.class).fund(account, balance, "alta-" + account);
    }

    private static String tokenize(RestClient vaultApi, Pan pan) {
        @SuppressWarnings("unchecked")
        Map<String, String> r = vaultApi.post().uri("/v1/tokens").body(Map.of("pan", pan.reveal())).retrieve()
                .body(Map.class);
        return r.get("token");
    }

    static String viaProxy(String jdbcUrl, int port) {
        return jdbcUrl.replaceFirst("//[^/]+/", "//localhost:" + port + "/");
    }

    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    @Override
    public void close() {
        for (int i = apps.size() - 1; i >= 0; i--) {
            try {
                apps.get(i).close();
            } catch (RuntimeException ignored) {
                // cerrar todo lo posible
            }
        }
        issuerOwner.close();
        toxi.stop();
        kafka.close();
        issuerDb.stop();
        vaultDb.stop();
        net.close();
    }
}
