# Agent log

Bitácora de qué hizo el agente, qué rompió, cómo se detectó y qué se corrigió (diseño §6).

---

## 2026-11-25 — Sesión 1: M0 (sin infraestructura) + M1

**Pedido humano:** "empezar con el desarrollo, no te metas con la infraestructura, cumplir los estándares de los
archivos". Sesión autónoma; specs y ADRs redactados por el agente como **borradores pendientes de revisión**.

### Qué se construyó
- 4 librerías (`switch-common`, `iso8583`, `payment-crypto`, `auth-api`) y 8 servicios (6 con lógica, 2 esqueletos).
- Modelo Lean 4 con 7 teoremas de M1 (1, 2, 5a, 5b, 6, 6-corolario, 7) sin `sorry`, + ejecutable para tests basados en modelo.
- 84 tests (unit, propiedades jqwik, Testcontainers/Postgres 17). `./mvnw verify` verde en los 13 módulos.

### Defectos encontrados y qué gate los atrapó
| # | Defecto | Gate | Corrección |
|---|---|---|---|
| 1 | `PanMasker` elegía una sola ventana Luhn por run de dígitos: con dos PAN concatenados, una ventana que cruzaba el límite dejaba el segundo PAN visible en el log | Propiedad jqwik `dosPanSeguidosSeEnmascaranAmbos` (contraejemplo encogido automáticamente) | Enmascarar la unión de todas las ventanas Luhn-válidas. Trade-off: puede sobre-enmascarar tokens en logs |
| 2 | Test del converter de logback escribía vacío | Test unitario | `LoggerContext` creado a mano necesita `MDCAdapter` (error del test, no del código) |
| 3 | `SELECT ... FOR UPDATE` sobre `account` falla para `issuer_app` (exige privilegio UPDATE) | Test de integración con roles reales | Advisory lock por cuenta (ADR 0021). Hallazgo de diseño: mínimo privilegio y locks de fila chocan |
| 4 | Tests de integración que se contaminaban: el test de manipulación rompía el ledger compartido y otros tests veían la cadena rota | `JdbcIssuerStoreIT` (fallas dependientes del orden) | Base propia para el test destructivo. Mientras se diagnosticaba se cambió `Timestamp` por `OffsetDateTime` UTC (preventivo, no se demostró que fuera la causa) |
| 5 | `sed` del agente rompió paréntesis al reemplazar llamadas (`createdAt(, ...)`) | Compilación | Corrección manual. Lección: no usar regex sobre llamadas anidadas |
| 6 | Token de prueba elegido a mano pasaba Luhn | Validación de `PanToken` | Tests generan tokens con helper que garantiza no-Luhn |
| 7 | `directExecutor()` en el servidor gRPC in-process hacía que el deadline no cortara al emisor lento | Test de deadline | Servidor con executor propio |
| 8 | Pruebas Lean: `simp` no cerraba aritmética simple; `authorize` con destructuring dificultaba la prueba de idempotencia | `lake build` | `omega` explícito; reescribir `authorize` con `let d := decide s r` |

### Hallazgos de diseño para revisión humana
1. **jPOS 3.x requiere Java 24** → se usa 2.1.10 (ADR 0002).
2. **Verificación de PIN imposible en el emisor tal como está diseñada**: ISO 9564-0 está atado al PAN y el emisor solo
   ve tokens. Tres opciones en `docs/specs/M1-autorizacion-0200.md` §ABIERTO. Hoy el PIN se traduce pero no se verifica.
3. **SERIALIZABLE vs lock explícito** para el write skew de límites (ADR 0021).
4. **Día de negocio** tomado del reloj del emisor, no del campo 13 de la terminal.
5. **Lean sin Mathlib** (ADR 0011).
6. El índice de PAN en `token-vault` usa HMAC con clave propia (el diseño no lo especificaba).

### Qué quedó pendiente / deuda explícita
- mTLS en gRPC, Kafka, vault y terminales (ADR 0018): hoy texto plano, marcado `PENDIENTE` en el código.
- Reverso automático 0420 en timeout del gateway (M2): hoy responde 91.
- PIN: decisión abierta (arriba).
- Relay del outbox implementado pero sin test con Kafka real.
- No hay test end-to-end gateway→Kafka→router→issuer: requiere Kafka + Postgres levantados juntos (Compose = infra,
  fuera del alcance pedido). Cada tramo está probado por separado.
- Purga de `processed_message` (MMDD se repite cada año).

### Métricas (para el write-up)
- Código: 100 % generado por el agente en esta sesión; 0 líneas corregidas a mano por el humano (todavía sin revisión).
- Defectos atrapados por gate: propiedades jqwik 1 · tests de integración con Postgres real 2 · compilación/Lean 2 ·
  tests unitarios 3.
- Herramientas: Maven Wrapper en el repo; Lean instalado temporalmente fuera del repo para compilar `formal/`.

---

## 2026-11-25 — Sesión 2: documentación y diagramas

**Pedido humano:** resumen de lo implementado, diagramas en su propia carpeta y en el README, resultados de pruebas,
detalles de implementación y lista de pendientes.

- Diagramas movidos a `docs/diagramas/`: el `.drawio` (diseño objetivo) + 6 diagramas Mermaid de lo implementado
  (arquitectura, secuencia 0200, reglas del emisor, modelo de datos, verificación Lean↔Java, PAN y claves).
  Embebidos en el `README.md`.
- `./mvnw -B verify`: BUILD SUCCESS, 13 módulos, 84 tests, 0 fallas, 0 omitidos; `LeanModelProperties` corrió 300
  secuencias contra el ejecutable Lean ya compilado (109 s). `lake build` **no** se re-ejecutó (Lean no instalado).
- Hallazgo de entorno: `JAVA_HOME` apunta a un symlink (`D:\Program Files\java\jdk-21`) que `mvnw` no resuelve en
  Git Bash; se usó `C:\Program Files\Java\jdk-21.0.12`.
- Sin cambios de código.

---

## 2026-11-25 — Sesión 3: contenedores, observabilidad, E2E, cobertura, PIN y M2 (reversos)

- `.gitignore`, `.dockerignore`, `Dockerfile` (distroless nonroot + JRE jlink + AppCDS, digests fijados) y `docker-bake.hcl`; las 6 imágenes construyen; gateway verificado con `--read-only --cap-drop=ALL` (healthy, arranque −26 % con CDS). ADR 0023.
- Logs JSON ECS (`PanSafeJsonEncoder`, enmascara todo campo), `libs/switch-observability` (OTLP, Prometheus en :8081, baggage `rrn`), métricas de negocio, dashboard Grafana y alertas. ADR 0022. Hallazgo: gateway/router/issuer no exponían health ni métricas.
- `e2e-tests`: 11 escenarios con Kafka + 2 Postgres reales (incluye trazabilidad por trace.id y reversos). JaCoCo con reporte agregado (88,8 % líneas antes de M2).
- PIN: `docs/specs/pin-verificacion-propuestas.md`. Corrección: la spec M1 decía que el formato 4 eliminaba la dependencia del PAN; es falso.
- M2: spec, ADR 0007, modelo Lean con reversos (11 teoremas sin sorry, nuevos 3, 3b, 2', 7'), motor Java `reverse` con lápida, V3, gRPC `Reverse`, SAF por Kafka (`auth.reversals` + DLT), reverso automático en el gateway, 0420/0421 de terminal.
- Defectos atrapados: generador del test basado en modelo que casi no ejercitaba liberaciones (lo detectó la estadística de jqwik, 0,45 %); `SpringApplicationBuilder.properties` con menor precedencia que los defaults; heredocs del shell.
- Pendiente: SAF durable en el gateway, reversos parciales, STIP, umbral de cobertura en el build, README de esta sesión.
- Continuación: cobertura post-M2 92,8 % líneas / 81,8 % ramas (agregado); piso por módulo en el build (`coverage-gate`), probado en ambos sentidos. README, `CLAUDE.md` de servicios y docs de observabilidad actualizados.
- Defecto atrapado por el build de la imagen: al agregar `e2e-tests` al reactor, el `.dockerignore` y el `Dockerfile` no incluían su POM y Maven no podía leer el proyecto. Corregido (se copia solo el POM). Un smoke test previo había dado verde porque corrió las imágenes viejas: se detectó comparando la fecha de creación.
- Bloqueo de entorno: el disco C: se llenó (0 MB libres; Docker Desktop ocupa ~29 GB) y Docker Desktop se cayó durante la reconstrucción. Imágenes con M2 sin reconstruir.
- Incidente de disco (resuelto): con C: lleno, el build dejó corrupta la base bbolt de BuildKit dentro de la VM de Docker y `dockerd` entraba en pánico al arrancar ("Page expected to be: 140, but self identifies as 0"). Diagnóstico por los logs de Docker Desktop; arreglo: adjuntar `docker_data.vhdx` con `wsl --mount`, renombrar `/data/docker/buildkit` a `buildkit.corrupto-20261125` (14 MB, reversible) y relanzar. Docker volvió sin perder imágenes ni los contenedores del usuario.
- Espacio liberado en C: (de 0 a 26,6 GB): toolchains de Lean de esta sesión y de la de M1 (6,6 GB), caché DirectX de NVIDIA (10,8 GB), caché de pip y crash dumps, contenedores e imágenes de prueba propios. No se tocó nada del usuario (ARTEX, juegos, navegadores, app de Claude, WinGet).
- Imágenes con M2 reconstruidas y verificadas (healthy endurecidas, stdout 100 % JSON, métrica del SAF presente).

