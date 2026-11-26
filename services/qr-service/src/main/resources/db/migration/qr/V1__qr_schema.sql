-- qr-service (M3). Sesiones QR de un solo uso, historial append-only y outbox de comandos al emisor.

CREATE TABLE wallet_card (
    wallet_id  text        PRIMARY KEY CHECK (wallet_id ~ '^[A-Za-z0-9-]{1,40}$'),
    pan_token  text        NOT NULL,   -- tarjeta virtual de la wallet, sin PIN (nunca un PAN)
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE SEQUENCE qr_stan_seq MINVALUE 1 MAXVALUE 999999 CYCLE;

CREATE TABLE qr_session (
    id                uuid        PRIMARY KEY,
    kind              text        NOT NULL CHECK (kind IN ('WITHDRAWAL', 'DEPOSIT')),
    wallet_id         text        NOT NULL REFERENCES wallet_card (wallet_id),
    pan_token         text        NOT NULL,
    amount_minor      bigint      NOT NULL CHECK (amount_minor > 0),
    currency          char(3)     NOT NULL,
    state             text        NOT NULL CHECK (state IN ('CREATED', 'SCANNED', 'AUTHORIZED', 'DISPENSED',
                                      'DECLINED', 'EXPIRED', 'REVERSED', 'PENDING_VERIFICATION', 'CREDITED', 'REJECTED')),
    created_at        timestamptz NOT NULL,
    expires_at        timestamptz NOT NULL,
    terminal_id       text,
    stan              char(6),
    local_date        char(4),
    local_time        char(6),
    transmission_dt   char(10),
    rrn               char(12),
    authorization_id  text,
    counted_minor     bigint      CHECK (counted_minor > 0),
    verified_minor    bigint      CHECK (verified_minor > 0),
    response_code     text,
    updated_at        timestamptz NOT NULL,
    CHECK (expires_at > created_at),
    CHECK (state = 'CREATED' OR state = 'EXPIRED' OR terminal_id IS NOT NULL)
);

CREATE INDEX qr_session_open ON qr_session (state, expires_at)
    WHERE state IN ('CREATED', 'SCANNED', 'AUTHORIZED', 'PENDING_VERIFICATION');

-- Defensa en profundidad del teorema 4b: un estado final no cambia, y nada vuelve a CREATED.
CREATE FUNCTION qr_session_guard() RETURNS trigger LANGUAGE plpgsql AS $$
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
    RETURN NEW;
END $$;

CREATE TRIGGER qr_session_guard BEFORE UPDATE ON qr_session FOR EACH ROW EXECUTE FUNCTION qr_session_guard();

CREATE TABLE qr_session_event (
    seq        bigserial   PRIMARY KEY,
    session_id uuid        NOT NULL REFERENCES qr_session (id),
    from_state text        NOT NULL,
    to_state   text        NOT NULL,
    event      text        NOT NULL,
    at         timestamptz NOT NULL
);

CREATE FUNCTION qr_append_only() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% es append-only', TG_TABLE_NAME;
END $$;

CREATE TRIGGER qr_session_event_append_only BEFORE UPDATE OR DELETE ON qr_session_event
    FOR EACH ROW EXECUTE FUNCTION qr_append_only();

-- Ni el owner borra sesiones: son la evidencia de la conciliacion (M5).
CREATE TRIGGER qr_session_no_delete BEFORE DELETE ON qr_session FOR EACH ROW EXECUTE FUNCTION qr_append_only();

CREATE TABLE qr_issuer_command (
    id              uuid        PRIMARY KEY,
    session_id      uuid        NOT NULL REFERENCES qr_session (id),
    type            text        NOT NULL CHECK (type IN ('REVERSE', 'CREDIT')),
    status          text        NOT NULL CHECK (status IN ('PENDING', 'DONE')),
    attempts        int         NOT NULL DEFAULT 0,
    next_attempt_at timestamptz NOT NULL,
    response_code   text,
    created_at      timestamptz NOT NULL,
    done_at         timestamptz,
    UNIQUE (session_id, type)
);

CREATE INDEX qr_issuer_command_due ON qr_issuer_command (next_attempt_at) WHERE status = 'PENDING';
