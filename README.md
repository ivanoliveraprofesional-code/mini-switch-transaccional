# Mini Switch Transaccional

Switch de pagos simplificado estilo red de cajeros/POS: ISO 8583 por TCP, tokenización del PAN, ruteo por BIN,
autorización contra un ledger de doble entrada encadenado por hash, idempotencia, reversos con store-and-forward, y un
modelo formal en Lean 4 contra el que se contrasta la implementación Java. Proyecto de portfolio desarrollado con
agentes bajo diseño y revisión humana.

- Diseño funcional: [`proyecto-mini-switch-transaccional.md`](proyecto-mini-switch-transaccional.md)
- Arquitectura y seguridad: [`arquitectura-punta-a-punta.md`](arquitectura-punta-a-punta.md)
- Diagramas: [`docs/diagramas`](docs/diagramas) · Observabilidad: [`docs/observabilidad.md`](docs/observabilidad.md)
- Reglas para agentes: [`CLAUDE.md`](CLAUDE.md) · Specs: [`docs/specs`](docs/specs) · ADRs: [`docs/adr`](docs/adr) ·
  Bitácora: [`docs/agent-log.md`](docs/agent-log.md)

## Estado

| Milestone | Estado |
|---|---|
| M0 | Repo git (en `D:`), `CLAUDE.md`, Dockerfile e imágenes, **Compose completo** con observabilidad, **pipeline de verificación** de un comando (`scripts/pipeline.sh`, ADR 0028) |
| M1 | 0200/0210 + ledger + idempotencia + **PIN verificado en el CDE** (propuesta A, ADR 0024) |
| M2 | Reversos 0420 totales y **parciales** (campo 95), SAF **durable** en el gateway, reverso antes que la original, **STIP** sin PIN con advices 0120 (ADR 0025) |
| M3 | **QR** de un solo uso (EMVCo + HMAC), máquina de estados (teorema 4), saga con el emisor, depósitos verificados (ADR 0026) |
| M5 | **Clearing** (captura), verificación independiente y anclaje de la cadena, archivo, **conciliación tripartita**, purga de idempotencia |
| Transversal | Logs JSON con `trace.id`/`rrn`, trazas OpenTelemetry, métricas Prometheus, dashboard (39 paneles) y 18 alertas |
| Lean | **22 teoremas** sin `sorryAx`; Java == Lean por tests basados en modelo (emisor y QR) |
| Seguridad | **mTLS** (ADR 0018): terminales (CA propia, campo 41 atado al certificado), gRPC y HTTP interno con identidad SPIFFE y allowlist por operación; destokenización HTTP cerrada; **Kafka** con TLS 1.3 y ACL por servicio, **Postgres** solo TLS 1.3 con `verify-full` |
| Plataforma | **Spring Boot 4.1** / Framework 7 / Jackson 3 (ADR 0029); runtime distroless debian13 |
| M2 (cont.) | Acumulado diario de **STIP compartido** entre instancias del router en Postgres (ADR 0027) |
| M4, M6 | No empezados: chaos tests y carga (M4); Terraform en aws-emulator, pentest y write-up (M6) |

Specs y ADRs **aceptados por el humano** (ADR 0024 el 2026-11-25; el resto el 2026-11-26).
Operación local, demo y CI: [docs/operacion-local.md](docs/operacion-local.md).

## Diagramas

Fuentes en [`docs/diagramas`](docs/diagramas). El `.drawio` (5 pestañas: arquitectura, verificación, máquina de
estados QR + reversos, despliegue AWS, seguridad) es el **diseño objetivo**; los siguientes muestran **lo que hay hoy
en el código**.

### Arquitectura implementada (M1 + M2)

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

### Secuencia de un retiro 0200/0210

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
    Note over G,R: timeout de 12 s o 91: responde 91 y origina el 0420 (ver reversos)
    G->>H: firmar 0210 con MAC
    G-->>T: 0210