---

## 2026-11-25 — Sesión 4: PIN (A), M2 completo, entorno Compose + observabilidad + CI

- Decisión humana: PIN por propuesta A (ADR 0024, verificación en el CDE con PVV). Implementado de punta a punta
  (HSM → vault `/v1/pin/verify` → issuer; 55/75, contador de intentos con grant por columna).
- M2 terminado: STIP solo sin PIN con advice 0120 durable (ADR 0025), reverso parcial (campo 95), SAF durable en el
  gateway (journal con fsync). Lean: 14 teoremas sin `sorryAx`; `LeanModelProperties` Java == Lean. E2E 14/14.
- Repo git en `D:` (git ya estaba instalado en `D:\Program Files\Git`); trabajo en la rama `worktree-feat-pin-m2-m3-m5`.
- Compose (`deploy/compose/`): switch completo + OTel Collector, Tempo, Prometheus (alertas), Loki/Promtail y Grafana
  aprovisionado. Redes por zona (`cde`/`app`/`pin` internas), contenedores endurecidos, secretos aleatorios locales.
  `scripts/demo.sh`: 3 retiros aprobados con PIN verificado; métricas, logs (sin PAN) y trazas visibles en Grafana.
- CI: `.github/workflows/ci.yml` + `scripts/ci.sh` (gitleaks, Lean, verify con modelo obligatorio, Semgrep con reglas
  propias de invariantes, Trivy config + imágenes). La parte de seguridad corre limpia en local.
- **Defecto grave atrapado por el entorno real** (los E2E no lo podían ver, corren sobre el JDK completo): la JRE de
  jlink no incluía `jdk.charsets` y jPOS (`ISOUtil`) pide `IBM1047` en su inicializador estático ⇒ el gateway en
  contenedor no podía desempaquetar **ningún** mensaje. Agravante: `executor.submit` guardaba el `Error` en un `Future`
  que nadie leía y la conexión se cerraba sin log. Arreglos: `jdk.charsets` en jlink, chequeo de la JRE en el build de
  la imagen (falla si falta), `IsoTcpServer` loguea todo `RuntimeException`/`Error` (test nuevo vía `FrameHandler`).
- Otros defectos de entorno: el volumen del SAF quedaba de root (directorio `/var/lib/mini-switch` con dueño nonroot en
  la imagen); `kafka-native` sin directorio de datos; collector 0.116.0 roto en este Docker. Trazas de `/actuator`
  tapaban las de negocio en Tempo: `ObservationPredicate` que las descarta (test).
- Falsos positivos de escáneres documentados en el código (`gitleaks:allow`, `nosemgrep` con motivo).
- **M3 (QR) implementado.** Spec `docs/specs/M3-qr.md`, ADR 0026 (sin confirmación no se libera ni se acredita).
  Lean: `Switch/Qr.lean` (teorema 4: `token_consumed_at_most_once`, `exactly_one_final`, `every_session_closes`) y
  `Switch.credit` (crédito 0220 idempotente; ledger balanceado y disponible no negativo siguen probados). 19 teoremas,
  ninguno con `sorryAx`. qr-service: token HMAC-SHA256 atado a sesión/wallet/importe, QR EMVCo con CRC, CAS en Postgres,
  trigger de estados finales, outbox con relay. Emisor: `credit` + rpc `Credit` + V6.
- Tests M3: `QrServiceTest` 16, `QrLeanModelProperties` (500 secuencias Java == Lean, los 10 estados), `EmvQrTokenTest`,
  `QrServiceIT` 5 (Postgres con rol de mínimo privilegio), `DepositCreditTest` 6, `JdbcIssuerStoreIT` c12 (8 créditos
  concurrentes ⇒ uno), `LeanModelProperties` con créditos, `QrEndToEndIT` 3 (emisor real). Cobertura qr-service 91 %.
- Defectos atrapados por los tests: un QR vencido quedaba en CREATED (la guarda rechazaba la transición por un argumento
  mal pasado); una regla `ON DELETE DO INSTEAD NOTHING` hacía que un `DELETE` "funcionara" en silencio (reemplazada por
  trigger); `QrProperties` sin defaults rompía el arranque sin `application.yml`.
- Demo en Compose: STAN inicial por corrida (repetir STAN en el día con otro contenido es 94, correcto); wallet enrolada
  con tarjeta virtual sin PIN; QR autorizado, dispensado y 409 al reusarlo.
- **M5 (clearing y conciliación) implementado.** Spec `docs/specs/M5-clearing.md`. Lean: `Switch.capture` con holds
  capturados que siguen contando para el límite diario; `capture_idempotent`, `capture_never_changes_clients`,
  `reverse_without_hold_no_money` (22 teoremas, ninguno con `sorryAx`). Emisor: `captureHold`/`ClearingService`, rpc
  `Capture` con exclusiones, V7 (enlace hold → journal CAPTURE, purga con mínimo de 300 días por `SECURITY DEFINER`).
  `libs/ledger-core`: el ledger sale del servicio para que la conciliación verifique con el mismo formato canónico.
  clearing-recon: event store (Kafka), journals de terminal inmutables, cadena recalculada desde el génesis + anclas,
  archivo determinista con trailer anclado, reglas R1–R10, cierre de QR, métricas y alertas.
- Tests M5: `CaptureTest` 8, `LeanModelProperties` con capturas (Java == Lean, los 4 efectos), `JdbcIssuerStoreIT`
  c13, `ReconcilerTest` 11, `DailyClearingTest` 6, `ClearingFileTest` 2, `ClearingReconIT` 3, `ClearingEndToEndIT` 1
  (día completo con todo real). Cobertura clearing-recon 85 % líneas / 82 % ramas.
- Defectos atrapados: (1) **modelo Lean**: un hold liberado por reverso total (importe 0) se "capturaba"; Java ya decía
  25. (2) Lean no contaba lo capturado para el límite diario (Java sí): se agregó `settled`. (3) **Riesgo de plata en el
  diseño de la corrida**: capturar una extracción QR sin confirmar o con reverso pendiente haría que el reverso no
  devuelva nada; se resolvió con el orden de la corrida y exclusiones. (4) La verificación incremental desde la última
  ancla dejaba pasar un asiento viejo alterado sin tocar los hashes: ahora se recalcula toda la cadena
  (`ClearingReconIT`). (5) Volumen de clearing de root en la imagen (mismo caso que el SAF).

---

## 2026-11-26 — Sesión 5: verde final antes del merge

**Pedido humano:** confirmar `./mvnw verify -Dlean.model.required=true` completo y arreglar lo que falle antes de
mergear la rama. Se autorizó bajar y subir contenedores libremente (ARTEX queda detenido).

