# 01 — Arquitectura implementada (M1 + M2)

Qué existe hoy en el código y por dónde viaja cada dato. Las líneas punteadas son piezas pendientes o esqueletos.
El diseño objetivo completo está en `proyecto-mini-switch-transaccional.drawio` (pestaña 1).

```mermaid
flowchart LR
    subgraph CDE["CDE: unicos que ven el PAN"]
        GW["acquirer-gateway<br/>TCP :8583, framing 2 bytes<br/>MAC, parse, PIN TPK a ZPK<br/>origina reversos 0420"]
        TV["token-vault<br/>HTTP :8091<br/>AES-256-GCM + indice HMAC"]
        HSM["hsm-mock<br/>AES-CMAC, ISO 9564-0 TDES"]
        TVDB[("Postgres vault<br/>token, audit")]
    end
    TERM["terminal-simulator<br/>ATM 0800 / 0200 / 0420"] -- "ISO 8583 / TCP" --> GW
    GW -- "tokenize (HTTP)" --> TV
    TV --> TVDB
    GW -. "libreria in-process" .- HSM
    GW -- "Kafka auth.requests<br/>clave = token" --> RT["switch-router<br/>ruteo por BIN, deadline 8 s"]
    RT -- "Kafka auth.responses" --> GW
    GW -- "Kafka auth.reversals (SAF)" --> RT
    RT -- "gRPC Authorize / Reverse" --> IS["issuer-authorizer<br/>reglas, holds, idempotencia,<br/>reversos y lapidas"]
    RT -. "errores permanentes" .-> DLT["auth.reversals.DLT"]
    IS --> IDB[("Postgres issuer<br/>ledger encadenado,<br/>processed_message, outbox")]
    IS -- "OutboxRelay" --> EV["Kafka ledger.events"]
    EV -.-> CR["clearing-recon<br/>esqueleto (M5)"]
    WAL["wallet QR"] -.-> QR["qr-service<br/>esqueleto (M3)"]
    subgraph OBS["telemetria (cada servicio)"]
        O1["logs JSON ECS con trace.id y rrn"]
        O2["trazas OTLP (W3C traceparent + baggage)"]
        O3[":8081 /actuator/prometheus y health"]
    end
```

| Tramo | Protocolo | Timeout | Estado |
|---|---|---|---|
| terminal → gateway | ISO 8583 sobre TCP, prefijo de 2 bytes | terminal 30 s | probado (`IsoTcpServerTest`, E2E) |
| gateway → token-vault | HTTP/JSON | — | probado (`TokenVaultIT`, E2E) |
| gateway → router | Kafka request/reply | 12 s → 91 + 0420 | probado de punta a punta (`SwitchEndToEndIT`) |
| gateway → router (reversos) | Kafka `auth.reversals`, SAF con reintento infinito | — | probado de punta a punta |
| router → issuer | gRPC con deadline | 8 s → 91 | probado in-process y E2E |
| issuer → Kafka | outbox + relay | — | probado de punta a punta |
| todos | texto plano | — | mTLS pendiente (ADR 0018) |
