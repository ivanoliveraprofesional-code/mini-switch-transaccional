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
| M0 | Repo, `CLAUDE.md`, imágenes endurecidas, **Compose completo** con observabilidad, **pipeline de verificación** de un comando, en paralelo y adaptativo a la máquina (`scripts/pipeline.sh`, ADR 0028) |
| M1 | 0200/0210 + ledger + idempotencia + **PIN verificado en el CDE** (ADR 0024) |
| M2 | Reversos 0420 totales y **parciales** (campo 95), SAF **durable** en el gateway, reverso antes que la original, **STIP** sin PIN con advices 0120 (ADR 0025) y acumulado compartido entre routers (ADR 0027) |
| M3 | **QR** de un solo uso (EMVCo + HMAC), máquina de estados (teorema 4), saga con el emisor, depósitos verificados (ADR 0026), **reverso parcial** de una extracción dispensada en parte (campo 95, antes de la captura) |
| M5 | **Clearing** (captura), verificación independiente y anclaje de la cadena, archivo, **conciliación tripartita**, purga de idempotencia |
| Seguridad | **mTLS** en todo el tráfico (ADR 0018): identidad SPIFFE por CA (servicios y terminales), allowlist por operación; **Kafka** con certificado + SCRAM del mismo servicio y ACL; **Postgres** con certificado por rol + contraseña, `verify-full`; **CRL** recargado sin reiniciar. **Terminal comprometida** (ADR 0030): detector D1–D6, cuarentena automática compartida por Kafka, revocación humana |
| Lean | **55 teoremas** (27 principales auditados con `#print axioms`), ninguno con `sorryAx`; Java == Lean por tests basados en modelo (emisor, QR y estado de terminales) |
| Transversal | Logs JSON con `trace.id`/`rrn`, trazas OpenTelemetry, métricas Prometheus, dashboard (31 paneles) y 26 alertas |
| Plataforma | **Spring Boot 4.1** / Framework 7 / Jackson 3 (ADR 0029); runtime distroless debian13; broker Kafka 4.3.0 endurecido |
| M4 | **Caos** C1–C7 con Toxiproxy sobre el Compose y **carga** ISO 8583 propia (regresión + saturación) con invariantes de dinero I1–I6; cadena de hash en 16 cadenas con raíz Merkle (ADR 0033), caché de tokens (ADR 0032). En esta máquina: 22–26 TPS de techo por **I/O del disco** (HDD, `fdatasync` de 61 ms; ver Resultados) |
| Wallet | **OAuth 2.1 / FAPI 2.0** con Keycloak (PAR, PKCE, `private_key_jwt`), access token de 5 min **ligado por DPoP**, una wallet por token y scope por operación (ADR 0019); **rate limiting** por IP y por usuario en Valkey con respaldo local (ADR 0034) |
| M6 | **Adaptadores AWS** (ADR 0035) contra aws-emulator: KEK del vault en **KMS**, archivo de clearing en **S3 con Object Lock COMPLIANCE** (sin él no arranca), certificados de **ACM Private CA**, `X-Forwarded-*` solo desde el ALB, Keycloak con Postgres; **Terraform** de esos recursos y etapa `aws` (apply, plan sin cambios, smoke con los roles de las tareas, destroy). **M6b** (ADR 0036): la topología completa en Terraform (VPC de tres capas, SG por flujo, 6 RDS, MSK con mTLS, Valkey, ECS con el sidecar pki-sync, EFS, Cloud Map, NLB/ALB; ~290 recursos, smoke S5–S9 sobre lo desplegado) y **el switch en Kubernetes** con Helm (kind, Pod Security `restricted`, NetworkPolicy por red, demo de punta a punta; etapa `k8s`) |

Todas las specs y los 17 ADRs están **aceptados por el humano**.
Operación local, demo y pipeline: [docs/operacion-local.md](docs/operacion-local.md).

## Diagramas

Fuentes en [`docs/diagramas`](docs/diagramas). El `.drawio` (arquitectura, verificación, máquina de estados QR +
reversos, despliegue AWS, seguridad) es el **diseño objetivo**; los `.md` muestran **lo que hay hoy en el código**.