```

### Reversos (M2): resultado incierto → reverso automático → la original tardía se rechaza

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

El reverso de la terminal (0420/0421 después de una aprobación que no pudo dispensar) está en
[`docs/diagramas/07-reversos.md`](docs/diagramas/07-reversos.md).

### Reglas del emisor (mismo orden en Java y en Lean)

```mermaid
flowchart TD
    A([AuthorizationRequest]) --> K{"Clave ya procesada?"}
    K -- "si, misma huella" --> ORIG["Respuesta original<br/>sin efecto<br/>(12 si es una lapida)"]
    K -- "si, otra huella" --> R94["94 sin efecto<br/>no se registra"]
    K -- no --> M{"Importe > 0<br/>o consulta?"}
    M -- no --> R13[13]
    M -- si --> C{"Token con tarjeta<br/>y cuenta de cliente?"}
    C -- no --> R14[14]
    C -- si --> B{"Activa y misma<br/>moneda?"}
    B -- no --> R57[57]
    B -- si --> Q{"Consulta de saldo?"}
    Q -- si --> R00Q["00 + saldo<br/>sin journal"]
    Q -- no --> L{"Usado hoy + importe<br/>> limite diario?"}
    L -- si --> R61[61]
    L -- no --> F{"Disponible + sobregiro<br/>< importe?"}
    F -- si --> R51[51]
    F -- no --> OK["00 + autorizacion<br/>journal HOLD: cliente -x, SYS-HOLDS +x<br/>hold + outbox HoldPlaced"]
    R13 & R14 & R57 & R00Q & R61 & R51 & OK --> SAVE[("processed_message<br/>guarda la respuesta")]
```

```mermaid
flowchart TD
    A([0420 / 0421]) --> K{"Clave del reverso<br/>ya procesada?"}
    K -- "si, misma huella" --> DUP["acuse original<br/>(duplicate)"]
    K -- "si, otra huella" --> C94["94 (collision)"]
    K -- no --> O{"Original<br/>procesada?"}
    O -- no --> TOMB["LAPIDA: original = 12<br/>acuse 00 (tombstone)"]
    O -- si --> H{"Aprobada, misma huella<br/>y hold ACTIVE?"}
    H -- si --> REL["HOLD_RELEASE + hold RELEASED<br/>+ HoldReleased · 00 (released)"]
    H -- no --> NO["acuse 00 sin efecto<br/>(no_effect, conciliacion)"]
```

### Modelo de datos del emisor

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
        char mti_base PK "0200 / 0420 / 0400"
        char fingerprint "SHA-256"
        char response_code
    }
    outbox_event {
        uuid event_id PK
        text aggregate_id "cuenta"
        text event_type "HoldPlaced / HoldReleased"
        jsonb payload
        timestamptz published_at "null = pendiente"
    }
```

El esquema del token-vault está en [`docs/diagramas/04-modelo-de-datos.md`](docs/diagramas/04-modelo-de-datos.md).

### Verificación: teoremas Lean ↔ tests Java

