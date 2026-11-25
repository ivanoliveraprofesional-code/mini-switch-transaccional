-- M2: STIP (advices 0120) y reversos parciales (campo 95). Spec docs/specs/M2-reversos.md.
-- stand_in: hold creado por un advice de STIP (la red aprobo en nombre del emisor; no paso por limite ni fondos).
ALTER TABLE hold ADD COLUMN stand_in boolean NOT NULL DEFAULT false;

-- Un reverso parcial reduce el importe retenido (lo dispensado queda retenido hasta el clearing).
-- issuer_app ya tiene UPDATE sobre hold (V2); el importe nunca puede crecer ni ser negativo:
CREATE FUNCTION hold_amount_only_decreases() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.amount_minor > OLD.amount_minor THEN
        RAISE EXCEPTION 'el importe de un hold solo puede reducirse' USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER hold_amount_only_decreases BEFORE UPDATE OF amount_minor ON hold
    FOR EACH ROW EXECUTE FUNCTION hold_amount_only_decreases();
