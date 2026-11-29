# 04 — Modelo de datos

Migraciones Flyway en `services/<servicio>/src/main/resources/db/migration/`. Una base Postgres por servicio, cada
una con su rol de aplicación (sin DDL) y su owner (solo Flyway). Todas exigen TLS 1.3 `verify-full` con un
**certificado de base por rol** (CN == rol) más contraseña (ADR 0018 etapa 3). Las invariantes se refuerzan en la
base además de en Java.

## issuer-authorizer (V1–V8)

```mermaid
erDiagram
    account ||--o{ card : "tiene"
    card ||--o| card_pin : "PVV (ADR 0024)"
    account ||--o{ ledger_entry : "asientos"
    ledger_journal ||--|{ ledger_entry : "2 o mas lineas, suma 0"
    account ||--o{ hold : "retenciones"
    ledger_journal ||--o| hold : "origina"
    ledger_journal ||--o| hold : "captura (M5)"
    processed_message |o--o| hold : "original aprobada (M2)"
    ledger_chain_head ||--|| ledger_journal : "cabeza v1 (congelada)"
    ledger_chain_shard ||--o| ledger_journal : "cabeza de cada cadena v2 (ADR 0033)"

    account {
        text account_id PK "SYS-* = cuenta de sistema (SYS-HOLDS, SYS-ATM-CASH)"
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
    card_pin {
        text pan_token PK
        char pvv "PVV de Visa, nunca el PIN"
        smallint pvki
        smallint failed_tries "lo unico que issuer_app puede actualizar"
    }
    ledger_journal {
        uuid journal_id PK
        bigint seq UK "global (secuencia ledger_seq)"
        smallint chain "0-15 (v2); null = cadena v1"
        bigint chain_seq "posicion en su cadena"
        text kind "FUNDING HOLD HOLD_RELEASE CAPTURE DEPOSIT"
        date business_date
        char prev_hash
        char entry_hash UK "SHA-256 encadenado (formato v1)"
    }
    ledger_entry {
        uuid journal_id PK
        smallint line_no PK
        text account_id FK
        bigint amount_minor "distinto de 0"
    }
    ledger_chain_head {
        smallint id PK "siempre 1: cabeza v1"
        bigint seq
        char head_hash
    }
    ledger_chain_shard {
        smallint chain PK "0-15"
        bigint seq "ultimo chain_seq"
        char head_hash
    }
    hold {
        uuid hold_id PK
        bigint amount_minor "solo puede bajar (reverso parcial)"
        date business_date
        text status "ACTIVE RELEASED CAPTURED"
        boolean stand_in "hold forzado por STIP"
        uuid journal_id FK
        uuid capture_journal_id FK "CAPTURED si y solo si hay journal"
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
  (incluso para el owner) + `issuer_app` sin esos privilegios.
- **Idempotencia:** PK natural de `processed_message`; `purge_processed_messages` con límites de retención (V8).
- **Holds:** un trigger impide que un hold crezca; `CAPTURED` exige su journal de captura.

## switch-router (ADR 0027)

```mermaid
erDiagram
    stip_daily_usage {
        text pan_token PK
        date business_date PK
        bigint used_minor "reserva atomica: upsert condicionado al limite"
        timestamptz updated_at
    }
```

## qr-service (M3)

```mermaid
erDiagram
    wallet_card ||--o{ qr_session : "paga con"
    qr_session ||--|{ qr_session_event : "historial"
    qr_session ||--o{ qr_issuer_command : "outbox al emisor"
    wallet_card {
        text wallet_id PK
        text pan_token "token de la tarjeta virtual"
    }
    qr_session {
        uuid id PK
        text kind "WITHDRAWAL o DEPOSIT"
        text state "maquina de estados (teorema 4)"
        bigint amount_minor "atado al token: no cambia"
        text terminal_id
        char stan
        char rrn
        bigint counted_minor "contado por la terminal"
        bigint verified_minor "verificado por la conciliacion"
        bigint dispensed_minor "dispensado en parte: campo 95 del reverso"
    }
    qr_session_event {
        bigserial seq PK
        uuid session_id FK
        text from_state
        text to_state
        text event "append-only"
    }
    qr_issuer_command {
        uuid id PK
        uuid session_id FK
        text type "REVERSE o CREDIT"
        text status
        int attempts
    }
```

Defensas: `qr_session_guard` (no se sale de un estado final ni se tocan los datos atados al token), historial
append-only, sin `DELETE`; toda transición es un compare-and-set `WHERE state = :desde`.

## clearing-recon (M5)

```mermaid
erDiagram
    event_store {
        uuid event_id PK "eventos de ledger.events"
        text event_type
        uuid hold_id
        date business_date
    }
    terminal_report {
        text terminal_id PK
        date business_date PK
        char fingerprint "mismo contenido = idempotente, otro = 409"
        jsonb lines
    }
    ledger_anchor {
        bigint seq PK "append-only"
        char entry_hash
        date business_date
    }
    clearing_run {
        date business_date PK
        boolean chain_valid
        bigint anchor_seq
        char file_sha256
        int exceptions
    }
    recon_exception {
        bigserial id PK
        date business_date
        text kind "R1-R10: DEBITO_SIN_DISPENSADO, ..."
        text terminal_id "D6 (ADR 0030)"
        bigint amount_minor
    }
```

El ledger del emisor se lee con `recon_ro` (solo `SELECT`); la conciliación nunca lo escribe: pide la captura por gRPC.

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
        text caller "identidad mTLS"
        text purpose
        boolean found
    }
```
