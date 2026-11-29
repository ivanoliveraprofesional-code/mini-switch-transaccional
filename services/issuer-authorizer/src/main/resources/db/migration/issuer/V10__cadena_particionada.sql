-- ADR 0033: cadena de hash particionada (formato v2). Los journals existentes son la cadena v1 (global) y quedan
-- congelados; los nuevos van a una de 16 cadenas (por cuenta), cada una desde la cabeza final de v1. Solo se retiene
-- el lock de la cadena propia: los commits de cadenas distintas corren en paralelo.
ALTER TABLE ledger_journal
    ADD COLUMN chain     smallint CHECK (chain BETWEEN 0 AND 15),
    ADD COLUMN chain_seq bigint   CHECK (chain_seq > 0);
ALTER TABLE ledger_journal ADD CONSTRAINT ledger_journal_chain_pos UNIQUE (chain, chain_seq);
ALTER TABLE ledger_journal ADD CONSTRAINT ledger_journal_chain_v2 CHECK ((chain IS NULL) = (chain_seq IS NULL));

-- Cabeza de cada cadena v2: su fila es el punto de serializacion de SU cadena (antes, ledger_chain_head lo era de todo
-- el ledger). seq = ultimo chain_seq de la cadena (0 = vacia: su cabeza es la de v1).
CREATE TABLE ledger_chain_shard (
    chain     smallint PRIMARY KEY CHECK (chain BETWEEN 0 AND 15),
    seq       bigint   NOT NULL,
    head_hash char(64) NOT NULL
);
INSERT INTO ledger_chain_shard (chain, seq, head_hash)
SELECT c, 0, (SELECT head_hash FROM ledger_chain_head WHERE id = 1) FROM generate_series(0, 15) AS c;

-- seq global: ordena y numera, sin lock (no entra en el hash v2). Arranca despues del ultimo journal v1.
CREATE SEQUENCE ledger_seq;
SELECT setval('ledger_seq', (SELECT seq FROM ledger_chain_head WHERE id = 1) + 1, false);

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'issuer_app') THEN
        GRANT SELECT, UPDATE ON ledger_chain_shard TO issuer_app;
        GRANT USAGE ON SEQUENCE ledger_seq TO issuer_app;
        -- v1 congelada: la app ya no puede mover su cabeza
        REVOKE UPDATE ON ledger_chain_head FROM issuer_app;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'recon_ro') THEN
        GRANT SELECT ON ledger_chain_shard TO recon_ro;
    END IF;
END $$;
