# Spec M1 — Autorización 0200/0210 end-to-end + ledger + idempotencia

> **Estado: ACEPTADA por el humano (2026-11-26).** Las **[DECISIÓN DEL AGENTE]** quedaron aprobadas; los dos
> **[ABIERTO]** se resolvieron en M2 (reverso automático) y con el ADR 0024 (PIN).
> El proceso (diseño §6) dice que la spec la escribe el humano antes del código. En esta sesión el humano delegó
> el arranque, así que el agente la redactó a partir de los dos documentos de diseño y la usó como fuente de los
> tests de aceptación. Todo lo marcado **[DECISIÓN DEL AGENTE]** o **[ABIERTO]** necesita aprobación.

## Alcance
Retiro (`01xxxx`), compra (`00xxxx`) y consulta de saldo (`31xxxx`) por 0200/0210 desde una terminal ATM/POS hasta
el emisor, con hold en el ledger. Fuera: reversos 0420 y STIP (M2), QR (M3), clearing (M5), mTLS (ADR 0018).

## Flujo
```
terminal ─TCP/ISO8583─▶ gateway: unpack → MAC (TAK de la terminal) → parse → token-vault → PIN TPK→ZPK
        ─Kafka auth.requests (clave = token)─▶ router: BIN → emisor ─gRPC (deadline 8 s)─▶ issuer
issuer: [tx] idempotencia → chequeos → journal HOLD encadenado → hold → outbox → respuesta guardada [commit]
        ◀─ 0210 firmado con MAC ─ gateway ◀─ Kafka auth.responses ─ router
```

## Reglas del emisor (orden exacto; igual al modelo Lean)
| # | Condición | Código | Efecto |
|---|---|---|---|
| 0 | Clave `(terminal, stan, fecha_local, mti_base)` ya procesada con la misma huella | respuesta original | ninguno |
| 0' | Clave ya procesada con distinta huella | 94 | ninguno, no se registra |
| 1 | Importe ≤ 0 (salvo consulta) | 13 | se registra la respuesta |
| 2 | Token sin tarjeta o cuenta de sistema | 14 | ídem |
| 3 | Tarjeta/cuenta bloqueada o moneda distinta de la cuenta | 57 | ídem |
| 4 | Consulta de saldo | 00 + saldo | sin journal |
| 5 | Consumo del día de negocio + importe > límite diario | 61 | ídem |
| 6 | Disponible + sobregiro < importe | 51 | ídem |
| 7 | Si no | 00 + código de autorización + disponible | journal HOLD (cliente −x, SYS-HOLDS +x), hold, evento `HoldPlaced` |

- Huella: SHA-256 de MTI base, código de procesamiento, token, importe, moneda, STAN, hora y fecha local, RRN,
  terminal y comercio. **No** incluye el campo 7 ni el PIN block (cambian en los reintentos).
- Día de negocio: reloj del emisor (`America/Argentina/Buenos_Aires`), no la fecha que manda la terminal.
  **[DECISIÓN DEL AGENTE]** para que una terminal no pueda resetear el límite diario cambiando el campo 13.

## Reglas del gateway
| Condición | Respuesta |
|---|---|
| No se puede desempaquetar | se descarta, sin respuesta |
| 0800 | 0810 con 00 |
| MAC ausente, no es el último campo o inválido | 0210 con 63, **sin firmar**, sin tokenizar ni rutear |
| 0200 mal formado (PAN sin Luhn, campo obligatorio faltante) | 0210 con 30 |
| token-vault no responde | 96 |
| PIN block no traducible | 55 |
| Router no responde en 12 s | 91 + reverso 0420 automático al SAF (resuelto en M2, spec M2 y ADR 0007) |

## Concurrencia (DDIA cap. 7)
READ COMMITTED + locks explícitos, siempre en el mismo orden: fila de idempotencia → advisory lock de la cuenta →
cabeza de la cadena. **[DECISIÓN DEL AGENTE]** El diseño dice "aislamiento serializable donde hay write skew";
se usa *materialización del conflicto* con un lock por cuenta (ver ADR 0021). Postgres en modo SERIALIZABLE
abortaría con frecuencia por la cabeza de la cadena, que ya es un punto de serialización global.

## Criterios de aceptación → tests
| Id | Criterio | Test |
|---|---|---|
| A1 | Retiro aprobado: hold, disponible descontado, evento outbox, suma 0 | `AuthorizationEngineTest.a1_*` |
| A2 | 0201 repetido devuelve la misma respuesta sin segundo efecto | `a2_*` |
| A3 | Misma clave con otro importe ⇒ 94 sin efecto | `a3_*` |
| A4–A9 | 51, 61, 14, 13, 57, consulta de saldo | `a4_*` … `a9_*` |
| C1 | Ledger balanceado y cadena válida en Postgres | `JdbcIssuerStoreIT.c1_*` |
| C2 | 32 duplicados concurrentes ⇒ un solo hold | `c2_*` |
| C3 | 40 retiros concurrentes respetan exactamente límite y saldo | `c3_*` |
| C4 | `issuer_app` no puede UPDATE/DELETE/TRUNCATE el ledger | `c4_*` |
| C5 | Ni el owner puede modificar; journal desbalanceado no commitea | `c5_*` |
| C6 | Manipulación con superusuario se detecta en la cadena | `c6_*` |
| G1 | MAC inválido ⇒ 63 y nada llega al emisor | `MessageProcessorTest` |
| G2 | El PAN nunca aparece en logs ni en la respuesta | `MessageProcessorTest` (@AfterEach) |
| M1 | Java y el modelo Lean coinciden en 300 secuencias aleatorias | `LeanModelProperties` |

## [RESUELTO: propuesta A, ADR 0024] Verificación de PIN en el emisor
El formato ISO 9564-0 está atado al PAN, pero el emisor solo ve el token (ADR 0009). El emisor no puede verificar
un PIN block formato 0 sin el PAN. Opciones:
1. Verificar el PIN dentro del CDE (gateway + HSM) contra un valor de referencia del emisor, y mandar al emisor un
   indicador "PIN verificado". Simple, pero mueve lógica del emisor al adquirente.
2. ~~Traducir en el gateway a ISO 9564 formato 4 o formato 1 para la zona.~~ **Corregido (sesión 3): es un error.**
   El formato 4 también está ligado al PAN, y traducir de un formato con PAN (0, 3, 4) a formato 1 no está
   permitido. Ver [`pin-verificacion-propuestas.md`](pin-verificacion-propuestas.md).
3. Que el emisor pida al token-vault la verificación (el vault destokeniza dentro del CDE y llama al HSM).

Historia: M1 traducía el PIN (TPK→ZPK) sin verificarlo. Se eligió la propuesta A (ADR 0024): el emisor verifica por
el vault y el HSM dentro del CDE, contra el PVV, y nunca aprueba sin verificar (96).