- **E2E e IT que fallaban por el entorno:** Postgres de Testcontainers no llegaba a "ready" en 60 s (`initdb` trabado).
  Causa raíz: Docker se movió a `D:`, que es un HDD, e `initdb` sincroniza cada archivo; con el Compose arriba empeoraba.
  Bajar el Compose no alcanzó (falló otra clase E2E). Arreglo: datos de Postgres en tmpfs y arranque de hasta 3 min
  en los 11 contenedores Postgres y los 2 Kafka de los tests. Ningún test reinicia Postgres esperando durabilidad.
- **Bug real del SAF atrapado por un test intermitente** (`KafkaReversalSinkTest.conElBufferLlenoRechazaYLoCuenta`):
  el reverso que el publicador sacaba del buffer para mandarlo a Kafka dejaba de ocupar lugar. Se aceptaba otro en su
  hueco y, si Kafka rechazaba el envío en vuelo, `offerFirst` fallaba sobre el buffer lleno (valor ignorado) y **el
  reverso se perdía** (sin journal, para siempre; con journal, hasta el próximo reinicio). Arreglo: semáforo de capacidad
  que se libera recién cuando Kafka acepta; el deque no tiene límite propio, así que volver al frente no puede fallar.
  `switch.gateway.saf.pending` ahora cuenta también el reverso en vuelo. Test de regresión determinista
  `elReversoEnVueloOcupaLugarYNoSePierdeSiKafkaLoRechaza` (fallaba antes del arreglo).
- Lean reinstalado en `D:\elan` (v4.36.0). `lake clean && lake build`: 22 teoremas, ninguno con `sorryAx` (solo
  `propext`, `Quot.sound`, `Classical.choice`). Aviso de deprecación `String.mk` en `Main.lean` (no afecta pruebas).
- Resultado: `./mvnw verify -Dlean.model.required=true` BUILD SUCCESS (17 módulos, 266 tests, 0 fallas, 0 omitidos;
  `LeanModelProperties` y `QrLeanModelProperties` corridos; E2E 18/18). Cobertura agregada 93,1 % líneas / 83,5 % ramas.
- Lección: un test "flaky" de concurrencia se investiga antes de reintentarlo; acá era una pérdida de reversos.
- **Revisión de la rama antes del merge** (motor del emisor, locks JDBC, migraciones, STIP, PIN/HSM, SAF; barridos de
  invariantes: sin `double` en dinero, sin UPDATE/DELETE del ledger, PAN revelado solo en el CDE). Dos defectos más:
  (1) **Retención de idempotencia invertida**: V7 exigía >= 300 días sin tope y el default era 400; como la clave usa
  MMDD, una fila de hace 366-400 días seguía viva cuando volvía la fecha y una transacción legítima con el mismo STAN
  recibía 94. V8 acota la función a 300-360 días y el default pasa a 330 (`JdbcIssuerStoreIT` c13 prueba ambos
  límites y que se borra una fila de 340 días). (2) **El publicador del SAF moría** si el acuse en el journal fallaba
  (disco) después de que Kafka aceptó: la excepción salía del loop y ningún reverso más llegaba a Kafka. Ahora se
  loguea y sigue (sin el acuse, el reverso se reenvía al reiniciar; el emisor es idempotente). Test de regresión
  `unAcuseFallidoEnElJournalNoDetieneAlPublicador` (fallaba antes del arreglo).

---

## 2026-11-26 — Sesión 6: specs y ADRs aceptados, mTLS (ADR 0018) y acumulado de STIP compartido (ADR 0027)

**Pedido humano:** rama nueva desde `main` (main estable, ramas mergeadas se borran); aceptar los ADRs y specs
propuestos, probar la regresión y seguir con mTLS y el contador diario de STIP. Rama `feat/mtls-stip-compartido`.

- **Aceptación**: ADR 0002–0007, 0011, 0021–0023, 0025, 0026 y specs M1, M2, ISO 8583, M3, M5 pasan a Aceptado. Se
  corrigió documentación vencida (anclas, SAF durable, teoremas 3/4/8, Trivy en CI, dos `[ABIERTO]` de M1 ya
  resueltos). Regresión verde.
- **Hallazgo**: el ADR 0018 estaba citado en el código y los documentos, pero el archivo no existía. Se redactó.
- **mTLS (ADR 0018)**: `libs/switch-tls` (PEM → SSLContext TLS 1.3, identidad SPIFFE en el SAN URI validada contra la
  CA de su tipo, allowlist gRPC denegar-por-defecto, auto-config Spring con HTTPS por SSL bundle y `RestClient` con
  certificado) y `libs/switch-tls-testing` (PKI efímera con BouncyCastle, solo tests). Dos CA: servicios y terminales.
  - Emisor: gRPC con certificado obligatorio y `IssuerAccess` por RPC; el gateway no puede llamarlo aunque tenga un
    certificado válido (arquitectura §7.6).
  - Gateway: 8583 por TLS con la CA de terminales; el campo 41 tiene que ser la terminal del certificado (antes del
    MAC, porque el campo 41 elige la TAK); si no, se descarta sin responder.
  - Vault, qr-service, recon: HTTPS de negocio; `X-Caller` reemplazado por la identidad del certificado. Management
    (8081) sigue en texto plano dentro de la red.
  - Falla cerrada: sin material el servicio no arranca; `switch.tls.enabled=false` es explícito y avisa INSEGURO.
- **Hallazgos de seguridad del relevamiento**: (1) `POST /v1/tokens` del vault no controlaba al llamador (oráculo
  PAN → token para cualquiera en la red): ahora solo gateway y provisionador. (2) **`POST /v1/detokenize` devolvía el
  PAN en claro a cualquiera que mandara un `X-Caller`, y ningún servicio lo usa**: queda cerrado (allowlist vacía),
  cada intento cuenta como `forbidden` y dispara `DetokenizationAbuse`. Alerta nueva `UnauthorizedServiceCall`.
- **Trampa evitada**: `pinVerification` reemplazaba la request factory del `RestClient` y habría perdido el mTLS del
  customizer en silencio; ahora toda factory propia sale de `SwitchTls.httpRequestFactory` (regla en `CLAUDE.md`).
- **Acumulado de STIP compartido (ADR 0027)**: base Postgres propia del router, upsert condicionado atómico entre
  instancias, falla cerrada (base caída ⇒ 91), `router_app` con mínimo privilegio, purga diaria, health del router sin
  la base. `RouterStipIT`: dos instancias, 40 reservas concurrentes de 3.000 contra 50.000 ⇒ exactamente 16.
- Tests: QrServiceIT, ClearingReconIT y los 3 E2E corren con **mTLS real** (cada actor con su certificado; el E2E
  principal con la base del router). Negativos: sin certificado, CA equivocada, vencido, sin identidad, identidad fuera
  de la allowlist, terminal operando en nombre de otra, texto plano.
- Compose: `scripts/dev-pki.sh` (cada contenedor monta solo su directorio), HTTPS entre servicios, base del router,
  demo con certificados.
- Defectos atrapados: la cobertura de `switch-tls` (72 %/52 %) no pasaba el piso del build; faltaban los caminos de
  error y el modo inseguro, que en una librería de seguridad importan (ahora 91 %/87 %). En Git Bash `openssl` no
  puede abrir `<(...)` ni recibir `/CN=` sin `MSYS_NO_PATHCONV`. Spring liga `SWITCH_TLS_TERMINAL_CA` a
  `terminal.ca`, no a `terminal-ca`: fallback explícito con test.
- **Incidente**: al borrar el worktree mergeado se borró también `deploy/compose/.env` (ignorado por git, vivía ahí),
  con las claves de las bases y del vault del Compose. Eran solo de desarrollo; se regeneraron y hubo que recrear los
  volúmenes de datos de demo. Lección: antes de `git worktree remove`, revisar los archivos ignorados.
- Resultado: `./mvnw verify -Dlean.model.required=true` BUILD SUCCESS, 317 tests, 0 fallas, E2E 18/18; Lean 22
  teoremas sin `sorryAx`; cobertura agregada 92,9 % líneas / 83,2 % ramas.
