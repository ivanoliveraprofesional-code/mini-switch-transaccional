# 02 — Secuencia de un retiro 0200/0210

Camino feliz y los cortes de cada etapa (spec `docs/specs/M1-autorizacion-0200.md`).

```mermaid
sequenceDiagram
    autonumber
    participant T as Terminal
    participant G as acquirer-gateway
    participant H as hsm-mock
    participant V as token-vault
    participant R as switch-router
    participant I as issuer-authorizer
    participant DB as Postgres issuer

    T->>G: 0200 (PAN, importe, STAN, PIN block bajo TPK, MAC)
    G->>H: verificar MAC con TAK de la terminal
    alt MAC ausente o invalido
        G-->>T: 0210 RC 63 sin firmar, sin tokenizar ni rutear
    end
    G->>G: parse 0200 (Luhn, campos obligatorios), si falla RC 30
    G->>V: tokenize(PAN)
    V-->>G: PanToken (no pasa Luhn), si cae RC 96
    G->>H: traducir PIN TPK a ZPK, si falla RC 55
    G->>R: Kafka auth.requests (AuthorizationRequest con token)
    R->>R: BIN a emisor, sin ruta RC 92
    R->>I: gRPC Authorize (deadline 8 s)
    I->>DB: BEGIN
    I->>DB: claim idempotencia (terminal, stan, fecha, mti)
    alt clave ya procesada
        DB-->>I: misma huella: respuesta original / otra huella: RC 94
    else clave nueva
        I->>DB: advisory lock de la cuenta
        I->>DB: reglas 13, 14, 57, 61, 51
        I->>DB: journal HOLD encadenado + hold + outbox HoldPlaced
        I->>DB: guardar respuesta
    end
    I->>DB: COMMIT
    I-->>R: AuthorizeResponse (RC, cod. autorizacion, disponible)
    R-->>G: Kafka auth.responses
    Note over G,R: si no llega en 12 s el gateway responde 91 (M2: reverso 0420)
    G->>H: firmar 0210 con MAC
    G-->>T: 0210
```