```mermaid
flowchart LR
    subgraph LEAN["formal/ (Lean 4, sin Mathlib) - 11 teoremas, sin sorry"]
        T1["T1 ledger_always_balanced<br/>(incluye reversos)"]
        T2["T2 authorize_idempotent<br/>T2' reverse_idempotent"]
        T3["T3 reversal_before_original<br/>T3b reversal_restores_balances"]
        T5["T5a anchored_chains_equal<br/>T5b tamper_detected"]
        T6["T6 available_never_negative<br/>(incluye reversos)"]
        T7["T7 invalid_mac_no_effect<br/>T7' reverse_invalid_mac"]
        EXE["switch-model.exe<br/>OPEN / FUND / AUTH / REV"]
    end
    subgraph JAVA["Java"]
        LMP["LeanModelProperties<br/>300 secuencias con reversos<br/>+ cobertura de efectos"]
        ENG["AuthorizationEngine<br/>authorize + reverse"]
        AET["AuthorizationEngineTest A1-A9<br/>ReversalTest R1-R7"]
        IT["JdbcIssuerStoreIT C1-C8<br/>Postgres 17 real"]
        MPT["MessageProcessorTest G1-G5"]
        E2E["SwitchEndToEndIT<br/>Kafka + 2 Postgres reales"]
    end
    EXE -- "mismas ops por stdin" --> LMP
    LMP -- "mismas respuestas, saldos,<br/>holds y suma" --> ENG
    T1 -.-> IT
    T2 -.-> AET
    T3 -.-> AET
    T3 -.-> IT
    T3 -.-> E2E
    T5 -.-> IT
    T6 -.-> IT
    T7 -.-> MPT
    T7 -.-> E2E
    AET --> ENG
```

### Dónde vive el PAN

```mermaid
flowchart LR
    subgraph TERM["Terminal"]
        P1["PAN en claro<br/>PIN cifrado bajo TPK<br/>MAC con TAK (AES-CMAC)"]
    end
    subgraph CDE["CDE"]
        GW["gateway: tipo Pan<br/>nunca loguea ISOMsg"]
        TV["token-vault:<br/>PAN cifrado AES-256-GCM<br/>DEK envuelta por KEK"]
        HSM["hsm-mock: claves por KeyAlias<br/>DevKeys solo dev/test"]
    end
    subgraph FUERA["Fuera del CDE: solo PanToken"]
        RT["switch-router"]
        IS["issuer-authorizer"]
        LOGS["logs JSON de todos los servicios<br/>PanSafeJsonEncoder enmascara todo campo"]
    end
    P1 --> GW
    GW <--> TV
    GW <--> HSM
    GW -- "token + PIN bajo ZPK" --> RT --> IS
```

## Qué está implementado

### Librerías (`libs/`)
| Módulo | Contenido |
|---|---|
| `switch-common` | Modelo canónico `AuthorizationRequest`/`AuthorizationResponse` (con `asOriginal`/`asReversal`), `IdempotencyKey`, `Money` (long de unidades menores, `Math.addExact`), `Pan`/`PanToken` (el token nunca pasa Luhn), `Luhn`, `PanMasker`, **`PanSafeJsonEncoder`** (logs JSON ECS enmascarados) |
| `iso8583` | Perfil ISO 8583 sobre jPOS 2.1.10, framing de 2 bytes, MAC como último campo, `FinancialRequest.parse` para 0200 y 0400/0420/0421 (valida el campo 90) |
| `payment-crypto` | Interfaces `MacService`, `PinTranslator`, `KeyManager`; claves solo por `KeyAlias` |
| `auth-api` | Contrato gRPC `IssuerAuthorization.Authorize` y `Reverse`; topics `auth.requests`, `auth.responses`, `auth.reversals` (+ DLT), `ledger.events` |
| `switch-observability` | Auto-configuración común: trazas OTLP, Prometheus en :8081, probes, baggage `rrn`, observación de Kafka, apagado ordenado; helper `SwitchTelemetry` |

### Servicios (`services/`)
| Servicio | Qué hace hoy |
|---|---|
| `hsm-mock` | HSM didáctico: AES-CMAC, PIN block ISO 9564 formato 0 con TDES, traducción TPK→ZPK |
| `token-vault` | Única bóveda del PAN: envelope encryption, índice HMAC, detokenización auditada con rate limit y métrica por llamador |
| `acquirer-gateway` | TCP ISO 8583, MAC antes de cualquier efecto, tokenización, PIN, request/reply por Kafka (12 s). **Origina el 0420** ante timeout o 91 y acepta 0400/0420/0421 de la terminal; SAF hacia `auth.reversals` |
| `switch-router` | Ruteo por BIN con deadline gRPC de 8 s. **Reenvía reversos** con reintento exponencial sin commit y DLT para errores permanentes |
| `issuer-authorizer` | Motor sin Spring: autorización y **reverso** (liberación de hold, lápida, idempotencia), ledger encadenado por hash, outbox + relay, métricas de negocio |
| `terminal-simulator` | ATM simulado: retiro, consulta, MAC adulterado, retransmisión, 0420 y 0421 |
| `qr-service`, `clearing-recon` | Esqueletos (M3, M5) |