- **Prueba en contenedores** (17 contenedores healthy, los 6 servicios con mTLS): retiros a 220–350 ms, QR (409 al
  reusar, 403 al operar en nombre de otra terminal), clearing con cadena valida; una terminal con el certificado de
  ATM00002 declarando ATM00001 queda sin respuesta y Prometheus muestra `outcome="identity_mismatch"`.
- Defectos atrapados por el entorno real: (1) el **entrenamiento de AppCDS** del Dockerfile arranca la app y, con TLS
  fallando cerrado, la imagen no se construia: `-Dswitch.tls.enabled=false` solo en ese RUN. (2) El `curl` de Windows
  (Schannel) no acepta certificados de cliente PEM: el demo usa curl en un contenedor dentro de la red del Compose.
- **Hallazgo de arranque en frio**: el primer retiro despues de un `up` desde cero tardo 20 s en el emisor (JVM fria,
  primeros handshakes, disco HDD); el router corto a los 8 s, el gateway respondio 91 y su 0420 libero el hold
  (`RELEASED`): degrado seguro, sin perdida. Mitigacion pendiente (M4): warm-up antes de marcar ready.
- Pendiente: TLS en Kafka (con ACL por topic) y Postgres; recarga de certificados sin reinicio; OAuth/FAPI de la wallet.

---

## 2026-11-27 — Sesión 7: TLS en Kafka y Postgres, pipeline de verificación y Spring Boot 4

**Pedido humano:** cerrar el pendiente de la sesión 6 (TLS de datos), poder lanzar todos los chequeos con un solo
comando (incluidos Sonar y Faraday) y migrar a Spring Boot 4. Antes del merge: "que todo de ok", con tests de
regresión y lo formal comprobado en Lean. Rama `feat/tls-datos-y-pipeline`.

- **TLS de datos (ADR 0018, segunda etapa)**: Kafka KRaft con TLS 1.3 en todos los listeners (también el
  controller), certificado de cliente obligatorio, principal = CN del certificado y ACL denegar-por-defecto por
  servicio (`kafka/init.sh`, con la identidad `kafka-admin`). Postgres con `hostnossl reject`, TLS 1.3 mínimo y
  clientes con `sslmode=verify-full`. `KafkaTlsDefaults` pone a cada servicio en SSL con su bundle sin configurar
  nada; lo explícito gana.
- `TlsContainers` (switch-tls-testing) levanta Kafka y Postgres con **los mismos archivos que el Compose**: los E2E y
  `TlsDatosIT` corren contra las ACL reales (si el código usa un topic o grupo sin ACL, el E2E falla). `TlsDatosIT`
  prueba los negativos: el emisor no puede inyectar en `auth.requests`, el gateway no lee `ledger.events`, una
  terminal (otra CA) y un cliente en texto plano no entran, Postgres rechaza sin TLS, con otra CA y con otro nombre.
- **Pipeline de verificación (ADR 0028)**: `scripts/pipeline.sh` con diez etapas (secretos, lean, tests, sast,
  sonar, dependencias, config, imagenes, dast, faraday); corre todas y falla si alguna falla. Quality gate propio
  sobre todo el código. ZAP baseline contra la API HTTPS de qr-service; `SecurityHeadersFilter` agrega las cabeceras
  OWASP. Faraday consolida los reportes por corrida.
- **Spring Boot 4.1.3 (ADR 0029)**: Framework 7, Tomcat 11, Jackson 3 (`tools.jackson`, excepciones unchecked),
  Testcontainers 2, starters modulares, propiedades OTLP renombradas. Se verificó que **ninguna clave de los
  `application.yml` quedara sin ligar** (contra los metadatos de los jars de 4.1.3) y que ninguna huella ni hash
  dependa de la serialización de Jackson (fingerprint, cadena del ledger y archivo de clearing son canónicos propios).
- Sonar: requireNonNull en consultas escalares (nulabilidad JSpecify), records con arrays pasados a clases (S6218),
  `QrLeanModelProperties` con anclas fijas a cada estado (con una semilla mala no llegaba a DISPENSED y el chequeo de
  cobertura Java vs Lean fallaba).
- **Revisión antes del merge**: el único cambio de lógica de dominio (rama de reversos de `AuthorizationEngine`) es
  equivalente al anterior y queda cubierto camino por camino (R1–R9) y por `LeanModelProperties`. No se tocó la
  semántica del núcleo, así que el modelo Lean no cambia. Se agregó `KafkaTlsDefaultsTest` (solo estaba probado
  indirectamente por los E2E) y `Cross-Origin-Resource-Policy: same-origin` (ZAP 90004, ahora FAIL en el gate);
  ZAP 10049 queda IGNORE con justificación (es el `no-store` buscado).
- **Incidente**: Docker se cayó durante el `compose up` del pipeline y dejó los volúmenes del emisor y de Kafka con
  archivos de 0 bytes (initdb "directory exists but is not empty", Kafka "No FeatureLevelRecord"). La etapa dast
  hace `down -v`: volvió a arrancar limpia. Con eso quedó probado también el healthcheck de Postgres por TCP en un
  arranque desde cero.
- Resultado (`scripts/pipeline.sh` completo, corrida 20261127-183737, 55 min): **PIPELINE OK**, las diez etapas.
  gitleaks 0; Lean 40 teoremas sin `sorryAx`; `verify -Dlean.model.required=true` 326 tests, 0 fallas (E2E con TLS y
  ACL reales); cobertura agregada 94 % instrucciones / 83 % ramas; semgrep 0; Sonar gate OK (0 bugs, 0
  vulnerabilidades, 0 hotspots, 0 code smells, cobertura 89,7 %, duplicación 0,2 %); Trivy 0 HIGH/CRITICAL en
  dependencias, JAR, config y las 6 imágenes; Compose desde cero + demo (retiros por mTLS, QR, clearing) y ZAP 67
  PASS, 0 FAIL, 0 WARN; Faraday con los 11 reportes.
- Pendiente: el humano acepta o corrige ADR 0018 (etapa 2) y ADR 0028 (siguen "Propuesto"); recarga de certificados
  sin reinicio; warm-up antes de marcar ready (M4).

---

## 2026-11-28 — Sesión 8: dos factores en los datos, revocación, terminal comprometida y pipeline ampliado

**Pedido humano:** mergear `feat/tls-datos-y-pipeline` (hecho, 3c9eeb6) y en una rama nueva: Kafka seguro por
certificado y con su propia autenticación, Postgres con certificado, una terminal comprometida completamente aislada y
revocada (y cómo se detecta: el humano eligió cuarentena automática + revocación humana), Sonar optimizado y apagado al
terminar, ZAP activo con las APIs internas y OpenAPI, fuzzing del 8583 y lo que haga falta para gRPC. ADR 0018 y 0028
aceptados con estas ampliaciones; ADR 0030 y spec `terminal-comprometida.md` nuevos. Rama `feat/aislamiento-y-pipeline-dast`.

- **Formal (teorema 9)**: `formal/Switch/Terminal.lean`. ACTIVE/QUARANTINED/REVOKED, sistema combinado con las
  operaciones de dinero del emisor: 9a REVOKED absorbente, 9b una terminal revocada no mueve dinero nunca más (para
  cualquier secuencia intercalada), 9c en cuarentena no mueve dinero hasta el release, 9d solo `release` reactiva y solo
  desde cuarentena. `TerminalStatus` (Java) atado al modelo con `TerminalLeanModelProperties` (comando `TERM`).
- **Kafka**: listener SASL_SSL con certificado obligatorio + SCRAM-SHA-512 y un principal builder propio
  (`libs/kafka-spiffe-principal`, en la imagen `mini-switch/kafka`) que toma el SAN SPIFFE y exige que el usuario SCRAM
  sea el mismo servicio; si no, ANONYMOUS. Listeners solo TLS reservados al broker.
  **Hallazgo:** en un listener SASL_SSL Kafka ignora `ssl.client.auth` global (KIP-684): sin el prefijo del listener el
  broker no pedía certificado y el servicio quedaba solo con contraseña. Lo atrapó el principal builder (falló cerrado).
