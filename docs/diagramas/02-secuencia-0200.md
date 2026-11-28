# 02 — Secuencia de un retiro 0200/0210

Camino feliz y los cortes de cada etapa (specs `M1-autorizacion-0200.md`, `M2-reversos.md`,
`terminal-comprometida.md`; ADR 0018, 0024, 0025, 0030). Todos los tramos van con mTLS.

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

    T->>G: handshake TLS 1.3 con certificado terminal/ATM00001
    Note over G: certificado revocado (CRL): no hay handshake
    T->>G: 0200 (PAN, importe, STAN, PIN block bajo TPK, MAC)
    alt campo 41 distinto de la identidad de la conexion
        G->>G: se descarta sin responder (D2: cuarentena de la terminal)
    else terminal no ACTIVE (terminal.status)
        G->>G: se descarta y se corta la conexion (teorema 9)
    end
    G->>H: verificar MAC con TAK de la terminal
    alt MAC ausente o invalido
        G-->>T: 0210 RC 63 sin firmar, sin tokenizar ni rutear (D3 suma puntos)
    end
    G->>G: parse 0200 (Luhn, campos obligatorios, RRN imprimible), si falla RC 30
    G->>V: tokenize(PAN)
    V-->>G: PanToken (no pasa Luhn), si cae RC 96
    G->>H: traducir PIN TPK a ZPK, si falla RC 55
    G->>R: Kafka auth.requests (AuthorizationRequest con token)
    R->>R: BIN a emisor, sin ruta RC 92
    R->>I: gRPC Authorize (deadline 8 s)
    alt emisor caido o lento
        R->>R: STIP solo sin PIN y dentro de los limites (acumulado en Postgres) + advice 0120 durable, si no 91
    end
    I->>DB: BEGIN
    I->>DB: claim idempotencia (terminal, stan, fecha, mti)
    alt clave ya procesada
        DB-->>I: misma huella: respuesta original / otra huella: RC 94 (D4 suma puntos)
    else clave nueva
        I->>DB: advisory lock de la cuenta
        I->>DB: reglas 12, 13, 14, 57, PIN (75, 55, 96 via vault), 61, 51
        I->>DB: journal HOLD encadenado + hold + outbox HoldPlaced
        I->>DB: guardar respuesta
    end
    I->>DB: COMMIT
    I-->>R: AuthorizeResponse (RC, cod. autorizacion, disponible)
    R-->>G: Kafka auth.responses
    Note over G,R: si no llega en 12 s el gateway responde 91 y encola el 0420 (SAF)
    G->>H: firmar 0210 con MAC
    G-->>T: 0210
```