### Modelo formal (`formal/`, Lean 4 sin Mathlib)
| Teorema | Enunciado |
|---|---|
| 1 `ledger_always_balanced` | Cualquier secuencia de operaciones (incluidos reversos) deja el ledger sumando 0 |
| 2 `authorize_idempotent` / 2' `reverse_idempotent` | Repetir una autorización o un reverso no cambia el estado y devuelve la misma respuesta |
| **3 `reversal_before_original`** | Si el 0420 llega antes que su 0200, el ledger y los holds no cambian y la original se rechaza con 12 sin efecto |
| **3b `reversal_restores_balances`** | Reversar una original aprobada deja **todos** los saldos como antes de la original |
| 5a / 5b | La cadena de hash anclada es única; una manipulación se detecta |
| 6 `available_never_negative` | El disponible de un cliente nunca es negativo, también con reversos |
| 7 / 7' | Un 0200 o un 0420 con MAC inválido no produce efecto |

`#print axioms` de los 11 teoremas: ninguno depende de `sorryAx`.

### Contenedores
Un `Dockerfile` multi-etapa para todos los servicios (`docker buildx bake` construye los 6). Detalle en
[ADR 0023](docs/adr/0023-imagenes-de-contenedor.md).
- Runtime **distroless** sin shell, usuario no root 65532, archivos de solo lectura para la app, imágenes base por digest.
- Funciona con `--read-only`, `--cap-drop=ALL` y `no-new-privileges` (verificado).
- JRE mínima con `jlink` + `jdeps`, capas de Spring Boot, caché de Maven, **AppCDS** (arranque −26 %).
- Sin heap dumps (tendrían PAN en claro). HEALTHCHECK con un programa Java mínimo contra `/actuator/health/liveness`.

### Observabilidad
Detalle en [`docs/observabilidad.md`](docs/observabilidad.md) y [ADR 0022](docs/adr/0022-observabilidad.md).
- **Logs JSON** (una línea por evento, campos ECS) con `trace.id`, `span.id`, `rrn` y `service.name`.
- **Trazas OpenTelemetry**: la traza de una transacción atraviesa TCP, HTTP, Kafka y gRPC; el RRN viaja como baggage.
- **Métricas de negocio**: aprobación por código, latencias p50/p95/p99, volumen aprobado, MAC inválidos,
  destokenizaciones, reversos por origen y efecto, SAF pendiente, outbox, lag de Kafka, JVM y pool de Postgres.
- **Dashboard** Grafana (25 paneles) y **alertas** Prometheus en [`observability/`](observability).

## Detalles de implementación relevantes

- **Defensa en profundidad del ledger.** Doble entrada en Java, en un constraint trigger diferido de Postgres y en el
  teorema 1; append-only con triggers y con permisos (`issuer_app` solo `SELECT`/`INSERT`).
- **Cadena de hash.** `entry_hash = SHA-256(prev_hash ‖ journal canónico)`; `ChainVerifier` detecta inserciones,
  borrados, reordenamientos y una cabeza distinta del ancla.
- **Concurrencia (ADR 0021).** READ COMMITTED + locks en orden fijo. El reverso suma un eslabón al principio: fila
  del reverso → fila de la original → cuenta → cabeza. Probado con 25 carreras original-contra-reverso en Postgres.
