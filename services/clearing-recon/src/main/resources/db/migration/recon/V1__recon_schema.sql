-- clearing-recon (M5): event store, reportes de terminal, anclas externas del ledger, corridas y excepciones.

-- Eventos de ledger.events (Kafka). Idempotente por event_id: un reenvio del relay no duplica.
CREATE TABLE event_store (
    event_id      uuid        PRIMARY KEY,
    event_type    text        NOT NULL,
    hold_id       uuid,
    business_date date,
    payload       jsonb       NOT NULL,
    received_at   timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX event_store_hold_idx ON event_store (hold_id) WHERE hold_id IS NOT NULL;
CREATE INDEX event_store_day_idx ON event_store (business_date, event_type);

-- Journal electronico de cada terminal por dia. Inmutable: mismo contenido = idempotente, otro = conflicto.
CREATE TABLE terminal_report (
    terminal_id   text        NOT NULL CHECK (terminal_id ~ '^[A-Za-z0-9]{1,8}$'),
    business_date date        NOT NULL,
    fingerprint   char(64)    NOT NULL,
    lines         jsonb       NOT NULL,
    received_at   timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (terminal_id, business_date)
);

-- Anclas externas de la cadena del ledger del emisor (arquitectura 7.7): si alguien reescribe el ledger, el
-- entry_hash de un seq anclado deja de coincidir. Append-only.
CREATE TABLE ledger_anchor (
    seq           bigint      PRIMARY KEY,
    entry_hash    char(64)    NOT NULL,
    business_date date        NOT NULL,
    recorded_at   timestamptz NOT NULL DEFAULT now()
);

CREATE FUNCTION recon_append_only() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% es append-only', TG_TABLE_NAME;
END $$;
CREATE TRIGGER ledger_anchor_append_only BEFORE UPDATE OR DELETE ON ledger_anchor
    FOR EACH ROW EXECUTE FUNCTION recon_append_only();

CREATE TABLE clearing_run (
    business_date   date        PRIMARY KEY,
    chain_valid     boolean     NOT NULL,
    chain_reason    text        NOT NULL,
    anchor_seq      bigint      NOT NULL,
    anchor_hash     char(64)    NOT NULL,
    captured        int         NOT NULL,
    captured_minor  bigint      NOT NULL,
    uncovered       int         NOT NULL,
    uncovered_minor bigint      NOT NULL,
    file_name       text,
    file_sha256     char(64),
    file_lines      int         NOT NULL,
    file_total      bigint      NOT NULL,
    exceptions      int         NOT NULL,
    qr_decisions    int         NOT NULL,
    finished_at     timestamptz NOT NULL DEFAULT now()
);

-- Excepciones del dia: se recalculan en cada corrida (la conciliacion es una funcion de los hechos).
CREATE TABLE recon_exception (
    id            bigserial   PRIMARY KEY,
    business_date date        NOT NULL,
    kind          text        NOT NULL,
    cause         text        NOT NULL,
    terminal_id   text,
    stan          char(6),
    rrn           text,
    amount_minor  bigint,
    detail        text,
    detected_at   timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX recon_exception_day_idx ON recon_exception (business_date, kind);
