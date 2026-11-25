-- Minimo privilegio por servicio (arquitectura 7.5). Los roles se crean fuera de Flyway (son objetos
-- del cluster): en Compose los crea el init de Postgres, en RDS el pipeline. Aca solo se otorgan
-- permisos si el rol existe, para que la migracion funcione en cualquier entorno.
--   issuer_app : SELECT/INSERT en el ledger, nunca UPDATE/DELETE/TRUNCATE ni DDL
--   recon_ro   : solo lectura
--   migrator   : owner de los objetos (DDL), solo desde el pipeline

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'issuer_app') THEN
        GRANT USAGE ON SCHEMA public TO issuer_app;
        REVOKE ALL ON ALL TABLES IN SCHEMA public FROM issuer_app;
        GRANT SELECT, INSERT ON ledger_journal, ledger_entry TO issuer_app;
        GRANT SELECT, UPDATE ON ledger_chain_head TO issuer_app;
        GRANT SELECT ON account, card TO issuer_app;
        GRANT SELECT, INSERT, UPDATE ON processed_message, hold, outbox_event TO issuer_app;
    END IF;

    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'recon_ro') THEN
        GRANT USAGE ON SCHEMA public TO recon_ro;
        GRANT SELECT ON ALL TABLES IN SCHEMA public TO recon_ro;
    END IF;
END $$;