### Arquitectura implementada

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
    WAL["wallet"] -- "FAPI 2.0 + DPoP<br/>(Keycloak, ADR 0019)" --> QR["qr-service<br/>QR de un solo uso (M3)"]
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

| Diagrama | Qué muestra |
|---|---|
| [Arquitectura y tramos](docs/diagramas/01-arquitectura-implementada.md) | El diagrama de arriba con el protocolo, la seguridad y los tests de cada tramo |
| [Secuencia de un retiro](docs/diagramas/02-secuencia-0200.md) | 0200/0210 con los cortes de cada etapa (identidad, cuarentena, MAC, PIN, STIP) |
| [Reglas del emisor](docs/diagramas/03-reglas-del-emisor.md) | Árbol de decisión con PIN, igual en Java y Lean |
| [Modelo de datos](docs/diagramas/04-modelo-de-datos.md) | Las cinco bases con sus defensas |
| [Verificación](docs/diagramas/05-verificacion.md) | Teoremas Lean ↔ tests Java |
| [PAN y claves](docs/diagramas/06-pan-y-claves.md) | Dónde vive el PAN y qué clave o certificado protege cada tramo |
| [Reversos](docs/diagramas/07-reversos.md) | 0420, SAF, reverso parcial, reverso antes de la original, terminal en cuarentena |

## Qué está implementado

### Librerías (`libs/`)
| Módulo | Contenido |
|---|---|
| `switch-common` | Modelo canónico `AuthorizationRequest`/`AuthorizationResponse`, `IdempotencyKey`, `Money` (long de unidades menores, `Math.addExact`), `Pan`/`PanToken` (el token nunca pasa Luhn), `IsoText`, `PanSafeJsonEncoder` (logs JSON ECS enmascarados), `TerminalStatus` |
| `iso8583` | Perfil ISO 8583 sobre jPOS 2.1.10, framing de 2 bytes, MAC canónico como último campo, `FinancialRequest.parse` para 0200 y 0400/0420/0421 |
| `payment-crypto` | Interfaces `MacService`, `PinTranslator`, `KeyManager`; claves solo por `KeyAlias` |
| `auth-api` | Contrato gRPC del emisor (`Authorize`, `Reverse`, `Advise`, `Credit`, `Capture`) y topics Kafka |
| `ledger-core` | Ledger de doble entrada y cadena de hash (formato v1): lo escribe el emisor y lo verifica la conciliación |
| `switch-observability` | Auto-configuración común: OTLP, Prometheus en :8081, probes, baggage `rrn`, OpenAPI en management |
| `switch-tls` | mTLS: material PEM, identidad SPIFFE por CA, allowlists, CRL con recarga, JDBC con certificado por rol, Kafka SASL_SSL |
| `switch-tls-testing` | Solo tests: PKI efímera, CRL, Kafka y Postgres con TLS |
| `kafka-spiffe-principal` | Principal builder del broker: identidad del certificado == usuario SCRAM, si no ANONYMOUS |
| `terminal-status` | Tablero del estado de terminales y feed del topic compactado `terminal.status` |

### Servicios (`services/`)
| Servicio | Qué hace hoy |
|---|---|
| `hsm-mock` | HSM didáctico: AES-CMAC, PIN block ISO 9564 formato 0 con TDES, traducción TPK→ZPK, PVV |
| `token-vault` | Única bóveda del PAN: envelope encryption, índice HMAC, verificación de PIN; destokenización cerrada |
| `acquirer-gateway` | ISO 8583 sobre TLS 1.3 con certificado de terminal, MAC antes de cualquier efecto, tokenización, PIN, request/reply por Kafka (12 s). Origina el 0420 (SAF durable). Detector D1–D5 y cuarentena de terminales |
| `switch-router` | Ruteo por BIN con deadline gRPC de 8 s, STIP sin PIN con acumulado en Postgres, reenvío de reversos y advices con reintento y DLT |
| `issuer-authorizer` | Motor sin Spring: autorización con PIN, reversos totales y parciales, lápidas, advices, créditos, captura, ledger encadenado, outbox |
| `qr-service` | QR de un solo uso: máquina de estados (teorema 4), saga con el emisor por outbox, depósitos verificados; terminales solo ACTIVE |
| `clearing-recon` | Clearing diario: captura, verificación de toda la cadena, ancla, archivo, conciliación R1–R10, D6 y API de operaciones de terminales |
| `terminal-simulator` | ATM simulado: retiro, consulta, MAC adulterado, retransmisión, 0420 y 0421 |

