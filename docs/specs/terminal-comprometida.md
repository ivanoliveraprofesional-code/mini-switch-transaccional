# Terminal comprometida: detección, cuarentena y revocación

> Estado: **implementado** (2026-11-28). La política de respuesta la decidió el humano: cuarentena automática y
> reversible; la revocación del certificado la confirma un humano. Reglas y umbrales: **[DECISIÓN DEL AGENTE]**.
> ADR 0030 (detección y aislamiento) y ADR 0018 etapa 3 (revocación por CRL). Modelo formal: `formal/Switch/Terminal.lean`
> (teorema 9).

## Alcance
Una terminal (ATM) comprometida tiene que dejar de mover dinero en cuanto hay evidencia, y quedar aislada por
completo cuando un humano lo confirma. Fuera de alcance: modelos estadísticos o de ML (no hay datos reales de fraude
para entrenarlos ni validarlos), perfiles de horario por terminal (necesitan historia) y la investigación forense.

## Estados de una terminal (igual a `Switch.Terminal.step`)
| Desde | Evento | Hacia | Quién |
|---|---|---|---|
| ACTIVE | quarantine | QUARANTINED | detector (gateway o conciliación) u operaciones |
| QUARANTINED | quarantine | QUARANTINED | (se suman motivos) |
| QUARANTINED | release | ACTIVE | solo operaciones (`svc/ops`) |
| ACTIVE, QUARANTINED | revoke | REVOKED | un humano, con la clave de la CA (CRL) |

Cualquier otro par se rechaza sin cambiar el estado. **REVOKED es absorbente**: ni `release` ni nada la saca. Una
terminal revocada vuelve a operar solo con un certificado nuevo (otro serial), que es una terminal nueva para el CRL.

## Qué hace cada estado
| | Gateway (8583) | qr-service `/v1/terminals/{id}/**` | Conciliación (journal) |
|---|---|---|---|
| ACTIVE | opera | opera | acepta |
| QUARANTINED | corta las conexiones abiertas; las nuevas se cierran apenas se conoce la identidad, antes de leer un mensaje | 403 | acepta (es evidencia, no mueve dinero) |
| REVOKED | el handshake TLS falla | el handshake TLS falla | el handshake TLS falla |

Ningún mensaje de una terminal que no está ACTIVE llega al router: **sin efecto en el ledger** (teorema 9b), tampoco
sus 0420: un reverso de una terminal comprometida podría liberar el hold de billetes que sí salieron. Los reversos que
el gateway ya tenía en su SAF (los origina él, ADR 0007) siguen su curso: devuelven dinero al cliente. Lo que quede
abierto lo resuelve la conciliación del día (D6, `DEBITO_SIN_DISPENSADO`).

## Detector (reglas con puntaje, explicables)
Por terminal, ventana deslizante de **10 min**, umbral **10 puntos**. El reloj se inyecta (tests deterministas).

| Id | Señal | Dónde | Efecto |
|---|---|---|---|
| D1 | la misma identidad con dos conexiones abiertas desde **IP distintas** (certificado clonado) | gateway | cuarentena inmediata |
| D2 | `identity_mismatch`: el certificado de A manda mensajes con campo 41 = B | gateway | cuarentena inmediata de A |
| D3 | MAC inválido | gateway | +2 |
| D4 | misma clave de idempotencia con otra huella (94): repetición alterada | gateway | +4 |
| D5 | más de 15 tarjetas distintas en la ventana (cash-out) | gateway | +1 por cada tarjeta extra |
| D6 | 2 o más excepciones `DEBITO_SIN_DISPENSADO` o `DISPENSADO_SIN_DEBITO` de la terminal en el día | conciliación | cuarentena |

Una reconexión desde la **misma** IP reemplaza a la conexión anterior (caída de red, socket medio abierto) y no es D1.
Cada disparo deja los motivos (`D1`..`D6`) en el evento, en el log y en la métrica
`switch_terminal_quarantine_total{reason}`; la alerta `TerminalQuarantined` avisa a operaciones.

## Distribución y arranque
- Topic `terminal.status`, **compactado**, clave = id de terminal, valor = `{terminalId, status, reasons, at, source}`.
  Producen el gateway (D1–D5) y la conciliación (D6 y las acciones de operaciones); consumen todas las instancias del
  gateway y qr-service. ACL por servicio (ADR 0018).
- El gateway y qr-service **leen el topic entero antes de aceptar terminales** (no están listos hasta entonces): un
  reinicio no "olvida" una cuarentena.
- La instancia que detecta aplica la cuarentena localmente en el acto, sin esperar el ida y vuelta por Kafka.

## Operaciones (`svc/ops`, API interna de la conciliación)
- `POST /internal/v1/terminals/{id}/quarantine` (motivo `OPS`) y `POST /internal/v1/terminals/{id}/release`.
- `GET /internal/v1/terminals/{id}`: estado y motivos.
- Revocar: `scripts/revoke-terminal.sh <id>` (necesita la clave de la CA de terminales, que ningún contenedor monta)
  regenera el CRL firmado. Los servidores lo recargan sin reiniciar (cada 30 s) y cortan las conexiones abiertas del
  certificado revocado.

## Criterios de aceptación → tests
| Id | Criterio | Test |
|---|---|---|
| T1 | La máquina de estados Java coincide con Lean para cualquier secuencia de eventos | `TerminalLeanModelProperties` |
| T2 | REVOKED es absorbente; `release` nunca saca de REVOKED | teoremas 9a (Lean) + T1 |
| T3 | Una terminal no ACTIVE nunca produce efecto en el ledger | teorema 9b (Lean) + `IsoTcpServerCuarentenaTest` |
| T4 | D1 y D2 ponen en cuarentena en el acto; la reconexión desde la misma IP no | `TerminalRiskDetectorTest` |
| T5 | D3–D5 suman en la ventana y la ventana olvida lo viejo | `TerminalRiskDetectorTest` |
| T6 | En cuarentena: el gateway corta las conexiones abiertas y cierra las nuevas sin leer mensajes | `IsoTcpServerCuarentenaTest` |
| T7 | La cuarentena llega por Kafka a otra instancia del gateway, que corta la conexión abierta; el release la levanta | `TerminalAislamientoEndToEndIT` |
| T8 | Un reinicio del gateway respeta la cuarentena (lee el topic antes de aceptar) | `TerminalAislamientoEndToEndIT` |
| T9 | Un certificado revocado no pasa el handshake en gateway, qr-service y conciliación, y el CRL se recarga sin reiniciar cortando las conexiones abiertas | `RevocacionTlsTest`, `HttpsMtlsTest`, `IsoTcpServerCuarentenaTest` |
| T10 | D6: dos excepciones de dinero de la misma terminal en el día la ponen en cuarentena; una sola no | `TerminalMoneyRuleTest`, `ReconTerminalGuardTest`, `ClearingReconIT` |
| T11 | Solo `svc/ops` libera o pone en cuarentena a mano, siguiendo la máquina de estados (release de una revocada: 409) | `ClearingReconIT`, `ReconTerminalGuardTest` |
| T12 | qr-service: una terminal en cuarentena recibe 403 sin efecto y el token no se consume | `QrServiceIT` |
