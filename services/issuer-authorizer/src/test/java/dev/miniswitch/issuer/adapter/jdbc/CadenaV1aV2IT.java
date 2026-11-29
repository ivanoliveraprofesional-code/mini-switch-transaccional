package dev.miniswitch.issuer.adapter.jdbc;

import dev.miniswitch.issuer.ledger.HashChain;
import dev.miniswitch.issuer.ledger.Journal;
import dev.miniswitch.issuer.ledger.PostedJournal;
import dev.miniswitch.issuer.ledger.Posting;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * ADR 0033: un ledger que ya tiene journals v1 (como cualquier Compose con datos) migra a la V10 sin perder la cadena:
 * los v1 quedan congelados, cada cadena v2 sigue desde la cabeza v1 y el ledger entero verifica.
 */
class CadenaV1aV2IT {

    static final LocalDate DAY = LocalDate.of(2026, 11, 28);

    @Test
    @SuppressWarnings("resource")
    void unLedgerV1MigraYSigueEncadenadoDesdeSuCabeza() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "sin Docker");
        try (PostgreSQLContainer pg = new PostgreSQLContainer("postgres:17-alpine").withDatabaseName("issuer")
                .withTmpFs(Map.of("/var/lib/postgresql/data", "rw")).withStartupTimeout(Duration.ofMinutes(3))) {
            pg.start();
            var ds = new DriverManagerDataSource(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
            JdbcClient db = JdbcClient.create(ds);
            // el balance se verifica al commit (trigger diferido): cada journal en su transaccion
            var tx = new org.springframework.transaction.support.TransactionTemplate(
                    new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds));
            db.sql("CREATE ROLE issuer_app LOGIN PASSWORD 'x'").update();
            db.sql("CREATE ROLE recon_ro LOGIN PASSWORD 'x'").update();
            Flyway.configure().dataSource(ds).locations("classpath:db/migration/issuer")
                    .target(MigrationVersion.fromVersion("9")).load().migrate();
            db.sql("INSERT INTO account (account_id, kind, currency, daily_limit_minor) VALUES ('ACC-V1', 'CUSTOMER', '032', 100000)")
                    .update();

            // Tres journals v1 escritos como lo hacia el emisor antes de la V10.
            String head = HashChain.GENESIS;
            long seq = 0;
            for (int i = 1; i <= 3; i++) {
                Journal j = Journal.funding("ACC-V1", 1_000L * i, "alta-" + i, DAY, Instant.now());
                PostedJournal pj = HashChain.link(head, seq, j);
                tx.executeWithoutResult(st -> insertV1(db, pj));
                head = pj.entryHash();
                seq = pj.seq();
            }
            db.sql("UPDATE ledger_chain_head SET seq = :s, head_hash = :h WHERE id = 1").param("s", seq).param("h", head)
                    .update();
            String v1Head = head;

            Flyway.configure().dataSource(ds).locations("classpath:db/migration/issuer").load().migrate();
            assertThat(db.sql("SELECT count(*) FROM ledger_chain_shard WHERE head_hash = :h").param("h", v1Head)
                    .query(Long.class).single()).as("las 16 cadenas arrancan en la cabeza v1").isEqualTo(16);

            JdbcIssuerStore store = new JdbcIssuerStore(db, new ObjectMapper());
            PostedJournal v2 = tx.execute(st -> store.append(Journal.funding("ACC-V1", 500, "alta-v2", DAY, Instant.now())));
            assertThat(v2.v2()).isTrue();
            assertThat(v2.seq()).as("el seq global sigue despues del ultimo v1").isEqualTo(4);
            assertThat(v2.prevHash()).as("la primera de su cadena encadena con la cabeza v1").isEqualTo(v1Head);
            tx.executeWithoutResult(st -> store.append(Journal.funding("ACC-V1", 700, "alta-v2b", DAY, Instant.now())));

            JdbcLedgerReader reader = new JdbcLedgerReader(db);
            var r = reader.verifyChain();
            assertThat(r.valid()).as(r.reason()).isTrue();
            assertThat(r.journals()).isEqualTo(5);
            assertThat(r.v1Head()).isEqualTo(v1Head).isEqualTo(reader.storedHead());
            assertThat(db.sql("SELECT has_table_privilege('issuer_app', 'ledger_chain_head', 'UPDATE')")
                    .query(Boolean.class).single()).as("v1 congelada para la app").isFalse();
        }
    }

    private static void insertV1(JdbcClient db, PostedJournal pj) {
        Journal j = pj.journal();
        db.sql("""
                        INSERT INTO ledger_journal (journal_id, seq, kind, reference, business_date, created_at,
                                                    prev_hash, entry_hash)
                        VALUES (:id, :seq, :kind, :ref, :bd, :at, :prev, :hash)""")
                .param("id", j.journalId()).param("seq", pj.seq()).param("kind", j.kind().name())
                .param("ref", j.reference()).param("bd", j.businessDate())
                .param("at", java.time.OffsetDateTime.ofInstant(j.createdAt(), java.time.ZoneOffset.UTC))
                .param("prev", pj.prevHash()).param("hash", pj.entryHash()).update();
        List<Posting> ps = j.postings();
        for (int i = 0; i < ps.size(); i++) {
            db.sql("INSERT INTO ledger_entry (journal_id, line_no, account_id, amount_minor) VALUES (:id, :l, :a, :m)")
                    .param("id", j.journalId()).param("l", i + 1).param("a", ps.get(i).accountId())
                    .param("m", ps.get(i).amount()).update();
        }
    }
}
