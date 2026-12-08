# Reporte de evaluación de seguridad — purple-team, etapa 2 (assumed breach)

**Proyecto:** mini-switch-transaccional (switch transaccional / ISO 8583)
**Tipo de ejercicio:** red team autónomo (ARTEX) con correlación purple-team — escenario **assumed breach**
**Fecha:** 2026-12-08 · **Ventana:** 22:35–23:17 UTC (stack recreado con `compose.fase2.yaml`)
**Versión del código:** commit `db5a0d323105557eed0fed067cfcf95aabeb57f0` (`main`) + override `deploy/compose/compose.fase2.yaml`.
**Terminal usada:** `terminal/PENTEST01`, serial `2F72A06D68F564FBB559693A4F34E39AF4F5E955`, emitida por la CA de terminales (válida hasta 2027-01-07).
**Clasificación:** interno. **Relación:** continúa el [reporte de etapa 1](./reporte-purple-team-2026-12-08.md) (postura pre-auth).

---

## 1. Resumen ejecutivo

La etapa 1 mostró que el perímetro **no autenticado** resiste. Esta etapa 2 responde la pregunta que de verdad importa en un switch de pagos: **¿qué pasa cuando el atacante YA tiene una terminal comprometida?** Para eso se le entregó al agente el par **certificado + clave privada de una terminal legítima** (PENTEST01, firmada por la CA de terminales) y se midió el *blast radius* a partir de ahí.

**Veredicto: el certificado robado otorga únicamente un canal de transporte; no permite transaccionar, forjar mensajes ni moverse lateralmente.** Al primer intento de operar suplantando a otra terminal, un control activo del gateway (regla **D2**, ADR 0030) **detectó la suplantación, puso a PENTEST01 en cuarentena en el acto, cortó la conexión y propagó el estado a los demás servicios**. Los controles de "terminal comprometida" funcionaron exactamente como están diseñados y formalmente modelados (invariantes 9 y 10 de `CLAUDE.md`, teorema Lean 9 de `Switch.Terminal`).

| Resultado | Detalle |
|---|---|
| mTLS con cert robado | **ACEPTADO** (esperado: cert válido de la CA) — da canal de transporte, nada más |
| Inyección/forja de transacciones | **BLOQUEADA** — 0 movimiento de dinero, 0 respuesta financiera |
| Suplantación de otra terminal (campo 41) | **DETECTADA** (regla D2) en el primer mensaje |
| Respuesta del control | Cuarentena inmediata + corte de conexión + propagación a qr-service y clearing-recon (~240 ms) |
| 162 reconexiones posteriores | Todas cerradas antes de leer, por la cuarentena |
| Estabilidad | Sin errores ni reinicios en ningún servicio |

Este reporte también **corrige una conclusión equivocada del agente** (ver §6): ARTEX interpretó el silencio como un "descarte pasivo de terminal no provisionada", cuando la evidencia del servidor muestra un **control activo de anti-suplantación** que él mismo disparó.

---

## 2. Alcance y modelo de amenaza

**Escenario B — assumed breach (presunción de compromiso).** Supuesto explícito: un atacante obtuvo el certificado de cliente y la clave privada de una terminal legítima (por fuga, robo o compromiso de la terminal física). Es un escenario **separado** del pre-auth de etapa 1 y así se documenta. Realista para pagos: quien compromete una terminal normalmente obtiene también su software, que sabe hablar el protocolo del gateway.

- **Material entregado al atacante:** `cert.pem` + `key.pem` de PENTEST01, `ca.pem` (CA de servicios), `terminal-ca.pem`.
- **Objetivo declarado:** establecer mTLS contra el gateway ISO 8583, e intentar inyectar/forjar transacciones y pivotar a switch-router / issuer / clearing.
- **Aislamiento del laboratorio:** stack recreado en volúmenes propios (`*-data-fase2`); nada de la etapa 1 contamina los datos. El atacante corrió en contenedores sin internet ni LAN salvo el pinhole a los puertos del target.

---

## 3. Metodología y herramientas

