# 07 — Reversos 0420, store-and-forward, reverso parcial y reverso antes de la original (M2)

Spec: [`docs/specs/M2-reversos.md`](../specs/M2-reversos.md). Decisión: [ADR 0007](../adr/0007-reversos-desde-el-gateway.md).
Probado de punta a punta en `SwitchEndToEndIT` (órdenes 9 y 10) y formalmente en Lean (teoremas 3 y 3b).

- El SAF del gateway es durable (`gateway.saf-dir`: journal con fsync, recuperado al arrancar). SAF lleno o journal no
  escribible ⇒ 96: sin persistencia no se acusa.
- **Reverso parcial** (campo 95, ADR 0025): el importe dispensado debe ser menor al autorizado; el emisor reduce el
  hold (un trigger impide que crezca) en lugar de liberarlo entero. En una extraccion QR lo origina qr-service desde su
  outbox cuando la terminal (o la conciliacion) informa menos que lo autorizado, antes de la captura
  ([`qr-reverso-parcial.md`](../specs/qr-reverso-parcial.md)).
- **Terminal no ACTIVE** (ADR 0030): sus 0420 se descartan, porque un reverso de una terminal comprometida podría
  liberar el hold de billetes que sí salieron. Los reversos que el gateway ya tenía en su SAF siguen su curso; lo
  abierto lo resuelve la conciliación del día (`DEBITO_SIN_DISPENSADO`).

## Resultado incierto → reverso automático → la original tardía se rechaza

```mermaid
sequenceDiagram
    autonumber
    participant T as Terminal
    participant G as acquirer-gateway
    participant K as Kafka
    participant R as switch-router
    participant I as issuer-authorizer

    T->>G: 0200 (STAN 000123)
    G->>K: auth.requests
    K->>R: 0200
    R-xI: gRPC Authorize (emisor caido / deadline 8 s)
    R-->>G: 91 (resultado incierto)
    G-->>T: 0210 91
    G->>K: 0420 a auth.reversals (acks=all) = "store"
    loop backoff 0,5 s a 30 s, sin commit del offset
        K->>R: 0420
        R-xI: gRPC Reverse (sigue caido)
    end
    Note over I: el emisor vuelve
    R->>I: gRPC Reverse
    I->>I: la original no existe: LAPIDA (0200 queda con 12)
    I-->>R: 00 (acuse)
    R->>K: commit del offset = "forward" terminado
    T->>G: 0200 retransmitido (mismo STAN)
    G->>K: auth.requests
    K->>R: 0200
    R->>I: Authorize
    I-->>R: 12 sin efecto (idempotencia sobre la lapida, teorema 3)
    R-->>G: 12
    G-->>T: 0210 12
```

## Reverso de la terminal después de una aprobación

```mermaid
sequenceDiagram
    autonumber
    participant T as Terminal
    participant G as acquirer-gateway
    participant K as Kafka
    participant R as switch-router
    participant I as issuer-authorizer

    T->>G: 0200
    G->>R: (Kafka) 0200
    R->>I: Authorize
    I->>I: journal HOLD (cliente -x, SYS-HOLDS +x), hold ACTIVE
    I-->>T: 0210 00 (via router y gateway)
    Note over T: no pudo dispensar
    T->>G: 0420 motivo 22 + campo 90 (mismo STAN/RRN)
    G->>G: MAC, parse, campo 90, tokenizar
    G->>K: auth.reversals
    G-->>T: 0430 00 firmado (el reverso quedo almacenado)
    K->>R: 0420
    R->>I: Reverse
    I->>I: original aprobada, misma huella, hold activo:<br/>journal HOLD_RELEASE (SYS-HOLDS -x, cliente +x),<br/>hold RELEASED, evento HoldReleased
    I-->>R: 00
    T->>G: 0421 (repeticion)
    G->>K: auth.reversals
    K->>R: 0421
    R->>I: Reverse
    I-->>R: 00 mismo acuse, sin segundo efecto
```

## Reglas del emisor para un 0420

```mermaid
flowchart TD
    A([0420 / 0421]) --> K{"Clave del reverso<br/>ya procesada?"}
    K -- "si, misma huella" --> DUP["acuse original<br/>(duplicate)"]
    K -- "si, otra huella" --> C94["94 (collision)"]
    K -- no --> O{"Original<br/>procesada?"}
    O -- no --> TOMB["LAPIDA: original = 12<br/>acuse 00 (tombstone)"]
    O -- si --> H{"Aprobada, misma huella<br/>y hold ACTIVE?"}
    H -- "si, total" --> REL["HOLD_RELEASE + hold RELEASED<br/>+ HoldReleased · 00 (released)"]
    H -- "si, parcial (campo 95)" --> PAR["HOLD_RELEASE por la diferencia<br/>hold reducido al dispensado · 00"]
    H -- no --> NO["acuse 00 sin efecto<br/>(no_effect, conciliacion)"]
```