### Modelo formal (`formal/`, Lean 4 sin Mathlib)
| Teorema | Enunciado |
|---|---|
| 1 `ledger_always_balanced` | Cualquier secuencia de operaciones (autorizaciones, reversos, advices, créditos, capturas) deja el ledger sumando 0 |
| 2 `*_idempotent` | Repetir una autorización, reverso, advice, crédito o captura no cambia el estado y devuelve lo mismo |
| 3 `reversal_before_original` / `reversal_restores_balances` | Un 0420 antes de su 0200 no tiene efecto y la original se rechaza; reversar una aprobada restaura todos los saldos |
| `advice_then_late_original_no_double_debit` | Un 0200 tardío después de un advice de STIP no debita dos veces |
| 4 QR | Un token se consume a lo sumo una vez; toda sesión termina en exactamente un estado final |
| cadena de hash | La cadena anclada es única; una manipulación se detecta |
| `available_never_negative` | Disponible + exposición STIP nunca es negativo |
| 7 MAC / PIN | Un mensaje con MAC inválido o un PIN bloqueado no mueven dinero |
| captura | La captura no cambia saldos de clientes; un reverso sin hold no mueve dinero |
| 9 Terminal | REVOKED es absorbente; una terminal revocada no mueve dinero nunca más; en cuarentena no lo mueve hasta el release |

`#print axioms` de los 27 principales: ninguno depende de `sorryAx`.

### Contenedores
Un `Dockerfile` multi-etapa para los servicios y otro para el broker Kafka (`docker buildx bake` construye los 7).
Detalle en [ADR 0023](docs/adr/0023-imagenes-de-contenedor.md).
- Runtime **distroless** sin shell, usuario no root 65532, archivos de solo lectura para la app, imágenes base por digest.
- Funciona con `--read-only`, `--cap-drop=ALL` y `no-new-privileges`.
- Empaqueta el JAR que probó el pipeline (sin Maven en Docker; JAR reproducibles para reusar el caché), JRE mínima con
  `jlink` + `jdeps`, capas de Spring Boot, **AppCDS**.
- Sin heap dumps (tendrían PAN en claro). HEALTHCHECK con un programa Java mínimo.
- Broker Kafka 4.3.0 con paquetes actualizados, JAR corregidos y sin Jetty/jline: 0 CVE altas o críticas.

### Observabilidad
Detalle en [`docs/observabilidad.md`](docs/observabilidad.md) y [ADR 0022](docs/adr/0022-observabilidad.md).
- **Logs JSON** (una línea por evento, campos ECS) con `trace.id`, `span.id`, `rrn` y `service.name`.
- **Trazas OpenTelemetry**: la traza de una transacción atraviesa TCP, HTTP, Kafka y gRPC; el RRN viaja como baggage.
- **Métricas de negocio**: aprobación por código, latencias p50/p95/p99, volumen aprobado, MAC inválidos,
  destokenizaciones, reversos por origen y efecto, SAF pendiente, outbox, lag de Kafka, JVM y pool de Postgres.
- **Dashboard** Grafana (31 paneles) y 26 **alertas** Prometheus en [`observability/`](observability).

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

Última corrida de `scripts/pipeline.sh` completo (2026-11-30, 81 min; las etapas que fallaron, re-corridas con el código final; caos y carga de la corrida del 2026-11-29, M6b no los toca):