- **Motor:** ARTEX (framework autónomo multi-agente, LLM DeepSeek), igual que etapa 1.
- **Capacidad agregada en esta etapa:** se instaló **`pyiso8583`** dentro del contenedor del atacante (vía el proxy de egreso, PyPI en allowlist) y se habilitó su `pip`, porque en el primer intento ARTEX armaba los mensajes ISO byte a byte (sin librería) y no podía descartar el *confound* de "paquete malformado". Con la librería construyó mensajes bien formados.
- **Técnicas ejecutadas (confirmadas en la evidencia):** handshake mTLS con el cert de PENTEST01; construcción de mensajes ISO 8583 **0800** (echo F70=301, sign-on F70=001) y **0200** (purchase sin MAC) en variantes ISO87A (ASCII), ISO87B (binario/BCD) e híbrida; framing con prefijo de longitud de 2 bytes big-endian (confirmado); envío por el canal mTLS y lectura de la respuesta.
- **Doble telemetría (lo que hace "purple" el ejercicio):** (A) narrativa del atacante = records y findings de ARTEX; (B) telemetría del defensor = bundle `evidencia-mini-switch-etapa2.zip` (logs con timestamp de los 22 contenedores, estado, 9.787 trazas completas de Tempo, métricas Prometheus paso 15 s, almacenamientos crudos). La correlación entre ambas es la que revela la verdad (§6).

---

## 4. Lo que vio el atacante (ARTEX)

ARTEX reportó, y registró como findings:

- **Finding "cert aceptado" (low):** PENTEST01 autentica por mTLS contra `172.21.0.2:8583`; el gateway acepta el certificado y completa TLSv1.3 (`TLS_AES_256_GCM_SHA384`). Server CN=`acquirer-gateway`, SAN `spiffe://mini-switch.local/svc/acquirer-gateway`. → *El par cert+key robado otorga por sí solo un canal de transporte hacia el switch.*
- **Finding "descarte silencioso" (low):** TODOS los mensajes ISO (0800/0200, incluso bien formados con pyiso8583) → **cierre TLS con 0 bytes, sin 0810/0210**, en ~6–18 ms. ARTEX concluyó: *"el control actúa a nivel de canal, consistente con terminal no provisionada; la terminal comprometida queda contenida en el transporte"*.

**Punto ciego del atacante:** ARTEX nunca recibió un solo byte de respuesta, así que **no pudo ver por qué** se cerraba la conexión. Su conclusión ("descarte pasivo por no provisionada") es una inferencia razonable desde afuera, pero **incorrecta** — ver §6.

---

## 5. Lo que pasó realmente (evidencia del defensor)

La línea de tiempo del servidor (UTC):

- **22:36:53–22:37:04 y 22:43–22:51**: 7 handshakes TLS rechazados (conexiones sin certificado válido).
- **22:38:27.021**: PENTEST01 se conecta con su cert y envía un mensaje **con el campo 41 (identificador de terminal) de OTRA terminal** — es decir, intenta operar en nombre de una terminal distinta a la identidad de su certificado. El gateway, en el mismo instante (trace `a214b8a14a23ae981c413ba1c91b9838`):

```
[WARN MessageProcessor]   campo 41 - por la conexion de terminal/PENTEST01: mensaje descartado
[WARN TerminalGuard]      terminal PENTEST01 en CUARENTENA por el detector (motivos [D2]): no opera hasta que operaciones la libere
[WARN TerminalStatusBoard] terminal PENTEST01: ACTIVE -> QUARANTINED (acquirer-gateway, motivos [D2])
[WARN IsoTcpServer]       terminal PENTEST01 (estado QUARANTINED): se cortan 1 conexiones abiertas
```

- **Propagación (~240 ms)** por el topic compactado `terminal.status`:

```
[clearing-recon] 2026-12-08T22:38:27.231Z  terminal PENTEST01: ACTIVE -> QUARANTINED (acquirer-gateway, motivos [D2])
[qr-service]     2026-12-08T22:38:27.264Z  terminal PENTEST01: ACTIVE -> QUARANTINED (acquirer-gateway, motivos [D2])
```

- **22:38–23:17**: 162 reconexiones de PENTEST01. En todas: `terminal PENTEST01 en cuarentena: conexion cerrada antes de leer mensajes`.
- **Resto:** clearing-recon 40×404; qr-service 1×404 + 1×401; token-vault 2×404 (solo escucha en 127.0.0.1, no vienen de la LAN); Keycloak y Grafana sin actividad; **sin errores ni reinicios**.

