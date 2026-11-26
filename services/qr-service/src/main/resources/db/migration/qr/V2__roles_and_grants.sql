-- Rol de la aplicacion con minimo privilegio (lo crea el init de la base; Flyway corre con el owner).
-- Sin DELETE en ninguna tabla; el historial solo admite INSERT.
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'qr_app') THEN
        GRANT SELECT ON wallet_card TO qr_app;
        GRANT SELECT, INSERT, UPDATE ON qr_session TO qr_app;
        GRANT SELECT, INSERT ON qr_session_event TO qr_app;
        GRANT USAGE ON SEQUENCE qr_session_event_seq_seq TO qr_app;
        GRANT USAGE ON SEQUENCE qr_stan_seq TO qr_app;
        GRANT SELECT, INSERT, UPDATE ON qr_issuer_command TO qr_app;
    END IF;
END $$;