- **Postgres**: `scram-sha-256 clientcert=verify-full`. `map=` no se puede combinar con scram (Postgres no arranca), así
  que cada servicio tiene un **certificado de base por rol** (CN == rol, SAN = su SPIFFE ID): el de la app no sirve
  para entrar como owner. `PemSslSocketFactory` (JDBC con los PEM del servicio) y CRL en las bases.
- **Revocación**: `RevocationList` (CRL firmado por las CA del switch, falla cerrada al arrancar, recarga sin reiniciar,
  una recarga rota no borra revocaciones, vencido se sigue aplicando y alerta) en trust managers, `IdentityVerifier`
  (chequeo por request/frame/RPC) y Tomcat (`certificateRevocationListFile` + recarga de contextos).
  `scripts/revoke-terminal.sh` (humano, con la clave de la CA).
- **Terminal comprometida (ADR 0030)**: detector por reglas (D1 certificado clonado, D2 suplantación, D3 MAC, D4 94,
  D5 cash-out en el gateway; D6 diferencias de dinero en la conciliación), cuarentena local en el acto + topic
  compactado `terminal.status` (`libs/terminal-status`), el gateway no acepta terminales hasta leerlo entero, corta las
  conexiones abiertas, qr-service responde 403, operaciones libera por la API interna de la conciliación.
- **Pipeline**: etapa `fuzz` (Jazzer), ZAP activo de 7 combinaciones API/identidad con OpenAPI (springdoc solo en el
  puerto de management) y certificado de cliente en PKCS#12, Trivy sobre la imagen de Kafka, Sonar con heaps fijos (2 GB
  de tope) y Sonar/Faraday apagados al terminar.
- **Hallazgos del fuzzing y de las propiedades** (con su test de regresión):
  (1) el MAC en hex **minúsculas** verificaba igual (jPOS acepta ambas): maleabilidad; ahora solo la codificación
  canónica (`IsoMessagesTest`, corpus de `Iso8583FuzzTest`). (2) un STAN vacío pasaba `fromProto` y explotaba dentro
  del motor (INTERNAL con stack trace); ahora INVALID_ARGUMENT en la frontera (`IssuerGrpcRobustezProperties`).
- **Defectos de los tests atrapados**: `TestPki` reescribía el archivo de un certificado al re-emitirlo y un test
  "revocado" usaba en realidad uno nuevo; ahora un archivo por emisión. `@DynamicPropertySource` llega después de los
  `EnvironmentPostProcessor`: el JAAS de Kafka va con placeholders y la falla cerrada en un bean.
- **Pipeline rápido** (pedido humano: "no puede ser que tarde medio día"; Docker queda en el disco mecánico y el
  pipeline va a ir a una máquina más chica): etapas en paralelo salvo dependencias reales (carril Maven
  compilar→tests→sonar→fuzz, carril entorno compilar→imagenes→dast), presupuesto de RAM por etapa y paralelismo de
  ZAP/Trivy/builds acotado por la RAM, imágenes que empaquetan el JAR (sin Maven en Docker), JAR reproducibles
  (`project.build.outputTimestamp`) para reusar el caché, Kafka sin compilar, Sonar precalentado, ZAP con heap fijo y la
  OpenAPI bajada una vez. La máquina no se suspende mientras corre (se durmió a mitad de una corrida y la congeló 8 h).
  Serie medida ~2,5 h → **41-65 min** según cuánto caché sirve.
- **Broker Kafka 4.3.0 endurecido**: la imagen oficial 3.9.1 tenía más de 100 CVE HIGH/CRITICAL con parche; ahora `apk
  upgrade`, JAR corregidos (Jackson, lz4, snappy) y sin Jetty/jline (de Connect y del metadata shell): 0.
- **Más hallazgos de las propiedades del gRPC** (con test de regresión): (3) `amount_minor = Long.MAX_VALUE` desbordaba
  `used + amount` del límite diario → INTERNAL; ahora 61 sin efecto, igual que Lean (Int). (4) un RRN con U+FFFF
  llegaba al log del emisor (y rompía el reporte XML que lee Sonar); RRN y terminal ahora ASCII imprimible en el modelo
  y en el parser ISO (30 antes de tokenizar).
- **Defectos del pipeline atrapados**: E2E de QR y clearing sin `terminal.status` (qr-service 503 por diseño, ADR
  0030); el reporte agregado de JaCoCo no incluía `terminal-status` ni el principal (Sonar los veía con 0 %); healthcheck
  de 105 s para un emisor que en el HDD cargado tarda 128 s; ZAP en paralelo no podía bajar la OpenAPI de un servicio
  saturado; con cgroup v2 cada ZAP tomaba 1/4 de la RAM del host; el feed que nunca arrancó no cerraba su consumer.
- Resultado (`scripts/pipeline.sh` completo, corrida 20261128-151604, 65 min): **PIPELINE OK**, las doce etapas.
  539 tests (0 fallas), 48 teoremas sin `sorryAx`, Semgrep 0, Sonar: quality gate OK (cobertura 89,9 %, código nuevo
  88,1 %, 0 bugs, 0 vulnerabilidades, 0 hotspots, duplicación 0,1 %), Trivy 0 HIGH/CRITICAL en dependencias, JAR,
  configuración y las 7 imágenes, Jazzer sin hallazgos nuevos, demo con 3 retiros aprobados por mTLS + QR + clearing,
  ZAP baseline 67 PASS y ZAP activo en las 7 combinaciones API/identidad sin alertas de riesgo medio o alto, 19 reportes
  en Faraday.

## 2026-11-28 — Sesión 9: documentación al día y prioridades

**Pedido humano:** aceptar ADR 0027 (ya implementado), actualizar la documentación, descartar las demos grabadas y
priorizar M4 frente a M6 y frente al resto de lo pendiente. Rama `docs/adr-0027-y-diagramas`.

- ADR 0027 → Aceptado. Diagramas 01–07 reescritos contra el código (eran del 2026-11-25: mostraban QR y clearing como
  esqueletos y "texto plano, mTLS pendiente"); README raíz al día (estado, teoremas, módulos, resultados del pipeline)
  y con una sola copia embebida (la arquitectura) para que no vuelva a quedar viejo. Comentario viejo en
  `GrpcIssuerClient` (decía que faltaba el mTLS, que ya tenía). Demos grabadas fuera del plan.
- **Prioridad (propuesta del agente):** M4 antes que M6. M6 no le aporta nada a M4 (los chaos tests y la carga corren
  sobre el Compose con Toxiproxy, y el emulador tampoco es AWS real), pero M4 sí puede cambiarle cosas a M6: la carga a
  500 TPS puede obligar a particionar la cadena de hash (ADR 0004) y el caos puede cambiar timeouts, reintentos o el
  warm-up. Desplegar y pentestear antes obligaría a rehacer ambos; el pentest es "final" por definición.
  Orden: (1) preparación de M4 (traceparent en el outbox, alerta de reversos con huella distinta, warm-up);
  (2) M4 con el límite de conexiones por terminal; (3) OAuth 2.1/FAPI y rate limiting de la wallet, antes del
  pentest porque es la superficie más expuesta; (4) M6 (Terraform del humano, KMS, CA privada, S3 con object lock,
  pentest, write-up); (5) reverso parcial de una extracción QR; (6) Renovate/Dependabot cuando haya remoto.
- **Orden acordado con el humano:** el mismo, salvo que el reverso parcial de una extracción QR va **antes** de M6
  (4 y 5 intercambiados). Renovate/Dependabot queda último.

## 2026-11-28 — Sesión 10: preparación de M4

**Pedido humano:** prioridad 1 del orden acordado (sesión 9). Rama `feat/preparacion-m4`. Spec `preparacion-m4.md`.

- **Traza del outbox**: el contexto W3C (lista cerrada: traceparent, tracestate, rrn del baggage) se guarda con el
  evento (V9) y el relay publica en un span productor hijo. **Hallazgo** (lo atrapó el E2E nuevo): la observación de
  `KafkaTemplate` no toma como padre un span que no sea una Observation y abría una traza nueva; el relay envía con el
  Producer directo y pone el `traceparent` él mismo.