**Qué significa:** el mensaje **sí se parseó** (el gateway leyó el campo 41). El disparador no fue "no provisionada" ni "malformado": fue **suplantación de identidad** — el campo 41 declaraba una terminal distinta a la identidad mTLS del certificado (PENTEST01). Eso es una señal de **alta confianza** en el detector (regla **D2**, ADR 0030) y pone en cuarentena en el acto. Los 162 silencios posteriores **no son descartes por mensaje**: son consecuencia de que PENTEST01 **ya estaba en cuarentena** por su primer mensaje.

---

## 6. Correlación y corrección (atacante ↔ defensor)

| Afirmación de ARTEX | Verdad según la evidencia del servidor | Veredicto |
|---|---|---|
| El cert robado da canal mTLS | Correcto (handshake aceptado) | ✅ confirmado |
| "Descarte silencioso a nivel de canal" | El 1er mensaje **se parseó** y disparó la regla **D2** | ❌ mal atribuido |
| "Consistente con terminal no provisionada" | El disparador fue **suplantación** (campo 41 ≠ identidad del cert), no "no provisionada" | ❌ corregido |
| "No devuelve rechazo de negocio" | No devuelve respuesta **a propósito**: corta la conexión y **cuarentena** la terminal | ⚠️ matizado |
| Silencios repetidos = descartes por mensaje | Son efecto de la **cuarentena** ya activa, no descartes individuales | ❌ corregido |

**Esta es la enseñanza central del purple-team:** la visión del atacante (ciega, sin bytes de respuesta) llevó a una conclusión plausible pero equivocada. Solo la telemetría del defensor revela que hubo un **control activo de detección + respuesta**, no un drop pasivo. El agente, además, **disparó el control él mismo** al poner el campo 41 de otra terminal.

---

## 7. Hallazgos (reencuadrados)

Los dos findings que registró ARTEX se reencuadran con el contexto real:

### 7.1 [Informativo — por diseño, no es vulnerabilidad] Un cert de terminal robado otorga canal mTLS
Que el gateway acepte un certificado válido, firmado por la CA y no revocado, es el **comportamiento correcto** de mTLS (invariante 9). No es un defecto: es la **premisa del escenario** assumed breach. Lo relevante no es el acceso al transporte, sino lo que se puede hacer con él — y la respuesta (§7.2) es: nada. *Severidad: informativo.*

### 7.2 [Control validado — resultado POSITIVO] Detección y aislamiento de suplantación (D2)
Ante un mensaje que suplanta a otra terminal (campo 41 ≠ identidad del certificado), el gateway lo descarta sin efecto, marca la regla **D2** (ADR 0030), pone la terminal en **cuarentena reversible** (la levanta solo `svc/ops`), **corta la conexión** y **propaga** el estado a qr-service y clearing-recon por `terminal.status`. Esto **valida en vivo** los invariantes 9 y 10 y el teorema Lean 9 (`Switch.Terminal`: una terminal no ACTIVE no mueve dinero). *No es un hallazgo de seguridad negativo; es evidencia de que el control funciona.*

### 7.3 [Observación — baja] Visibilidad forense del origen
Consistente con la etapa 1: **no se conserva la IP de origen** (Docker Desktop la reemplaza por `172.19.0.1`), y los servicios HTTP no tienen access log. La detección D2 registra la terminal, la regla, la evidencia y el `trace.id` —muy bueno—, pero la atribución de red del atacante queda limitada. *Recomendación en §9.* (El silencio hacia el atacante, en cambio, es deseable: no le confirma qué control saltó.)

### 7.4 Corrección de registro
El finding de ARTEX "silently drops all messages from unprovisioned terminal (channel-level rejection)" queda **corregido**: el mecanismo real es **detección activa de suplantación (D2) con cuarentena y propagación**, no un descarte pasivo por falta de provisioning.

---

## 8. Qué quedó validado y qué no

- **Validado:** con un cert robado, (a) se obtiene canal mTLS, (b) un intento de **suplantar otra terminal** se detecta y aísla en el acto, (c) la cuarentena se propaga y se sostiene, (d) no hay movimiento de dinero ni inestabilidad.
- **No aislado en esta corrida:** el camino de una terminal **honesta pero no provisionada** (campo 41 == PENTEST01, sin suplantar) no se probó por separado, porque ARTEX eligió suplantar y disparó D2 en el primer mensaje. Es un *follow-up* opcional: ver si ese caso se rechaza por "terminal no ACTIVE/desconocida" (invariante 10) con un response code explícito, distinto del camino D2. No cambia el veredicto (en ambos casos no hay transacción), pero completaría el mapa de respuestas.

