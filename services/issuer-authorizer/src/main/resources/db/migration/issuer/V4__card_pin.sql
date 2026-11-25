-- PIN (propuesta A, docs/specs/pin-verificacion-propuestas.md): el emisor guarda el PVV por token, nunca el PIN ni
-- el PAN. La verificacion ocurre en el CDE (token-vault + HSM). Una fila por tarjeta con PIN; sin fila = tarjeta
-- sin PIN configurado (no se verifica).
CREATE TABLE card_pin (
    pan_token    text PRIMARY KEY REFERENCES card (pan_token),
    pvv          char(4)  NOT NULL CHECK (pvv ~ '^[0-9]{4}$'),
    pvki         smallint NOT NULL CHECK (pvki BETWEEN 0 AND 9),
    failed_tries smallint NOT NULL DEFAULT 0 CHECK (failed_tries >= 0)
);

-- Minimo privilegio: la aplicacion lee el PVV y solo puede modificar el contador de intentos (privilegio por
-- columna). Altas y cambios de PVV: solo el proceso de emision (migrator/owner).
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'issuer_app') THEN
        GRANT SELECT ON card_pin TO issuer_app;
        GRANT UPDATE (failed_tries) ON card_pin TO issuer_app;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'recon_ro') THEN
        GRANT SELECT ON card_pin TO recon_ro;
    END IF;
END $$;