- **Reversos sin efecto con causa** (`fingerprint_mismatch`, `original_declined`, `hold_not_active`,
  `invalid_replacement`) y alerta `ReversalFingerprintMismatch`. El efecto y el modelo Lean no cambian.
- **Warm-up antes de estar listo** (`WarmUp`/`WarmUpRunner`, readiness en el HEALTHCHECK): handshakes con Postgres,
  vault, emisor y Kafka. **Hallazgo** (lo atrapó el demo del pipeline, que ya no hace calentamiento): el primer
  retiro en frío seguía dando 91 porque los consumidores de Kafka del router recién tenían particiones a los 85 s;
  gateway y router ahora no están listos hasta tener la asignación, y `__consumer_offsets` tiene 3 particiones.
- Sonar encontró que `KafkaTemplate.execute()` puede devolver null en el relay: corregido.
- Resultado (`scripts/pipeline.sh` completo, corrida 20261128-181209, 47 min): **PIPELINE OK**, las doce etapas; el
  primer retiro después de un `compose up` desde cero aprueba en 1,4 s (antes 14 s y 91).

## 2026-11-28 — Sesión 11: M4 (caos y carga)

**Pedido humano:** M4 con generador de carga propio, criterio de invariantes + reporte, caos y carga como etapas
aparte, caché de tokens del gateway, y el caos sobre el Compose ("si es lo más sencillo y ordenado a largo plazo").
Rama `feat/m4-caos-y-carga`. Spec `M4-caos-y-carga.md`; ADR 0031, 0032 y 0033 aceptados.

- **Herramientas**: `tools/invariant-checker` (I1–I6, I4 fuerte: los holds activos de una terminal son exactamente los
  de lo que recibió 00), `tools/load-generator` (terminales `CARGAnnn` por mTLS), `tools/chaos-runner` (C1–C7) y el
  overlay `deploy/compose/caos.yaml` con Toxiproxy (alias `-caos` en los certificados de desarrollo). Caché de tokens
  del gateway con el vault caído (HMAC del PAN con clave efímera, TTL 10 min).
- **Hallazgos del caos** (corregidos): la conciliación fallaba la captura apenas el emisor volvía de un reinicio (el
  canal gRPC en backoff falla al instante; la captura batch ahora usa `waitForReady`). C1 esperaba un hold forzado con
  el emisor *lento*, pero el emisor igual procesa la original y el advice se ata a ella (correcto, ADR 0025).
- **Hallazgos de la carga, en orden**: (1) 5 TPS: el router consumía `auth.requests` con 3 particiones en serie → 24
  particiones y 24 consumidores; el PIN se verifica contra el vault antes de abrir la transacción. (2) 6 TPS: todo el
  switch hacía fila en el lock de la cabeza de la cadena de hash, que se retiene hasta el commit y cada commit espera un
  `fsync` de 61 ms en el disco de Docker → **ADR 0033**: 16 cadenas v2 con raíz Merkle (formato v2, v1 congelada,
  migración V10, tres teoremas Lean nuevos). (3) 25 TPS con algunos 96 por saturación (PIN contra el vault, que audita
  cada destokenización con un commit) → la carga se mide en dos fases: regresión bajo el techo (decide) y saturación
  (solo reporta). (4) La captura del clearing era en serie y 3 900 holds pasaban los 120 s → en paralelo (16) y deadline
  de 10 min. (5) El verificador por línea de comandos abría una conexión por consulta y agotaba los puertos de Windows.
- **Bajo saturación los invariantes se cumplieron siempre**: el switch se degrada (91/96, falla cerrada) sin retener
  dinero de más ni duplicar efectos.
- Medido en esta máquina (Docker en disco mecánico): regresión 14 TPS sin errores (p50 0,66 s); saturación 22–26 TPS
  (meta del diseño 500 TPS con p99 < 300 ms: el techo lo pone el `fsync` del disco).
- Hallazgos del pipeline final (corregidos): gitleaks y semgrep no veían el git del worktree (semgrep escaneó las
  claves de desarrollo ignoradas); clases viejas de e2e-tests contra la firma anterior de `verifyChain()`; Sonar
  (consultas escalares con `requireNonNull`, `InterruptedException` en C4, `Optional` de la caché).
- Resultado: **PIPELINE OK**, las 14 etapas (las 12 de siempre + caos 7/7 + carga con 0 inesperados en la regresión e
  I1–I6), 526 tests, 54 teoremas sin `sorryAx`, Sonar quality gate OK (cobertura 89,6 %, 0 bugs).

## 2026-11-29 — Sesión 12: seguridad de la wallet (OAuth 2.1 / FAPI 2.0 + DPoP) y rate limiting

**Pedido humano:** "seguí con la seguridad de la wallet y el rate limiting" (prioridad 1 después de M4). Rama
`feat/wallet-oauth-rate-limit`. Spec `wallet-fapi-rate-limit.md`; ADR 0019 (reservado en el diseño) y ADR 0034. El
rumbo lo fijaba el diseño (§7.8: FAPI 2.0, PKCE, tokens de 5 min con DPoP, Keycloak; §3.9: rate limiting con Redis).

- **Keycloak 26.8** con imagen propia (`docker/keycloak.Dockerfile`: `kc.sh build` y `start --optimized` sobre filesystem
  de solo lectura, caché local, Guava corregido por Trivy) y el realm `mini-switch` importado en cada arranque: la
  política FAPI 2.0 + DPoP de Keycloak sobre todo cliente, PAR, PKCE S256, `private_key_jwt` (certificado del cliente
  desde `dev-pki.sh`), tokens ES256 de 5 min con `aud` qr-service, `wallet_id` (atributo que solo edita un admin) y
  scopes `qr:*`, fuerza bruta (5 intentos). Sin usuario admin.
- **qr-service como resource server** (Spring Security 7.1, solo `/v1/wallets/**`): JWKS por HTTPS interno, `iss`
  exacto, `aud`, `cnf.jkt`, proof DPoP (`dPoP` de Spring Security, que no viene activo por defecto), `jti` de un solo uso
  compartido en Valkey, `wallet_id` == `{walletId}` y scope por operación. `Bearer`: 401.
- **Rate limiting** (ADR 0034): token bucket atómico (Lua) en **Valkey** (fork BSD de Redis, que dejó de ser open source;
  decisión del agente) con TLS 1.3 + certificado + usuario ACL; por IP antes del token y por usuario después; respaldo
  local por instancia si Valkey no responde (métrica y alerta). Valkey no cuenta para readiness.
- **`tools/wallet-client`**: la wallet de prueba con el flujo completo; la usa la demo. `KeycloakRealmIT` (K1–K6) prueba
  el realm del Compose contra un Keycloak real; `WalletTokens` (switch-tls-testing) emite tokens y proofs para W1–W12 y
  los e2e sin depender de Keycloak.
- **Hallazgos**: (1) en los e2e todos los servicios comparten classpath y Spring Security se activaba en clearing-recon
  (401): se excluye su autoconfiguración fuera de qr-service. (2) El entrenamiento de AppCDS necesita `WALLET_*`
  (dominio `.invalid`). (3) ZAP, atacando sin token desde una IP, leía la alternancia 401/429 del límite por IP como SQL
  injection booleana (el cuerpo ni se lee sin token): la etapa dast sube solo ese límite (W10 lo prueba).
  (4) **Falso I2 en caos C2** ("cabeza de la cadena no coincide"): la verificación leía journals y cabezas en dos
  consultas sin foto y el emisor, todavía operando, commiteaba en el medio. La conciliación y el verificador leen ahora
  la cadena en una transacción `REPEATABLE READ` de solo lectura (bug latente también en el clearing diario; IT nuevo).
  (5) **Primer retiro con 91 después de un arranque**: la traza de Tempo mostró la demora en el router; el cgroup, 183 MB
  del router en el swap (disco mecánico) y su límite tocado miles de veces. Con `MaxRAMPercentage=75`, ZGC comprometía el
  heap entero (vivo ~100 MiB) y lo de fuera del heap (24 consumidores de Kafka, ~180 hilos con arenas de malloc) no
  entraba. Heap al 45 %, `MALLOC_ARENA_MAX=2` y el router a 640 MiB (+128 MiB, el único límite que subió): swap 0 en
  todos. (6) El pipeline no corre las etapas cronometradas (dast, caos, carga) a la vez que tests/sonar/fuzz (CPU).
  (7) Semgrep/Trivy: la imagen de Keycloak con `USER 1000` explícito.
