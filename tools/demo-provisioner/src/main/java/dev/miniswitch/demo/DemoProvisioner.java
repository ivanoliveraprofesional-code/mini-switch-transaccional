package dev.miniswitch.demo;

import tools.jackson.databind.ObjectMapper;
import dev.miniswitch.common.pan.Pan;
import dev.miniswitch.crypto.KeyAlias;
import dev.miniswitch.hsm.HsmMock;
import dev.miniswitch.issuer.adapter.jdbc.JdbcIssuerStore;
import dev.miniswitch.issuer.domain.FundingService;
import dev.miniswitch.issuer.domain.TransactionRunner;
import dev.miniswitch.tls.TlsMaterial;
import dev.miniswitch.tls.spring.SwitchTls;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Alta de tarjetas de prueba en el entorno Compose, como lo haria la emision real: el PAN se tokeniza en el vault, el
 * PVV se calcula en el HSM a partir del PIN cifrado, y el emisor solo recibe token + PVV. Idempotente: si la cuenta ya
 * existe no la vuelve a fondear. <b>Solo desarrollo</b>: usa el owner de la base y las claves de desarrollo del HSM.
 *
 * <p>Variables: VAULT_URL, ISSUER_DB_URL, ISSUER_DB_OWNER, ISSUER_DB_OWNER_PASSWORD. mTLS (ADR 0018): con
 * SWITCH_TLS_CERT, SWITCH_TLS_KEY y SWITCH_TLS_CA llama al vault como {@code svc/demo-provisioner} (la unica identidad,
 * ademas del gateway, que puede tokenizar); sin ellas, en texto plano contra un vault de desarrollo sin TLS.
 */
public final class DemoProvisioner {

    /** PAN de prueba (rangos publicos de test), PIN ({@code null}: sin PVV), saldo y limite diario en centavos. */
    record DemoCard(String pan, String pin, String account, long balance, long dailyLimit) {
    }

    static final List<DemoCard> CARDS = List.of(
            new DemoCard("4111111111111111", "1234", "ACC-DEMO-1", 500_000, 2_000_000),
            new DemoCard("5500000000000004", "1234", "ACC-DEMO-2", 2_000, 1_000_000),
            // Sin PIN (compras sin PIN: STIP y la cache de tokens con el vault caido, escenarios de caos de M4)
            new DemoCard("4111110000000005", null, "ACC-DEMO-SINPIN", 500_000, 2_000_000));

    private DemoProvisioner() {
    }

    private static RestClient vaultClient(String url) {
        String cert = System.getenv("SWITCH_TLS_CERT");
        SwitchTls tls = cert == null || cert.isBlank() ? SwitchTls.insecure("demo-provisioner")
                : SwitchTls.enabled(TlsMaterial.load(Path.of(cert), Path.of(System.getenv("SWITCH_TLS_KEY")),
                Path.of(System.getenv("SWITCH_TLS_CA")), null), "demo-provisioner");
        RestClient.Builder b = RestClient.builder().baseUrl(url)
                .requestFactory(tls.httpRequestFactory(Duration.ofSeconds(5), Duration.ofSeconds(10)));
        if (!tls.enabled()) {
            b.defaultHeader("X-Caller", "demo-provisioner");
        }
        return b.build();
    }