| Etapa | Resultado |
|---|---|
| secretos (gitleaks) | sin secretos en el historial |
| lean | 56 teoremas, ninguno con `sorryAx` |
| tests (`mvnw verify`) | 725 tests, 0 fallas: unit, propiedades (jqwik), Java == Lean, Testcontainers (incluido aws-emulator), E2E, corpus de fuzzing; piso de cobertura por módulo |
| sast (Semgrep) | 0 hallazgos (reglas públicas + invariantes propias) |
| sonar | quality gate OK: cobertura 88,9 %, 0 bugs, 0 vulnerabilidades, 0 hotspots, 0 code smells, duplicación 0,1 % |
| dependencias, config, imagenes (Trivy) | 0 altas o críticas con parche en POM, JAR, Dockerfile/Compose, Terraform y las imágenes |
| fuzz (Jazzer) | framing, parser 8583 y procesador del gateway sin hallazgos nuevos |
| dast | Compose desde cero + demo; ZAP baseline 67 PASS; ZAP activo sobre las 7 combinaciones API/identidad sin alertas de riesgo medio o alto |
| aws | aws-emulator limpio: `terraform apply` (291 recursos), plan sin cambios, smoke S1–S9 (roles de las tareas, RDS por TLS 1.3, MSK por mTLS, security groups), destroy verificado |
| k8s | kind + Helm: 15 pods con Pod Security `restricted`, demo de punta a punta y NetworkPolicy probada por la negativa |
| caos, carga | C1–C7 OK; regresión 14,0 TPS y saturación 24,8 TPS con 0 inesperados e invariantes I1–I6 (techo por I/O del disco, abajo) |
| faraday | 20 reportes consolidados en un workspace por corrida |

**Carga: el límite es el disco.** La meta del diseño es 500 TPS con p99 < 300 ms; en esta máquina la saturación da 22–26 TPS (p50 de 0,66 s en la regresión), sin errores inesperados y con los invariantes de dinero cumplidos. El techo es de I/O del disco, no del diseño: Docker vive en un disco mecánico (HDD) donde cada `fdatasync` de Postgres tarda 61 ms (~16 por segundo, medido; ADR 0033), y cada autorización confirma su asiento con un commit durable (`synchronous_commit` queda en `on`: con dinero no se acusa un commit que un corte de luz puede perder). Las 16 cadenas con group commit (ADR 0033) ya sacaron lo que el diseño puede sacarle a ese disco.

Hallazgos de las pruebas, con su test de regresión, en [`docs/agent-log.md`](docs/agent-log.md) (p. ej. el MAC en
hexadecimal minúsculo que verificaba igual, un importe máximo que desbordaba el límite diario, un RRN con U+FFFF).

## Qué falta

- **Write-up** del proyecto (diseño §1), con el material del agent-log.
- **Pentest**: lo resuelve el humano aparte, fuera de este repo.

Descartado por decisión del humano (2026-11-30): despliegue en AWS real (todo corre contra aws-emulator y kind),
Renovate/Dependabot, contracargos y devoluciones de `DEBITO_SIN_DISPENSADO` (fuera del switch), demos grabadas y la
métrica de código escrito por agente vs. humano.

## Requisitos y build
- JDK 21, Docker (Testcontainers). Maven no hace falta: `./mvnw` (o `mvnw.cmd` en Windows).
- Lean opcional para compilar `formal/` ([elan](https://github.com/leanprover/elan)); toolchain en `formal/lean-toolchain`.

```bash
cd formal && lake build && cd ..          # teoremas + modelo ejecutable
./mvnw verify -Dlean.model.required=true  # unit, propiedades, Java vs Lean, integración, E2E, cobertura
./mvnw -DskipTests package && scripts/jars.sh && docker buildx bake   # las 7 imágenes
scripts/pipeline.sh                        # todo, en paralelo (~1 h); scripts/pipeline.sh tests sonar: etapas sueltas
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
./scripts/dev-secrets.sh && ./scripts/dev-pki.sh
./mvnw -DskipTests package && scripts/jars.sh && docker buildx bake
docker compose -f deploy/compose/compose.yaml up -d --wait
./scripts/demo.sh          # tarjetas de prueba + 3 retiros; Grafana en http://127.0.0.1:3000
./scripts/pipeline.sh      # pipeline completo (ADR 0028); scripts/ci.sh es el subconjunto del workflow
./scripts/revoke-terminal.sh ATM00002   # revocacion humana de una terminal (ADR 0030)
```

Detalle (redes, puertos, muestreo de trazas, hallazgos aceptados): [docs/operacion-local.md](docs/operacion-local.md).