- Resultado: **PIPELINE OK**, las 14 etapas en 90 min: 644 tests sin fallas, 54 teoremas sin `sorryAx`, Sonar quality
  gate OK (cobertura 89,7 %, 0 bugs, 0 code smells), ZAP sin alertas de riesgo medio o alto (incluida la wallet), caos
  7/7, carga con 0 inesperados (14,0 TPS regresión, 27,8 TPS saturación) e I1–I6.

## 2026-11-29 — Sesión 13: reverso parcial de una extracción QR

**Pedido humano:** "también el reverso parcial de una extracción QR" (prioridad 2 después de M4, antes de M6). Rama
`feat/qr-reverso-parcial`. Spec `qr-reverso-parcial.md` (P1–P11).

- El emisor ya sabía hacer el reverso parcial (M2, regla 3b, teorema 3b); faltaba que qr-service lo originara. La
  terminal informa `dispensedMinor` en `/dispense` (o la conciliación, desde el journal de la terminal): con
  `0 < d < x` la sesión cierra DISPENSED con `dispensed_minor = d` y el mismo comando `REVERSE` del outbox, en la misma
  transacción, lleva el campo 95. Mismo STAN y misma huella que la original: un reintento no libera dos veces.
- **[DECISIÓN DEL AGENTE]** Evento nuevo (`PARTIALLY_DISPENSED`, `partialDispensed` en Lean) y **ningún estado
  nuevo**: DISPENSED ya significa "entregó efectivo y la sesión está cerrada"; el importe es un dato. Lean: un teorema
  nuevo (`partial_only_from_authorized`), y 4a–4c se siguen probando con el evento agregado.
- El hold no se captura hasta el acuse del reverso parcial (`notCapturable` ya incluía todo `REVERSE` pendiente): si se
  capturara `x`, el reverso tardío no devolvería `x − d` (8c).
- La conciliación ya no reporta `DISPENSADO_PARCIAL` para una QR (lo corrige el switch); dispensar **de más** pasa a
  `DISPENSADO_SIN_DEBITO` por el exceso (antes caía en `DISPENSADO_PARCIAL` con un importe negativo).
- Base: V3 agrega `dispensed_minor` con CHECK (solo extracción DISPENSED, `0 < d < importe`) y el trigger no deja
  cambiarlo una vez fijado.
- `ClearingEndToEndIT` con el emisor real: dos parciales (una por la terminal, otra por el journal) terminan con el
  cliente debitado solo por lo entregado y el archivo de clearing con 3.000 y 2.500.
- Resultado (pipeline completo): corrida 20261129-090258 (91 min), todas las etapas OK: 667 tests sin fallas, Sonar 89,8 % de cobertura sin hallazgos, Lean 55 teoremas (27 auditados), ZAP sin alertas de riesgo medio o alto, caos C1-C7 OK, carga 13,9 TPS y saturacion 24,2 TPS con 0 inesperados e invariantes I1-I6 OK.

## 2026-11-29 — Sesión 14: M6a, adaptadores AWS y Terraform en aws-emulator

**Pedido humano:** "hacé el a), pero ¿por qué no podés hacerlo con Terraform? Si necesitás instalarlo, siempre al
disco D". El pentest y Renovate/Dependabot quedan para después ("ni pienses en eso"). Rama `feat/m6-aws`. Spec
`M6-aws.md` (A1–A11), ADR 0035 (propuesto).