    /** Tokeniza, calcula el PVV y da de alta cuenta, tarjeta y PIN; fondea solo si la cuenta es nueva. */
    private static boolean provision(DemoCard c, RestClient vault, JdbcClient db, HsmMock hsm, FundingService funding,
                                     boolean verbose) {
        Pan pan = Pan.of(c.pan());
        @SuppressWarnings("unchecked")
        Map<String, String> r = vault.post().uri("/v1/tokens").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("pan", c.pan())).retrieve().body(Map.class);
        String token = token(r);
        int created = db.sql("""
                        INSERT INTO account (account_id, kind, currency, daily_limit_minor)
                        VALUES (:a, 'CUSTOMER', '032', :l) ON CONFLICT DO NOTHING""")
                .param("a", c.account()).param("l", c.dailyLimit()).update();
        db.sql("INSERT INTO card (pan_token, account_id) VALUES (:t, :a) ON CONFLICT DO NOTHING")
                .param("t", token).param("a", c.account()).update();
        if (c.pin() != null) {
            KeyAlias tpk = KeyAlias.terminalPinKey("EMISION1");
            KeyAlias zpk = KeyAlias.zonePinKey("switch-issuer");
            String pvv = hsm.generatePvv(hsm.translate(hsm.encryptPinAtTerminal(c.pin().toCharArray(), pan, tpk),
                    pan, tpk, zpk), pan, zpk, new KeyAlias("pvk/issuer-a"), 1);
            db.sql("""
                            INSERT INTO card_pin (pan_token, pvv, pvki) VALUES (:t, :p, 1)
                            ON CONFLICT (pan_token) DO UPDATE SET pvv = EXCLUDED.pvv, failed_tries = 0""")
                    .param("t", token).param("p", pvv).update();
        }
        if (created == 1) {
            funding.fund(c.account(), c.balance(), "alta-demo");
        }
        if (verbose) {
            System.out.printf("tarjeta %s -> token %s, cuenta %s%s%n", pan, token, c.account(),
                    created == 1 ? " (creada y fondeada)" : " (ya existia)");
        }
        return created == 1;
    }

    public static void main(String[] args) {
        String vaultUrl = env("VAULT_URL", "http://127.0.0.1:18091");
        DriverManagerDataSource ds = new DriverManagerDataSource(
                env("ISSUER_DB_URL", "jdbc:postgresql://127.0.0.1:15432/issuer"),
                env("ISSUER_DB_OWNER", "issuer_owner"), System.getenv("ISSUER_DB_OWNER_PASSWORD"));
        JdbcClient db = JdbcClient.create(ds);
        RestClient vault = vaultClient(vaultUrl);
        HsmMock hsm = HsmMock.withAllDevKeys();
        Clock clock = Clock.system(ZoneId.of("America/Argentina/Buenos_Aires"));
        FundingService funding = new FundingService(new JdbcIssuerStore(db, new ObjectMapper()), tx(ds), clock);

        for (DemoCard c : CARDS) {
            provision(c, vault, db, hsm, funding, true);
        }
        // Tarjetas de la carga (spec M4): CARGA_TARJETAS=n da de alta las n primeras de LoadCards, cada una con su
        // cuenta, saldo y limite altos (la carga mide el switch, no los rechazos por fondos).
        int carga = Integer.parseInt(env("CARGA_TARJETAS", "0"));
        int nuevas = 0;
        for (int i = 0; i < carga; i++) {
            if (provision(new DemoCard(dev.miniswitch.load.LoadCards.pan(i), dev.miniswitch.load.LoadCards.PIN,
                    dev.miniswitch.load.LoadCards.account(i), 100_000_000, 1_000_000_000), vault, db, hsm, funding,
                    false)) {
                nuevas++;
            }
        }
        if (carga > 0) {
            System.out.printf("carga: %d tarjetas (%d nuevas)%n", carga, nuevas);
        }
        enrollWallet(vault, db);
    }

    /**
     * Wallet de prueba (M3): tarjeta virtual SIN PIN sobre ACC-DEMO-1 (la wallet se autentica por si misma), tokenizada
     * en el vault como cualquier tarjeta; qr-service solo conoce el token.
     */
    private static String token(Map<String, String> r) {
        if (r == null || r.get("token") == null) {
            throw new IllegalStateException("el vault no devolvio un token");
        }
        return r.get("token");
    }

    private static void enrollWallet(RestClient vault, JdbcClient issuerDb) {
        String virtualPan = "4000000000000002";
        @SuppressWarnings("unchecked")
        Map<String, String> r = vault.post().uri("/v1/tokens").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("pan", virtualPan)).retrieve().body(Map.class);
        String token = token(r);
        issuerDb.sql("INSERT INTO card (pan_token, account_id) VALUES (:t, 'ACC-DEMO-1') ON CONFLICT DO NOTHING")
                .param("t", token).update();
        DriverManagerDataSource qrDs = new DriverManagerDataSource(
                env("QR_DB_URL", "jdbc:postgresql://127.0.0.1:15433/qr"), env("QR_DB_OWNER", "qr_owner"),
                System.getenv("QR_DB_OWNER_PASSWORD"));
        JdbcClient.create(qrDs).sql("""
                        INSERT INTO wallet_card (wallet_id, pan_token) VALUES ('W-DEMO-1', :t)
                        ON CONFLICT (wallet_id) DO NOTHING""").param("t", token).update();
        System.out.printf("wallet W-DEMO-1 -> tarjeta virtual %s (token %s, sin PIN), cuenta ACC-DEMO-1%n",
                Pan.of(virtualPan), token);
    }

    private static TransactionRunner tx(DriverManagerDataSource ds) {
        TransactionTemplate t = new TransactionTemplate(new DataSourceTransactionManager(ds));
        t.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return new TransactionRunner() {
            @Override
            public <T> T inTransaction(Supplier<T> work) {
                return t.execute(s -> work.get());
            }
        };
    }

    private static String env(String name, String def) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? def : v;
    }
}
