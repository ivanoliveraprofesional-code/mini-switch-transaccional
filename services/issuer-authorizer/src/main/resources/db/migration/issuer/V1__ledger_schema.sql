-- Esquema del issuer-authorizer (ADR 0003, 0004, 0005, 0006).
-- Las invariantes criticas se refuerzan en la base, independientemente del codigo Java:
--   * cada journal balancea (constraint trigger diferido)
--   * el ledger es append-only (triggers + permisos, V2)
--   * idempotencia por clave natural (primary key)

CREATE TABLE account (
    account_id        text PRIMARY KEY,
    kind              text        NOT NULL CHECK (kind IN ('CUSTOMER', 'SYSTEM')),
    currency          char(3)     NOT NULL CHECK (currency ~ '^[0-9]{3}$'),
    daily_limit_minor bigint      NOT NULL DEFAULT 0 CHECK (daily_limit_minor >= 0),
    overdraft_minor   bigint      NOT NULL DEFAULT 0 CHECK (overdraft_minor >= 0),
    status            text        NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'BLOCKED')),
    created_at        timestamptz NOT NULL DEFAULT now(),
    CHECK (kind = 'CUSTOMER' OR account_id LIKE 'SYS-%'),
    CHECK (kind = 'SYSTEM' OR account_id NOT LIKE 'SYS-%')
);

INSERT INTO account (account_id, kind, currency) VALUES
    ('SYS-HOLDS', 'SYSTEM', '032'),
    ('SYS-FUNDING', 'SYSTEM', '032'),
    ('SYS-SETTLEMENT', 'SYSTEM', '032');

CREATE TABLE card (
    pan_token  text PRIMARY KEY CHECK (pan_token ~ '^[0-9]{13,19}$'),
    account_id text NOT NULL REFERENCES account (account_id),
    status     text NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'BLOCKED'))
);
CREATE INDEX card_account_idx ON card (account_id);

-- Puntero a la cabeza de la cadena. Su fila es el punto de serializacion de escrituras del ledger
-- (trade-off documentado en ADR 0004). No es evidencia: la evidencia es la cadena + el ancla externa.
CREATE TABLE ledger_chain_head (
    id        smallint PRIMARY KEY CHECK (id = 1),
    seq       bigint   NOT NULL,
    head_hash char(64) NOT NULL
);
INSERT INTO ledger_chain_head (id, seq, head_hash) VALUES (1, 0, repeat('0', 64));

CREATE TABLE ledger_journal (
    journal_id    uuid PRIMARY KEY,
    seq           bigint      NOT NULL UNIQUE CHECK (seq > 0),
    kind          text        NOT NULL CHECK (kind IN ('FUNDING', 'HOLD', 'HOLD_RELEASE', 'CAPTURE')),
    reference     text,
    business_date date        NOT NULL,
    created_at    timestamptz NOT NULL,
    prev_hash     char(64)    NOT NULL,
    entry_hash    char(64)    NOT NULL UNIQUE
);

CREATE TABLE ledger_entry (
    journal_id   uuid     NOT NULL REFERENCES ledger_journal (journal_id),
    line_no      smallint NOT NULL CHECK (line_no > 0),
    account_id   text     NOT NULL REFERENCES account (account_id),
    amount_minor bigint   NOT NULL CHECK (amount_minor <> 0),
    PRIMARY KEY (journal_id, line_no)
);
CREATE INDEX ledger_entry_account_idx ON ledger_entry (account_id);

-- Doble entrada: al commit, cada journal tocado tiene >= 2 asientos y suma 0.
CREATE FUNCTION ledger_check_balanced() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    jid   uuid := NEW.journal_id;
    total numeric;
    lines integer;
BEGIN
    SELECT coalesce(sum(amount_minor), 0), count(*) INTO total, lines
      FROM ledger_entry WHERE journal_id = jid;
    IF lines < 2 OR total <> 0 THEN
        RAISE EXCEPTION 'journal % desbalanceado (lineas=%, suma=%)', jid, lines, total
              USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END $$;

CREATE CONSTRAINT TRIGGER ledger_entry_balanced
    AFTER INSERT ON ledger_entry
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION ledger_check_balanced();

CREATE CONSTRAINT TRIGGER ledger_journal_has_entries
    AFTER INSERT ON ledger_journal
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION ledger_check_balanced();

-- Append-only: ni UPDATE ni DELETE ni TRUNCATE, para ningun usuario (incluido el owner).
CREATE FUNCTION ledger_append_only() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'el ledger es append-only: % sobre % no esta permitido', TG_OP, TG_TABLE_NAME
          USING ERRCODE = 'insufficient_privilege';
END $$;

CREATE TRIGGER ledger_journal_no_update BEFORE UPDATE OR DELETE ON ledger_journal
    FOR EACH ROW EXECUTE FUNCTION ledger_append_only();
CREATE TRIGGER ledger_journal_no_truncate BEFORE TRUNCATE ON ledger_journal
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_append_only();
CREATE TRIGGER ledger_entry_no_update BEFORE UPDATE OR DELETE ON ledger_entry
    FOR EACH ROW EXECUTE FUNCTION ledger_append_only();
CREATE TRIGGER ledger_entry_no_truncate BEFORE TRUNCATE ON ledger_entry
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_append_only();

CREATE TABLE hold (
    hold_id       uuid PRIMARY KEY,
    account_id    text        NOT NULL REFERENCES account (account_id),
    amount_minor  bigint      NOT NULL CHECK (amount_minor > 0),
    business_date date        NOT NULL,
    rrn           text        NOT NULL,
    terminal_id   text        NOT NULL,
    stan          char(6)     NOT NULL,
    status        text        NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'RELEASED', 'CAPTURED')),
    journal_id    uuid        NOT NULL UNIQUE REFERENCES ledger_journal (journal_id),
    created_at    timestamptz NOT NULL
);
CREATE INDEX hold_account_day_idx ON hold (account_id, business_date);

-- Idempotencia (ADR 0006). local_date es MMDD (campo 13): la clave se repite cada anio, por eso
-- se purgan registros de mas de 300 dias (job pendiente, M5).
CREATE TABLE processed_message (
    terminal_id       text        NOT NULL,
    stan              char(6)     NOT NULL,
    local_date        char(4)     NOT NULL,
    mti_base          char(4)     NOT NULL,
    rrn               text        NOT NULL,
    fingerprint       char(64)    NOT NULL,
    response_code     char(2),
    authorization_id  text,
    available_balance bigint,
    received_at       timestamptz NOT NULL DEFAULT now(),
    completed_at      timestamptz,
    PRIMARY KEY (terminal_id, stan, local_date, mti_base)
);
CREATE INDEX processed_message_rrn_idx ON processed_message (rrn);

CREATE TABLE outbox_event (
    event_id     uuid PRIMARY KEY,
    aggregate_id text        NOT NULL,
    event_type   text        NOT NULL,
    payload      jsonb       NOT NULL,
    created_at   timestamptz NOT NULL,
    published_at timestamptz
);
CREATE INDEX outbox_event_pending_idx ON outbox_event (created_at) WHERE published_at IS NULL;