- Por qué no Terraform antes: solo por la regla de `CLAUDE.md` ("Terraform y Helm: los arma el humano"); con el OK
  del humano el agente escribe el Terraform, y después aclaró que Helm también ("tanto terraform como helm son
  tuyos"). El humano aceptó el ADR 0035 completo. Terraform 1.17.2 en `D:\terraform`
  (checksum verificado), providers en `D:\terraform\plugin-cache`.
- aws-emulator 1.0.826 (oficial de AWS, CC0) en Docker desde el RPM, con la telemetría apagada. Spike antes de la
  spec: KMS, S3 Object Lock, ACM Private CA y Secrets Manager andan.
- **KEK del vault en KMS** (contexto `purpose=token-vault-dek`, sin fallback local), migración por `kek_id`.
  **Archivo de clearing en S3** con COMPLIANCE + SSE-KMS; sin el lock clearing-recon no arranca. **Certificados de
  ACM Private CA** con las mismas identidades SPIFFE (la clave se genera en local). **`X-Forwarded-*` solo desde el
  ALB** (CIDR de confianza) para el rate limiting y el `htu` de DPoP. **Keycloak con Postgres** por TLS con certificado.
- **Terraform** (32 recursos) con secretos efímeros + write-only (no quedan en el estado). `scripts/aws.sh` / etapa
  `aws`: apply, plan sin cambios, certificados, smoke S1–S4 asumiendo el rol de cada tarea, destroy.
- Hallazgos (todos con su test):
  - El emulador **evalúa las políticas de KMS y de IAM de los roles**, contra lo que decía el diseño (§5, corregido):
    los smoke tests prueban mínimo privilegio real (sin el rol o con otro contexto, KMS niega; el rol de la
    conciliación escribe pero no lee).
  - S3 Control no llega al emulador y el provider ≥ 6.23 lee los tags por ahí: `skip_credentials_validation` +
    `skip_requesting_account_id` solo en el emulador.
  - ACM Private CA no escribe el CRL con el ACL por defecto en un bucket sin ACL: `BUCKET_OWNER_FULL_CONTROL` (igual
    en AWS).
  - pgjdbc (el de Keycloak) exige la clave del cliente en PKCS#8 DER y 0600 (o 0640 de root): un entrypoint la copia
    a tmpfs.
  - Ni Terraform con `force_destroy` borra un bucket con versiones en COMPLIANCE: `aws.sh` lo verifica.
  - Trivy pidió CMK para S3: el archivo de clearing pasa a SSE-KMS; el CRL queda en SSE-S3 (es público por diseño,
    con la excepción justificada en el código). Trivy 0.59.1 no entiende `ephemeral` y saltea `secrets.tf`.
- Primera corrida completa (20261129-164929): 12 de 15 etapas OK (697 tests, aws OK, caos 7/7). Fallaron:
  - **secretos**: falso positivo de gitleaks (el nombre del algoritmo de clave EC P-256 de la CA en Terraform), en
    `.gitleaksignore` con su huella; en la segunda corrida, lo mismo con los comentarios que citaban esa linea.
  - **sonar**: un `SecureRandom` por llamada (`AwsSmoke`), un directorio temporal en el tmp del sistema
    (`AwsEmulator`, ahora bajo `target/`) y un record con `byte[]` (`TrustedProxyFilter.Cidr`, ahora `InetAddress`).
  - **carga**: la conciliacion despues de la saturacion dio INTERNAL: un hold de la captura espero el lock de la
    cabeza de su cadena mas que el timeout de la transaccion (5 s, disco cargado) y **un hold tiraba la corrida
    entera**. `ClearingService` reintenta un hold ante una falla transitoria de la base (hasta 3 intentos; la
    transaccion se deshizo y la captura es idempotente, 8a). Test: `CaptureTest` k9.
- Resultado (pipeline completo, corrida 20261129-183050, 94 min): 14 de 15 etapas OK con el codigo final: 705 tests
  sin fallas, Lean 55 teoremas, Sonar quality gate OK (cobertura 89,0 %, 0 bugs, 0 vulnerabilidades, 0 code smells),
  Trivy y Semgrep sin hallazgos, ZAP sin alertas de riesgo medio o alto, **aws OK** (apply, plan sin cambios, S1-S4,
  destroy), caos 7/7, carga 14,0 TPS y saturacion 24,8 TPS con 0 inesperados e I1-I6. La etapa secretos fallo por
  los comentarios que citaban el falso positivo; corregido en el commit siguiente (solo docs y `.gitleaksignore`) y
  re-corrida sola: OK.

## 2026-11-30 — Sesión 15: M6b, la topología AWS completa y el switch en Kubernetes

**Pedido humano:** "mergeá y en una nueva rama seguí con el resto de la implementación". Rama
`feat/m6b-despliegue`. Spec `M6b-despliegue.md` (B1–B8), ADR 0036 (propuesto).

- Spike del emulador antes de la spec: **su RDS es SQLite detrás del protocolo de Postgres** (sin secuencias,
  triggers, `FOR UPDATE` ni advisory locks): el switch no puede correr ahí. **[DECISIÓN DEL AGENTE]** El emulador
  prueba que la topología se despliega y la configuración de seguridad de lo desplegado; el switch corre en
  Kubernetes (kind) con Helm. Es lo que ya decía el diseño (§3.16, §6).
- Terraform (≈290 recursos): VPC de tres capas sin salida a internet para las tareas (endpoints de VPC), un SG por
  componente con reglas por flujo desde una sola tabla, CMK por dominio, 6 RDS (TLS 1.3, contraseña del owner
  administrada por RDS), MSK con mTLS de la CA privada (`switch.kafka.auth=mtls`), Valkey con TLS + AUTH write-only,
  ECS (un rol de ejecución por servicio, secretos por ARN, solo lectura, no root, EFS para el SAF), Cloud Map, NLB y
  ALB. Smoke S5–S9 leyendo lo desplegado.
- **pki-sync** (`tools/pki-sync`, una imagen más): ECS inyecta secretos como variables y `switch-tls` lee archivos;
  el sidecar escribe el certificado de la tarea y mantiene el CRL. `switch-tls` no cambió.
- Helm: un template genérico y `values.yaml` como traducción del Compose (`HelmComposeDriftTest` falla si se
  desalinean); NetworkPolicy por red del Compose; Pod Security `restricted` forzado.
- Hallazgos (todos con su arreglo en el código y en el ADR 0036): el RDS del emulador no aplica
  `ssl_min_protocol_version` (acepta 1.2) ni acepta el `application_name` de pgjdbc; `master_user_secret_kms_key_id`
  cuelga 40 minutos la creación; Secrets Manager no usa una CMK propia; ACM falla con una raíz de 1 año
  (`PCA_INVALID_DURATION`, igual en AWS); el emulador devuelve SG y puertos distintos (plan nunca vacío sin
  `ignore_changes`); kind 1.37 no levanta en este entorno (1.34 sí); `kind load` falla con imágenes con atestaciones;
  `kubectl port-forward` corta TLS a medio handshake (NodePort + `extraPortMappings`); Postgres y Kafka necesitaban
  más memoria que los límites que les puse; `exec:java` pierde clases del SDK de AWS; el emulador nunca libera las
  interfaces de red de las tareas de ECS y el destroy se colgaba más de una hora (`AwsCleanup` informa lo que retienen
  y sale del estado; el resto se destruye y se verifica).
- Etapa `aws` sola: apply (291 recursos), plan sin cambios, S1–S9 OK (S7a: TLS 1.3 en las 6 bases; S7b: MSK por mTLS
  con certificado de servicio, topic, produce y consume), destroy verificado: 6 min.
- Pipeline completo (corrida 20261130-121614, 81 min): 11 de 14 etapas OK (lean 56 teoremas sin `sorryAx`, sast,
  sonar, dependencias, imagenes, fuzz, dast con ZAP sin riesgo medio o alto, **aws**, **k8s**: 15 pods, demo con 3
  retiros por mTLS, QR y clearing, NetworkPolicy por la negativa). Fallaron y se corrigieron:
  - **secretos**: el falso positivo del nombre del algoritmo de clave, ahora en el certificado del ALB (`lb.tf`):
    `gitleaks:allow` y la huella del commit en `.gitleaksignore`.
  - **config**: Trivy KSV014, Kafka y kafka-init con la raiz escribible en el chart: solo lectura con `LOG_DIR` en
    `/tmp` (el broker escribia sus logs en `/opt/kafka/logs`). La etapa k8s lo confirma.
  - **tests**: la cobertura de `switch-aws` (CrlFetcher sin tests: `CrlFetcherTest`) y, detras, la de `aws-ops`
    (21 %, el smoke solo corre en `aws.sh`): S7a contra un Postgres falso con TLS y `TopologySmokeIT` contra el
    emulador (B2, B5 y el cleanup). Ese IT mostro que el emulador solo pierde la interfaz de las tareas que **paran
    solas** (las que para StopTask la liberan): el hallazgo del ADR 0036 quedo preciso.
  - Un `KeycloakRealmIT` vencio su arranque (6 min) mientras la etapa k8s levantaba el cluster en el mismo disco; solo
    paso: contencion, no regresion.
- Resultado: re-corridas de las etapas que fallaron con el codigo final, todas OK: secretos, config y k8s (20261130-133942);
  tests (725 tests sin fallas), sonar (quality gate OK, cobertura 88,9 %, 0 bugs, 0 vulnerabilidades, 0 code smells)
  y aws (S1-S9, destroy verificado en 7 min) (20261130-142804). Caos y carga no se corrieron en esta sesion (M6b no
  toca el Compose ni los servicios).

## 2026-11-30 — Sesión 16: alcance final y auditoría antes de publicar

**Pedido humano:** "la medida está bien, solo que quede bien claro que es por el disco i/o"; el pentest lo resuelve
aparte; descartar la métrica de código agente vs. humano, Dependabot, AWS real, contracargos y demos grabadas; subir el
repo a un remoto nuevo en GitHub, antes revisando que no haya nada comprometido en ningún commit. Rama
`docs/alcance-final`.

- Alcance y carga en `README.md`, `CLAUDE.md`, el diseño y la arquitectura: el techo de 22–26 TPS queda atribuido al
  I/O del disco con la medición que lo sostiene (`fdatasync` de 61 ms en el HDD de Docker, ADR 0033).
- Auditoría del historial completo (109 commits, 536 archivos que alguna vez estuvieron en git), sin confiar en las
  excepciones previas: gitleaks sin `.gitleaksignore` y con `--ignore-gitleaks-allow` (5 hallazgos: dos nombres de
  algoritmo de clave, dos claves fijas de test obvias y el alfabeto del campo 38: falsos positivos); búsqueda propia de
  claves privadas, tokens de AWS/GitHub/Slack/OpenAI, emails, rutas personales, IPs públicas (solo rangos de
  documentación RFC 5737 y una versión de snappy), PAN con Luhn válido (solo tarjetas de prueba públicas), nombres de
  entidades del rubro y marcas de confidencialidad, y los mensajes de commit. Ningún `.env`, clave, estado de
  Terraform ni configuración local entró nunca a git. **Ningún commit compromete nada; no hubo que borrar ninguno.**
  El único dato personal expuesto es el email de autor de los commits (decisión del humano antes de publicar).
- Antes de publicar (decisión del humano): el email de autor y committer de los 111 commits pasó a la dirección
  noreply de GitHub (`git filter-branch --env-filter`; el árbol final es idéntico, solo cambian los hashes). Las
  huellas de `.gitleaksignore` y los hashes citados se actualizaron al historial nuevo. Respaldo del historial
  anterior en un bundle fuera del repo. Repo público nuevo en GitHub.
- Pedido humano: sacar a Claude como co-autor ("borra anthropic"). Se reescribieron los mensajes quitando la línea
  `Co-Authored-By` (perl en binario: un primer intento con Python en modo texto cambiaba LF por CRLF en 23 mensajes y
  se descartó; verificado byte a byte que cada mensaje es el original sin esa línea). Hashes de `.gitleaksignore` y
  del agent-log al historial nuevo; push forzado. ADR 0036 aceptado ("así como está es funcional, lo acepto tal
  cual"); lo de una cuenta de AWS real pasa a fuera de alcance.
