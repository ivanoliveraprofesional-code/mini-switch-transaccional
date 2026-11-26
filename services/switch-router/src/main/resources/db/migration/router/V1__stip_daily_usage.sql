-- switch-router (ADR 0027): acumulado diario de STIP por tarjeta, compartido entre instancias del router.
-- Solo tokens, nunca PAN. Lo migra el owner; router_app solo toca esta tabla.

CREATE TABLE stip_daily_usage (
    pan_token     text        NOT NULL CHECK (pan_token ~ '^[0-9]{12,19}$'),
    business_date date        NOT NULL,
    used_minor    bigint      NOT NULL CHECK (used_minor >= 0),
    updated_at    timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (pan_token, business_date)
);

CREATE INDEX stip_daily_usage_day_idx ON stip_daily_usage (business_date);

REVOKE ALL ON stip_daily_usage FROM PUBLIC;
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'router_app') THEN
        GRANT SELECT, INSERT, UPDATE, DELETE ON stip_daily_usage TO router_app;
    END IF;
END $$;
