-- Base dedicada del token-vault (CDE). Solo token-vault conecta (arquitectura 7.3).
CREATE TABLE token (
    token          text PRIMARY KEY CHECK (token ~ '^[0-9]{13,19}$'),
    pan_index      char(64)    NOT NULL UNIQUE,  -- HMAC-SHA256(clave_indice, PAN): idempotencia sin PAN en claro
    pan_ciphertext bytea       NOT NULL,         -- AES-256-GCM(DEK, PAN), AAD = token
    dek_wrapped    bytea       NOT NULL,         -- DEK envuelta por la KEK
    kek_id         text        NOT NULL,
    bin            char(6)     NOT NULL,
    last4          char(4)     NOT NULL,
    created_at     timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE detokenization_audit (
    id         bigserial PRIMARY KEY,
    token      text        NOT NULL,
    caller     text        NOT NULL,
    purpose    text        NOT NULL,
    found      boolean     NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE FUNCTION audit_append_only() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'la auditoria es append-only' USING ERRCODE = 'insufficient_privilege';
END $$;
CREATE TRIGGER detokenization_audit_no_update BEFORE UPDATE OR DELETE ON detokenization_audit
    FOR EACH ROW EXECUTE FUNCTION audit_append_only();
