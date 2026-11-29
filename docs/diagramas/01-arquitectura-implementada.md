# 01 — Arquitectura implementada (M1, M2, M3, M5 y seguridad de ADR 0018/0030)

Qué existe hoy en el código y por dónde viaja cada dato. Las líneas punteadas son asíncronas (Kafka). El diseño
objetivo completo está en `proyecto-mini-switch-transaccional.drawio` (pestaña 1). Pendiente: M4 (chaos tests) y M6
(Terraform en aws-emulator + pentest).

```mermaid
flowchart LR
    subgraph CDE["CDE: unicos que ven el PAN"]
        GW["acquirer-gateway<br/>TLS 1.3 :8583 (CA de terminales)<br/>identidad == campo 41, terminal ACTIVE<br/>MAC, parse, PIN TPK a ZPK<br/>detector D1-D5, origina 0420 (SAF)"]
        TV["token-vault<br/>HTTPS :8091<br/>AES-256-GCM + indice HMAC<br/>verificacion de PIN (PVV)"]
        HSM["hsm-mock<br/>AES-CMAC, ISO 9564-0 TDES"]
        TVDB[("Postgres vault")]
    end
    TERM["terminal-simulator<br/>ATM 0800 / 0200 / 0420"] -- "ISO 8583 / mTLS" --> GW
    GW -- "tokenize (HTTPS)" --> TV
    TV --> TVDB
    GW -. "libreria in-process" .- HSM
    GW -- "Kafka auth.requests" --> RT["switch-router<br/>ruteo por BIN, deadline 8 s<br/>STIP sin PIN (ADR 0025/0027)"]
    RT -- "Kafka auth.responses" --> GW
    GW -- "Kafka auth.reversals (SAF)" --> RT
    RT --> RDB[("Postgres router<br/>acumulado STIP")]
    RT -- "gRPC Authorize / Reverse / Advise" --> IS["issuer-authorizer<br/>reglas, PIN, holds, idempotencia,<br/>reversos, lapidas, STIP, captura"]
    IS -- "PIN (HTTPS, red pin)" --> TV
    IS --> IDB[("Postgres issuer<br/>ledger encadenado, holds,<br/>processed_message, outbox")]
    IS -. "OutboxRelay" .-> EV["Kafka ledger.events"]
    WAL["wallet"] -- "FAPI 2.0: PAR, PKCE,<br/>private_key_jwt, DPoP" --> KC["Keycloak<br/>realm mini-switch"]
    WAL -- "HTTPS + token DPoP<br/>(ADR 0019)" --> QR["qr-service<br/>QR de un solo uso (M3)"]
    QR -. "JWKS (HTTPS)" .-> KC
    QR -- "rate limiting, jti DPoP<br/>(TLS + ACL, ADR 0034)" --> VK[("Valkey")]
    TERM -- "HTTPS mTLS /v1/terminals" --> QR
    QR -- "gRPC Authorize / Reverse / Credit" --> IS
    QR --> QDB[("Postgres qr")]
    EV -.-> CR["clearing-recon (M5)<br/>captura, cadena, ancla,<br/>archivo, conciliacion, D6"]
    CR -- "gRPC Capture" --> IS
    CR -- "lectura recon_ro" --> IDB
    CR -- "HTTPS /internal" --> QR
    CR --> CDB[("Postgres recon")]
    GW -. "terminal.status" .-> TS["Kafka terminal.status<br/>(compactado, ADR 0030)"]
    CR -. "terminal.status" .-> TS
    TS -.-> GW
    TS -.-> QR
    OPS["operaciones (svc/ops)"] -- "HTTPS /internal/v1/terminals" --> CR
    subgraph OBS["telemetria (cada servicio)"]
        O1["logs JSON ECS con trace.id y rrn"]
        O2["trazas OTLP (W3C traceparent + baggage)"]
        O3[":8081 prometheus, health, openapi"]
    end
```

| Tramo | Protocolo y seguridad | Timeout | Estado |
|---|---|---|---|
| terminal → gateway | ISO 8583 sobre TLS 1.3, certificado de la CA de terminales, identidad == campo 41 | terminal 30 s | probado (`IsoTcpServerTest`, `IsoTcpServerCuarentenaTest`, E2E) |
| gateway → token-vault | HTTPS mTLS (`svc/acquirer-gateway`) | — | probado (`TokenVaultIT`, E2E) |
| gateway → router | Kafka request/reply, SASL_SSL: certificado + SCRAM del mismo servicio, ACL | 12 s → 91 + 0420 | probado de punta a punta (`SwitchEndToEndIT`) |
| gateway → router (reversos) | Kafka `auth.reversals`, SAF durable con reintento infinito | — | probado de punta a punta |
| router → issuer | gRPC mTLS con allowlist por RPC y deadline | 8 s → STIP o 91 | probado in-process y E2E |
| router → Postgres router | TLS 1.3 `verify-full`, certificado de base por rol + contraseña | — | `RouterStipIT` |
| issuer → vault (PIN) | HTTPS mTLS (`svc/issuer-authorizer`), red `pin` | — | probado (`PinStipPartialTest`, E2E) |
| issuer → Kafka | outbox + relay | — | probado de punta a punta |
| wallet / terminal → qr-service | HTTPS; terminales con mTLS y estado ACTIVE; wallet con access token DPoP del realm (wallet_id + scope), rate limiting por IP y por usuario | — | `QrServiceIT` (W1–W12), `QrEndToEndIT` |
| wallet → Keycloak | FAPI 2.0 + DPoP (PAR, PKCE S256, private_key_jwt), token de 5 min | — | `KeycloakRealmIT` (K1–K6) |
| qr-service → Valkey | TLS 1.3 + certificado + usuario ACL | — | `QrServiceIT` |
| clearing-recon → issuer / qr | gRPC `Capture` y HTTPS `/internal` con mTLS (`svc/clearing-recon`) | — | `ClearingReconIT`, `ClearingEndToEndIT` |
| estado de terminales | Kafka `terminal.status` compactado, leído entero antes de aceptar terminales | — | `TerminalAislamientoEndToEndIT` |
| revocación | CRL de las dos CA en todo servidor que verifica clientes, recargado sin reiniciar | 30 s | `RevocacionTlsTest`, `HttpsMtlsTest`, `TlsDatosIT` |