- **Reverso antes que la original.** El reverso inserta la clave de la original como **lápida** (respuesta 12): la
  original tardía la rechaza la misma regla de idempotencia de M1, sin código especial.
- **Store-and-forward.** El almacenamiento es Kafka (`acks=all`); el router no confirma el offset hasta el acuse del
  emisor, así que un reverso pendiente bloquea solo su partición (orden por tarjeta).
- **Reverso solo ante incertidumbre.** Timeout o 91 ⇒ 0420. Un 92 o un 51 son resultados ciertos: no se reversan.
- **Idempotencia.** Clave `(terminal, stan, fecha_local, mti_base)`; huella SHA-256 sin campo 7 ni PIN block. El
  0420 repite el STAN de la original y su huella se calcula como si fuera el 0200.
- **PAN.** Tipos distintos `Pan`/`PanToken`; el enmascarado de logs se aplica a todo campo del JSON.
- **Deadlines escalonados.** terminal 30 s > gateway 12 s > router→issuer 8 s.

## Resultados de las pruebas

Corrida del 2026-11-25: `./mvnw -B verify -Dlean.model.required=true` → **BUILD SUCCESS**, 15 módulos,
**158 tests, 0 fallas, 0 errores, 0 omitidos**. Docker 29.9 (Testcontainers), JDK 21.0.12, Lean 4.36.0.

| Módulo | Clase | Tests | Tipo |
|---|---|---:|---|
| switch-common | `AuthorizationRequestTest`, `PanTest`, `PanMaskerProperties` | 13 | unit + propiedades jqwik |
| switch-common | `PanMaskingConverterTest`, `PanSafeJsonEncoderTest` | 7 | logs (texto y JSON) |
| iso8583 | `IsoMessagesTest` | 11 | unit |
| auth-api | `AuthorizationMessagesTest` | 2 | unit |
| switch-observability | `ObservabilityDefaultsTest`, `SwitchTelemetryTest` | 6 | unit |
| hsm-mock | `HsmMockTest` | 8 | unit + propiedades |
| token-vault | `TokenControllerTest`, `TokenFormatProperties` | 8 | MockMvc + propiedades |
| token-vault | `TokenVaultIT` | 5 | Postgres real |
| issuer-authorizer | `AuthorizationEngineTest` (A1–A9), `ReversalTest` (R1–R7) | 19 | aceptación |
| issuer-authorizer | `LedgerTest`, `IssuerGrpcServiceTest`, `OutboxMetricsTest` | 12 | unit + gRPC real |
| issuer-authorizer | `LeanModelProperties` | 1 | **Java vs Lean**, 300 secuencias con reversos (≈107 s) |
| issuer-authorizer | `JdbcIssuerStoreIT` (C1–C8) | 8 | Postgres 17 con roles reales, concurrencia |
| switch-router | `GrpcRoutingTest`, `RoutingTableTest`, `ReversalListenerTest` | 12 | gRPC in-process + unit |
| acquirer-gateway | `MessageProcessorTest` (G1–G5), `IsoTcpServerTest` | 23 | unit + TCP real |
| acquirer-gateway | `KafkaRouterClientTest`, `KafkaReversalSinkTest` | 8 | unit |
| terminal-simulator | `TerminalTest` | 2 | unit |
| qr-service, clearing-recon | `*ApplicationTests` | 2 | arranque del contexto |
| **e2e-tests** | `SwitchEndToEndIT` | 11 | **Kafka + 2 Postgres reales, 4 servicios** |

**Escenarios E2E:** retiro aprobado; retransmisión idempotente; 51 y consulta de saldo; MAC adulterado (63, nada llega
al emisor); BIN sin ruta (92); outbox publicado en Kafka; una transacción con el mismo `trace.id` y `rrn` en gateway,
router e issuer; reverso de la terminal que libera el hold vía SAF; emisor caído → 91 → 0420 automático → lápida →
la original reintentada recibe 12; métricas de todos los servicios; PAN ausente de todos los logs.

