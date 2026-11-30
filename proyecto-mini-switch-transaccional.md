# Mini Switch Transaccional — Diseño técnico

> Proyecto personal de portfolio: un switch de pagos simplificado, estilo red de cajeros/POS,
> construido con agentes (Claude Code) bajo diseño y revisión humana.
> **Regla de oro:** todo desde cero. Nada de código, configuraciones, nombres internos ni
> especificaciones propietarias de ningún empleador. Solo estándares públicos (ISO 8583, EMVCo QR)
> y conocimiento general del dominio.

---

## 1. Objetivo

Demostrar tres cosas con un solo repositorio:

1. **Dominio de pagos**: flujos reales de autorización, reversos, timeouts, conciliación.
2. **Diseño de sistemas** (DDIA aplicado): consistencia, idempotencia, particionado, fallas parciales.
3. **Ingeniería con agentes**: cómo se diseña, se acota, se verifica y se controla el trabajo de un
   agente sobre un sistema crítico. Esto es lo diferencial: el repo documenta *el proceso*, no solo el código.

Entregables:
- Repo público en GitHub con código, tests, infraestructura como código y docs.
- `docs/adr/` con decisiones de arquitectura.
- `docs/agent-log.md`: bitácora de qué hizo el agente, qué rompió, cómo se detectó y qué se corrigió.
- Un write-up final (post de LinkedIn / blog) de 1500–2500 palabras.

---

## 2. Arquitectura general

```
 ┌──────────────┐  ISO 8583/TCP   ┌──────────────────┐   Kafka    ┌───────────────────┐
 │ Simulador    │ ──────────────▶ │ Acquirer Gateway │ ─────────▶ │ Switch / Router   │
 │ ATM / POS    │ ◀────────────── │ (framing, MAC,   │ ◀───────── │ (ruteo por BIN,   │
 └──────────────┘                 │  timeouts)       │            │  stand-in, STIP)  │
                                  └──────────────────┘            └─────────┬─────────┘
 ┌──────────────┐  REST/JSON                                                │ ISO 8583 / gRPC
 │ Simulador    │ ──────────────▶ ┌──────────────────┐                      ▼
 │ Wallet QR    │                 │ QR Service       │            ┌───────────────────┐
 └──────────────┘                 │ (emisión/lectura │ ─────────▶ │ Issuer Authorizer │
                                  │  QR, sesiones)   │            │ (cuentas, ledger, │
                                  └──────────────────┘            │  límites, fraude) │
                                                                  └─────────┬─────────┘
                                                                            │ outbox → Kafka
                                  ┌──────────────────┐            ┌─────────▼─────────┐
                                  │ Clearing &       │ ◀───────── │ Event store /     │
                                  │ Reconciliation   │            │ histórico         │
                                  └──────────────────┘            └───────────────────┘
```

### Componentes

| Servicio | Responsabilidad | Conceptos clave |
|---|---|---|
| `terminal-simulator` | Genera tráfico ATM/POS (0100/0200/0400/0420/0800) con perfiles de carga | Generación de STAN, reintentos, timeouts del lado terminal |
| `acquirer-gateway` | Recibe ISO 8583 por TCP, framing (length-prefix), valida MAC, normaliza a modelo interno | Backpressure, conexiones persistentes, network management (echo/sign-on) |
| `switch-router` | Ruteo por BIN/rango, stand-in processing (STIP) si el emisor no responde | Tablas de ruteo versionadas, circuit breaker, timeouts escalonados |
| `issuer-authorizer` | Autoriza contra cuentas: saldo, límites diarios, reglas de fraude | **Ledger de doble entrada**, holds/capturas, idempotencia |
| `qr-service` | Extracción y depósito con QR: genera QR de un solo uso, vincula sesión wallet ↔ terminal | Expiración, máquina de estados, prevención de replay |
| `clearing-recon` | Batch de fin de día: genera archivo de clearing, concilia contra el ledger, reporta diferencias | Exactly-once efectivo, reprocesamiento, reportes de excepciones |
| `token-vault` | Único lugar donde existe el PAN (cifrado); tokeniza y destokeniza. Dentro del CDE | Alcance PCI mínimo, envelope encryption, destokenización auditada |
| `hsm-mock` | Simula HSM: PIN blocks (ISO 9564 formato 0), MAC, claves de zona | **Solo para fines didácticos**, claves fake, nunca crypto casera en prod |