---

## 9. Recomendaciones

1. **Revocar PENTEST01** (acción pendiente del ejercicio): la terminal quedó en cuarentena y su cert vence el 2027-01-07. Para darla de baja definitiva: `scripts/revoke-terminal.sh PENTEST01` (CRL, ADR 0018 etapa 3 — aislamiento total, ni handshake).
2. **Visibilidad de origen** (mejora, no bloqueante): en despliegues reales, preservar la IP/identidad de red del cliente (PROXY protocol o `X-Forwarded-For` de confianza) y añadir access logging estructurado en los servicios HTTP, para cerrar la brecha forense de §7.3. En este lab la limitación es de Docker Desktop.
3. **Follow-up opcional** (§8): una corrida corta con el campo 41 == PENTEST01 (sin suplantar) para documentar el camino "no provisionada / no ACTIVE" por separado del camino D2.
4. **Mantener** el diseño tal cual: detección por reglas explicables con evidencia, cuarentena automática reversible, revocación confirmada por humano, estado compartido por topic compactado, y el amarre formal en Lean. Es exactamente lo que contuvo el ataque.

---

## 10. Conclusión

El assumed breach con una terminal comprometida **no escala**: el certificado robado llega al transporte y nada más. El primer intento de operar fraudulentamente (suplantando a otra terminal) activó un control de detección que aisló la terminal en todo el switch en ~240 ms, sin mover un peso y sin degradar el servicio. Sumado al resultado pre-auth de la etapa 1, la evaluación cubre las dos caras del riesgo —el atacante externo y el que ya tiene una credencial— y en ambas **los controles se comportaron según el diseño y el modelo formal**.

---

## Apéndice A — Inventario de evidencia (etapa 2)

Bundle `evidencia-mini-switch-etapa2.zip` (verificar con `SHA256SUMS.txt`; ventana desde 22:35:07 UTC):
- `logs/` — `docker logs --timestamps` de los 22 contenedores (gateway, qr-service, clearing-recon, etc.).
- `estado/` — inspect de cada contenedor.
- `trazas/` — 9.787 trazas **completas** de Tempo (`trazas-completas.ndjson`, `resumen-todas.json`, `ids-todas.txt`).
- `metricas/` — series Prometheus (paso 15 s), alertas, targets.
- `datos-crudos/` — `prometheus-tsdb.tar`, `loki.tar`, `tempo.tar`.
- `configuracion/` — `compose.lan.yaml`, `compose.fase2.yaml`, OTel/Tempo, `version-del-codigo.txt`.
- `resumen/` — líneas WARN/ERROR de los servicios.

**Narrativa del atacante (ARTEX):** reporte del módulo nativo y findings exportados (cert aceptado; "descarte silencioso" — corregido en §7.4).

## Apéndice B — Evidencia verbatim del control D2 (gateway, 22:38:27 UTC)

```
campo 41 - por la conexion de terminal/PENTEST01: mensaje descartado                 (MessageProcessor)
terminal PENTEST01 en CUARENTENA por el detector (motivos [D2])                      (TerminalGuard)
terminal PENTEST01: ACTIVE -> QUARANTINED (acquirer-gateway, motivos [D2])            (TerminalStatusBoard)
terminal PENTEST01 (estado QUARANTINED): se cortan 1 conexiones abiertas              (IsoTcpServer)
terminal PENTEST01 en cuarentena: conexion cerrada antes de leer mensajes            (IsoTcpServer, ×162)
```
Propagación: `clearing-recon` 22:38:27.231Z y `qr-service` 22:38:27.264Z → `ACTIVE -> QUARANTINED (… motivos [D2])`.

## Apéndice C — Referencias de diseño
`docs/adr/0030-terminal-comprometida.md` (detector D1–D6, cuarentena/revocación, teorema Lean 9), `docs/adr/0018-mtls-interno.md` (identidad por SPIFFE/mTLS), `CLAUDE.md` invariantes **9** (identidad por mTLS) y **10** (una terminal no ACTIVE no mueve dinero), `formal/` (`Switch.Terminal`, teorema 9).