**Test basado en modelo:** además de comparar Java con Lean, exige que cada corrida ejercite los 5 efectos del reverso.
Última corrida: 52 liberaciones, 237 lápidas, 460 sin efecto, 94 duplicados y 68 colisiones.

**Cobertura (JaCoCo, agregada con los E2E):** **92,8 % de líneas, 81,8 % de ramas** (1779/1917 líneas). Cada módulo tiene
un piso en el build (75 % líneas / 65 % ramas por defecto, solo con sus propios tests): si baja, `verify` falla.

**Lean:** `lake build` verifica los 11 teoremas; ninguno depende de `sorryAx`.

**Imágenes:** las 6 imágenes con M2 construyen (`docker buildx bake`) y arrancan `healthy` con filesystem de solo
lectura, sin capabilities y con 512 MB; el 100 % de su stdout es JSON. Tamaños: 300–400 MB sin comprimir.

## Qué falta

**Decisiones pendientes del humano**
- Remoto del repo: hoy vive solo en local; el workflow de CI queda listo para cuando tenga remoto (fijar las actions
  por SHA al publicarlo).

**Seguridad (lo más importante que falta)**
- **OAuth 2.1 / FAPI 2.0** para la wallet (hoy el `walletId` va en la ruta) y rate limiting por usuario.
- KMS real, DUKPT, pgaudit, control dual, runbooks; archivo de clearing a S3 con object lock.

**Funcional**
- Contracargos y devoluciones de `DEBITO_SIN_DISPENSADO` (fuera del switch); reverso parcial de una extracción QR.
- El evento del outbox abre una traza nueva: falta enlazarlo con la autorización original.

**Milestones siguientes**
- **M4** chaos tests (Toxiproxy) y carga a 500 TPS; **M6** Terraform en el emulador, pentest desde ARTEX y write-up.
- Terraform y Helm: a cargo del humano.

## Requisitos y build
- JDK 21, Docker (Testcontainers). Maven no hace falta: `./mvnw` (o `mvnw.cmd` en Windows).
- Lean opcional para compilar `formal/` ([elan](https://github.com/leanprover/elan)); toolchain en `formal/lean-toolchain`.

```bash
cd formal && lake build && cd ..          # 22 teoremas + modelo ejecutable
./mvnw verify -Dlean.model.required=true  # unit, propiedades, Java vs Lean, integración, E2E, cobertura
docker buildx bake                        # imágenes de los 6 servicios
scripts/pipeline.sh                        # TODO: secretos, lean, tests, sast, sonar, trivy, imagenes, ZAP, Faraday
```

```bash
# un servicio endurecido (ejemplo)
docker run --read-only --tmpfs /tmp --cap-drop=ALL --security-opt no-new-privileges \
  -e KAFKA_BOOTSTRAP=kafka:9092 -e OTEL_EXPORTER_OTLP_ENDPOINT=http://otel-collector:4318 \
  -p 8583:8583 -p 8081:8081 mini-switch/acquirer-gateway:0.1.0-SNAPSHOT
```

Simulador de terminal: `java -cp ... dev.miniswitch.simulator.SimulatorMain localhost 8583 ATM00001 5 10000`
(host, puerto, terminal, cantidad, importe en centavos).

### Entorno completo local (switch + observabilidad) y CI

```bash
./scripts/dev-secrets.sh && ./scripts/dev-pki.sh && docker buildx bake
docker compose -f deploy/compose/compose.yaml up -d --wait
./scripts/demo.sh          # tarjetas de prueba + 3 retiros; Grafana en http://127.0.0.1:3000
./scripts/pipeline.sh      # pipeline completo (ADR 0028); scripts/ci.sh es el subconjunto del workflow
```

Detalle (redes, puertos, muestreo de trazas, hallazgos aceptados): [docs/operacion-local.md](docs/operacion-local.md).
