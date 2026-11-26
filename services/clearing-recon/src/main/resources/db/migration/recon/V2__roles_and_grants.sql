-- Rol de la aplicacion con minimo privilegio (lo crea el init de la base; Flyway corre con el owner).
-- Las anclas y el event store son append-only para la app; solo las excepciones del dia se recalculan.
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'recon_app') THEN
        GRANT SELECT, INSERT ON event_store, terminal_report, ledger_anchor TO recon_app;
        GRANT SELECT, INSERT, UPDATE ON clearing_run TO recon_app;
        GRANT SELECT, INSERT, DELETE ON recon_exception TO recon_app;
        GRANT USAGE ON SEQUENCE recon_exception_id_seq TO recon_app;
    END IF;
END $$;
