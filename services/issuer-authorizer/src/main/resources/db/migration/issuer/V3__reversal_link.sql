-- M2: reversos (spec docs/specs/M2-reversos.md).
-- La fila de idempotencia de una original aprobada apunta a su hold: el reverso lo encuentra por la clave de la
-- original sin depender de rrn/stan del hold. Las lapidas (original reversada antes de llegar) se guardan como filas
-- normales de processed_message con response_code '12' y sin hold.
ALTER TABLE processed_message ADD COLUMN hold_id uuid REFERENCES hold (hold_id);
CREATE UNIQUE INDEX processed_message_hold_idx ON processed_message (hold_id) WHERE hold_id IS NOT NULL;

-- Los holds liberados se buscan por estado: indice parcial para el consumo diario (solo activos/capturados).
CREATE INDEX hold_active_account_day_idx ON hold (account_id, business_date) WHERE status IN ('ACTIVE', 'CAPTURED');
