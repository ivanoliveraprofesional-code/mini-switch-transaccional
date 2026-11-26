-- Corrige la ventana de retención de la idempotencia (V7).
--
-- La clave (terminal_id, stan, local_date MMDD, mti_base) se repite cada año. V7 exigía al menos 300 días pero no
-- ponía tope, y el default era 400: una fila de hace 366-400 días seguía viva cuando su MMDD volvía, y una
-- transacción legítima con el mismo STAN recibía 94 (misma clave, otra huella). La retención tiene que ser:
--   * mayor que cualquier ventana de reintento, reverso, advice o clearing (días): mínimo 300, como antes;
--   * menor que un año, con margen para la purga diaria y el desfase entre la fecha de la terminal (campo 13) y el
--     reloj del emisor: máximo 360.
-- CREATE OR REPLACE conserva los permisos de V7 (solo issuer_app puede ejecutarla).
CREATE OR REPLACE FUNCTION purge_processed_messages(retention_days int) RETURNS bigint
    LANGUAGE plpgsql SECURITY DEFINER SET search_path = public AS $$
DECLARE
    n bigint;
BEGIN
    IF retention_days IS NULL OR retention_days < 300 THEN
        RAISE EXCEPTION 'la retencion minima de idempotencia es 300 dias';
    END IF;
    IF retention_days > 360 THEN
        RAISE EXCEPTION 'la retencion maxima de idempotencia es 360 dias (la clave usa MMDD y se repite cada anio)';
    END IF;
    DELETE FROM processed_message WHERE received_at < now() - make_interval(days => retention_days);
    GET DIAGNOSTICS n = ROW_COUNT;
    RETURN n;
END $$;
