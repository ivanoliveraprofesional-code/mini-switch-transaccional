-- Reverso parcial de una extraccion QR (spec qr-reverso-parcial): lo que la terminal entrego cuando fue menos que lo
-- autorizado. Es el campo 95 del reverso que libera la diferencia, asi que queda atado como el importe.

ALTER TABLE qr_session ADD COLUMN dispensed_minor bigint;

ALTER TABLE qr_session ADD CONSTRAINT qr_session_dispensed_minor CHECK (
    dispensed_minor IS NULL
    OR (kind = 'WITHDRAWAL' AND state = 'DISPENSED' AND dispensed_minor > 0 AND dispensed_minor < amount_minor));

-- Defensa en profundidad: un importe dispensado no cambia una vez fijado (el reverso ya se encolo con ese valor).
CREATE OR REPLACE FUNCTION qr_session_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.state IN ('DISPENSED', 'DECLINED', 'EXPIRED', 'REVERSED', 'CREDITED', 'REJECTED')
       AND NEW.state IS DISTINCT FROM OLD.state THEN
        RAISE EXCEPTION 'una sesion QR en estado final no cambia (% -> %)', OLD.state, NEW.state;
    END IF;
    IF NEW.state = 'CREATED' AND OLD.state <> 'CREATED' THEN
        RAISE EXCEPTION 'una sesion QR no vuelve a CREATED';
    END IF;
    IF NEW.amount_minor <> OLD.amount_minor OR NEW.wallet_id <> OLD.wallet_id OR NEW.pan_token <> OLD.pan_token
       OR NEW.kind <> OLD.kind OR NEW.expires_at <> OLD.expires_at THEN
        RAISE EXCEPTION 'los datos atados al token QR no se modifican';
    END IF;
    IF OLD.dispensed_minor IS NOT NULL AND NEW.dispensed_minor IS DISTINCT FROM OLD.dispensed_minor THEN
        RAISE EXCEPTION 'el importe dispensado de una sesion QR no se modifica';
    END IF;
    RETURN NEW;
END $$;
