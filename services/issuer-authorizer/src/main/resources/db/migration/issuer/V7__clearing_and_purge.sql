-- M5: clearing (captura de holds) y purga de idempotencia.

CREATE INDEX hold_active_day_idx ON hold (business_date, created_at) WHERE status = 'ACTIVE';

-- Cada hold capturado apunta a su journal CAPTURE: el archivo de clearing sale del ledger, no de los eventos.
ALTER TABLE hold ADD COLUMN capture_journal_id uuid UNIQUE REFERENCES ledger_journal (journal_id);
ALTER TABLE hold ADD CONSTRAINT hold_captured_has_journal CHECK ((status = 'CAPTURED') = (capture_journal_id IS NOT NULL));

-- La clave de idempotencia usa local_date MMDD (campo 13): se repite cada anio. Retener al menos 300 dias evita que
-- una clave vieja choque con una nueva, y es mucho mas que cualquier ventana de reintento (segundos) o de reverso.
-- issuer_app no tiene DELETE sobre processed_message: solo puede purgar con esta funcion, que impone el minimo.
CREATE FUNCTION purge_processed_messages(retention_days int) RETURNS bigint
    LANGUAGE plpgsql SECURITY DEFINER SET search_path = public AS $$
DECLARE
    n bigint;
BEGIN
    IF retention_days IS NULL OR retention_days < 300 THEN
        RAISE EXCEPTION 'la retencion minima de idempotencia es 300 dias (la clave usa MMDD)';
    END IF;
    DELETE FROM processed_message WHERE received_at < now() - make_interval(days => retention_days);
    GET DIAGNOSTICS n = ROW_COUNT;
    RETURN n;
END $$;

REVOKE ALL ON FUNCTION purge_processed_messages(int) FROM PUBLIC;
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'issuer_app') THEN
        GRANT EXECUTE ON FUNCTION purge_processed_messages(int) TO issuer_app;
    END IF;
END $$;
