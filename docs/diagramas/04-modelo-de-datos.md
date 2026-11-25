# 04 — Modelo de datos

Migraciones Flyway: `services/issuer-authorizer/src/main/resources/db/migration/` y
`services/token-vault/src/main/resources/db/migration/`. Las invariantes se refuerzan en la base además de en Java.

## issuer-authorizer

```mermaid
erDiagram
    account ||--o{ card : "tiene"
    account ||--o{ ledger_entry : "asientos"
    ledger_journal ||--|{ ledger_entry : "2 o mas lineas, suma 0"
    account ||--o{ hold : "retenciones"
    ledger_journal ||--o| hold : "origina"
    processed_message |o--o| hold : "original aprobada (M2)"
    ledger_chain_head ||--|| ledger_journal : "apunta a la cabeza"

    account {
        text account_id PK "SYS-* = cuenta de sistema"
        text kind "CUSTOMER o SYSTEM"
        char currency "ISO 4217 numerico"
        bigint daily_limit_minor
        bigint overdraft_minor
        text status "ACTIVE o BLOCKED"
    }
    card {
        text pan_token PK "nunca el PAN"
        text account_id FK
        text status
    }
    ledger_journal {
        uuid journal_id PK
        bigint seq UK
        text kind "FUNDING HOLD HOLD_RELEASE CAPTURE"
        date business_date
        char prev_hash
        char entry_hash UK "SHA-256 encadenado"
    }
    ledger_entry {
        uuid journal_id PK
        smallint line_no PK
        text account_id FK
        bigint amount_minor "distinto de 0"
    }
    ledger_chain_head {
        smallint id PK "siempre 1"
        bigint seq
        char head_hash
    }
    hold {
        uuid hold_id PK
        bigint amount_minor
        date business_date
        text status "ACTIVE RELEASED (reverso) CAPTURED"
        uuid journal_id FK
    }
    processed_message {
        uuid hold_id FK "hold de la original aprobada (M2)"
        text terminal_id PK
        char stan PK
        char local_date PK "MMDD"
        char mti_base PK
        char fingerprint "SHA-256"
        char response_code
    }
    outbox_event {
        uuid event_id PK
        text aggregate_id "cuenta"
        text event_type
        jsonb payload
        timestamptz published_at "null = pendiente"
    }
```

Defensas en la base:
- **Doble entrada:** constraint triggers `DEFERRABLE INITIALLY DEFERRED` rechazan al commit un journal con menos de 2
  líneas o suma ≠ 0.
- **Append-only:** triggers que rechazan `UPDATE`/`DELETE`/`TRUNCATE` sobre `ledger_journal` y `ledger_entry`
  (incluso para el owner) + `issuer_app` sin esos privilegios (V2).
- **Idempotencia:** PK natural de `processed_message`.

## token-vault (CDE)

```mermaid
erDiagram
    token ||--o{ detokenization_audit : "auditada"
    token {
        text token PK "13-19 digitos, no pasa Luhn"
        char pan_index UK "HMAC-SHA256(clave_indice, PAN)"
        bytea pan_ciphertext "AES-256-GCM(DEK), AAD = token"
        bytea dek_wrapped "DEK envuelta por la KEK"
        text kek_id
        char bin
        char last4
    }
    detokenization_audit {
        bigserial id PK
        text token
        text caller
        text purpose
        boolean found
    }
```