---

## 3. Stack

- **Lenguaje:** Java 21 (virtual threads donde aplique), Spring Boot 3.x.
- **ISO 8583:** jPOS (estándar de facto open source) o j8583 para el empaquetado.
- **Mensajería:** Kafka (particionado por PAN tokenizado / account id para orden por cuenta).
- **Base de datos:** PostgreSQL (ledger y estado), con constraints fuertes.
- **Cache / locks cortos:** Redis (sesiones QR, rate limiting). Nada crítico de consistencia en Redis.
- **Observabilidad:** OpenTelemetry (trazas end-to-end con el RRN como atributo), Prometheus, Grafana.
- **Infra local:** Docker Compose para dev; `kind` + Helm para simular OpenShift/Kubernetes.
- **Infra AWS local:** Terraform contra **aws-emulator** (ECS Fargate, RDS PostgreSQL, MSK, ElastiCache,
  Payment Cryptography, KMS, Secrets Manager, S3). Justificación completa, fidelidad del emulador y fallbacks
  en `arquitectura-punta-a-punta.md`. Todo es local, sin AWS real. Seguridad en su sección 7: como el emulador no
  aplica IAM ni security groups, los controles de seguridad se ejecutan y se atacan en Docker Compose.
- **Testing:** JUnit 5, Testcontainers, tests de propiedades (jqwik), Toxiproxy para chaos, k6 o Gatling para carga.

---

## 4. Flujos principales

### 4.1 Extracción con tarjeta (0200 → 0210)
1. Terminal envía 0200 con STAN, RRN, PAN, monto, PIN block.
2. Gateway valida MAC, traduce PIN block (hsm-mock), publica comando.
3. Router resuelve emisor por BIN, aplica timeout (p. ej. 8 s).
4. Issuer: chequeo de idempotencia → reglas → **hold** en ledger → responde 00 / 51 / 61 / etc.
5. Terminal dispensa y confirma; si no confirma → reverso.

### 4.2 Reversos y timeouts (0400/0420)
- Si el gateway no recibe respuesta a tiempo, genera **reverso automático** (0420) y lo reintenta
  con store-and-forward hasta recibir 0430.
- El issuer debe soportar **reverso antes que la original** (llega el 0420 y después el 0200 tardío):
  registrar el reverso "huérfano" y rechazar la original cuando llegue.
- Este es *el* caso para demostrar dominio: documentarlo con un diagrama de secuencia y un test.

### 4.3 Extracción con QR
1. Wallet pide extracción por X monto → `qr-service` genera token de un solo uso (TTL 120 s).
2. Terminal escanea, envía token + id de terminal.
3. Máquina de estados: `CREATED → SCANNED → AUTHORIZED → DISPENSED | EXPIRED | REVERSED`.
4. Saga con compensación: si falla el dispensado, se libera el hold.
5. Anti-replay: el token se consume con `UPDATE ... WHERE state = 'CREATED'` (compare-and-set).

### 4.4 Depósito con QR
- Igual que la extracción pero con conteo de billetes asincrónico: el crédito queda
  `PENDING_VERIFICATION` hasta conciliación con el conteo de la terminal.

### 4.5 Clearing y conciliación
- Batch diario: todo lo autorizado y no reversado → archivo de clearing.
- Conciliación tri-partita: ledger ↔ eventos del switch ↔ reportes de terminal.
- Las diferencias van a una tabla de excepciones con causa probable.

---

## 5. Decisiones de diseño (cada una = un ADR)

1. **Idempotencia**: clave natural `(terminal_id, stan, fecha_local, mti_base)` + RRN.
   Tabla `processed_messages` con unique constraint; la respuesta original se guarda y se re-envía
   ante duplicados.
2. **Ledger de doble entrada inmutable**: nunca `UPDATE` de saldo; saldo = proyección de asientos.
   Holds como asientos contra una cuenta transitoria.
3. **Outbox pattern** para publicar eventos desde el issuer sin dual-write.
4. **Orden por cuenta**: partición Kafka por account id; consumidores idempotentes.
5. **Stand-in processing**: el router autoriza con límites reducidos si el emisor cae,
   y encola advices (0120) para cuando vuelve.
6. **Timeouts escalonados**: terminal > gateway > router > issuer, para que el reverso siempre lo
   origine una sola capa.
7. **Tokenización del PAN** desde el gateway: ningún servicio interno ve el PAN en claro
   (y los logs nunca lo muestran — test automático que lo verifica).
8. **Ledger encadenado por hash** (evidencia de manipulación, sin blockchain): cada journal guarda
   `seq`, `prev_hash` y `entry_hash = SHA-256(prev_hash || serialización canónica del journal)`.
   Postgres prohíbe `UPDATE`/`DELETE` sobre el ledger (trigger + permisos). El hash de cabeza se
   **ancla fuera de la base** una vez por día (archivo de clearing + AWS Backup Vault Lock; S3 Object Lock solo si el spike confirma que el emulador lo aplica): sin ancla
   externa, quien controla la base podría recalcular toda la cadena. La conciliación recorre la cadena
   y la compara contra el ancla. Cadena global sobre journals; si el lock de la cabeza se vuelve cuello
   de botella en carga, se particiona por shard y se ancla una raíz Merkle de las cabezas.
   No se usa blockchain: hay un operador central confiable, el consenso solo agrega latencia y los
   datos de tarjeta no pueden ir a un registro replicado.

### Mapeo a DDIA

| Capítulo DDIA | Dónde aparece en el proyecto |
|---|---|
| Cap. 5 Replicación | Réplica de lectura para histórico, lag de réplica y consultas de saldo |
| Cap. 6 Particionado | Particionado por cuenta en Kafka y en el ledger |
| Cap. 7 Transacciones | Holds, aislamiento, write skew en límites diarios |
| Cap. 8 Problemas de sistemas distribuidos | Timeouts, reversos, mensajes tardíos, relojes |
| Cap. 9 Consistencia y consenso | Compare-and-set del token QR, unicidad |
| Cap. 11 Stream processing | Outbox, consumidores idempotentes, event store |
| Cap. 12 Futuro de los sistemas de datos | Conciliación como verificación end-to-end ("trust, but verify") |

---

## 6. Ingeniería con agentes (la parte diferencial)

### Setup
- `CLAUDE.md` en la raíz: arquitectura, convenciones, comandos de build/test, invariantes que
  **nunca** se pueden romper (doble entrada balanceada, PAN nunca en logs, idempotencia).
- `docs/specs/`: una spec corta por feature *antes* de pedirle código al agente.
- Cada servicio con su propio `CLAUDE.md` acotado.

### Flujo de trabajo
1. **Vos escribís la spec y el ADR** (diseño humano).
2. El agente escribe primero los tests de aceptación a partir de la spec → vos los revisás.
3. El agente implementa hasta que los tests pasen.
4. Gates automáticos: build, tests, tests de invariantes (property-based), análisis estático, chequeo de PAN en logs.
5. Revisión humana del diff + una pasada de review con un segundo agente.
6. Registrar en `docs/agent-log.md`: tarea, qué falló, cómo se detectó, cuánto se corrigió a mano.

### Invariantes como red de seguridad
Los tests de propiedades son lo que permite dejar trabajar al agente sin miedo:
- La suma de todos los asientos del ledger es siempre 0.
- Ningún mensaje procesado dos veces genera dos efectos.
- Toda transacción autorizada termina en exactamente un estado final.
- Un token QR nunca se consume dos veces, aun bajo concurrencia.

### Verificación formal con Lean (obligatoria)
> **Nota:** las invariantes críticas no alcanza con testearlas: también se tienen que **probar en Lean 4**.
> Lean no verifica el código Java directamente. Se verifica un **modelo formal ejecutable** del núcleo
> (ledger, idempotencia, máquinas de estado, reversos) y el Java se contrasta contra ese modelo
> con tests basados en modelo (jqwik genera secuencias de mensajes; el resultado Java debe coincidir con el modelo Lean).
>
> Teoremas mínimos a probar:
> - Todo asiento del ledger balancea: la suma total es siempre 0, después de cualquier secuencia de operaciones.
> - Idempotencia: procesar un mensaje duplicado no cambia el estado.
> - Reverso antes de la original: si llega el 0420 antes del 0200, la original se rechaza y el saldo queda intacto.
> - Máquina de estados QR: un token se consume como máximo una vez; toda sesión termina en exactamente un estado final.
> - Holds: saldo disponible = saldo contable − holds activos, y nunca es negativo sin sobregiro autorizado.
> - Cadena de hash: si dos ledgers verifican contra el mismo hash de cabeza anclado, son idénticos asiento por asiento
>   (es decir, cualquier modificación retroactiva se detecta). Se prueba suponiendo la función de hash inyectiva,
>   que es el modelo ideal de resistencia a colisiones: Lean no puede probar propiedades de SHA-256 en sí.
> - Seguridad: un mensaje con MAC inválido no produce ningún efecto sobre el estado.
>
> Ubicación sugerida: `formal/` (proyecto Lean con Mathlib) + `docs/adr/` con un ADR sobre el alcance de la verificación.
> Milestone: el modelo Lean del ledger entra en M1; reversos en M2; QR en M3.

### Qué medir (para el write-up)
- Cantidad de defectos atrapados por cada gate.
- Tipos de error recurrentes del agente (y qué cambio en `CLAUDE.md`/specs los evitó).

---

## 7. Chaos y carga

Escenarios con Toxiproxy, cada uno con un test y un dashboard:
- Latencia de 10 s en el issuer → debe dispararse el reverso y el STIP.
- Corte de red a mitad de la respuesta → la terminal reintenta, el issuer no duplica.
- Kafka caído → el outbox acumula y drena al volver, sin pérdida.
- Reinicio del issuer en medio de un batch de clearing → el batch se reanuda sin duplicar.
- Carga: 500 TPS sostenidos en local, p99 < 300 ms en autorización. **Medido** (M4): 22–26 TPS de techo y p50 de 0,66 s, con los invariantes cumplidos. El techo es de I/O del disco, no del diseño: Docker vive en un disco mecánico (HDD) donde cada `fdatasync` de Postgres tarda 61 ms (~16 por segundo, medido; ADR 0033), y cada autorización confirma su asiento con un commit durable (`synchronous_commit` queda en `on`: con dinero no se acusa un commit que un corte de luz puede perder). Las 16 cadenas con group commit (ADR 0033) ya sacaron lo que el diseño puede sacarle a ese disco.

---

## 8. Milestones

| # | Alcance | Duración estimada |
|---|---|---|
| M0 | Repo, `CLAUDE.md`, Docker Compose, CI, esqueleto de servicios + spike de fidelidad del aws-emulator | 1 semana |
| M1 | 0200/0210 end-to-end + ledger + idempotencia | 2 semanas |
| M2 | Reversos, timeouts, store-and-forward, reverso antes de la original | 2 semanas |
| M3 | QR extracción/depósito con máquina de estados y saga | 2 semanas |
| M4 | Observabilidad completa + chaos tests | 1–2 semanas |
| M5 | Clearing y conciliación | 1–2 semanas |
| M6 | Despliegue Terraform en aws-emulator + Kubernetes con Helm + write-up (el pentest lo resuelve el humano aparte) | 1–2 semanas |

Cada milestone cierra con: ADRs al día y entrada en el agent-log. (Las demos grabadas se descartaron: decisión del humano, 2026-11-28. También descartados, 2026-11-30: AWS real, Renovate/Dependabot, contracargos y la métrica de código agente vs. humano.)

---

## 9. Cómo usarlo en el CV y en entrevistas

- Línea de CV: *"Diseñé un switch de pagos ISO 8583 open source (autorización, reversos, QR,
  conciliación) desarrollado con agentes de IA bajo invariantes verificadas por property-based testing."*
- En system design: es tu caso propio para hablar de idempotencia, sagas, timeouts y consistencia.
- En "¿cómo usás IA?": el agent-log es la respuesta concreta, con números.
