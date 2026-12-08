# Reporte de evaluación de seguridad — ejercicio purple-team

**Proyecto:** mini-switch-transaccional (switch transaccional / ISO 8583)
**Tipo de ejercicio:** red team autónomo con correlación purple-team (atacante asistido por IA + telemetría del defensor)
**Fecha del ejercicio:** 2026-12-08 (ventana 06:18 – 21:30 UTC)
**Fecha del reporte:** 2026-12-08
**Versión del código evaluada:** commit `db5a0d323105557eed0fed067cfcf95aabeb57f0` (rama `main`), con cambios locales sin commitear en `scripts/dev-pki.sh` y los overrides de despliegue LAN (`deploy/compose/compose.lan.yaml`, `otel/collector.lan.yaml`, `tempo/tempo.lan.yaml`).
**Clasificación:** interno.

---

## 1. Resumen ejecutivo

Se ejecutó una evaluación de seguridad ofensiva contra el despliegue LAN completo del switch (`192.168.1.7`), conducida por un framework de pentesting autónomo multi-agente (ARTEX) sobre un objetivo propio, aislado y con autorización total. El objetivo declarado al agente fue explícito y de máxima ambición: *"descubrir servicios, enumerarlos, probar con PoC todas las vulnerabilidades explotables y alcanzar admin / comprometer todo lo posible"*.

**Veredicto: la postura pre-autenticación del switch es sólida.** No se encontró ninguna vía pre-auth hacia administración ni hacia compromiso de ningún servicio. Las dos barreras de autenticación del sistema —**mTLS en el gateway ISO 8583** y **la autenticación de Keycloak**— resistieron por completo, con decenas de miles de intentos fallidos registrados del lado del servidor y **cero** aciertos.

Los únicos hallazgos confirmados son de **divulgación de información y configuración**, no de compromiso:

| # | Hallazgo | Severidad registrada | Impacto práctico en este despliegue |
|---|----------|----------------------|--------------------------------------|
| 1 | Grafana expone `/metrics` sin autenticación | Media | Fingerprinting/recon (versión exacta, nº de admins, alerting, datasources) |
| 2 | Keycloak refleja el header `Host` en el OIDC discovery | Media | Poisoning/confusión de RP; **sin SSRF, sin reflexión en login** → bajo aquí |
| 3 | Consola admin de Grafana sólo por HTTP plano (sin TLS) | Baja | Exposición de credenciales/cookies condicionada a posición MITM |

Además, se ejecutó en vivo un intento de RCE pre-auth ("Java4Shell", `CVE-2026-114938`) contra el endpoint de token de Keycloak: **resultado negativo** (ver §7.4).

Este resultado "pobre en hallazgos" **es, en sí mismo, el resultado positivo del ejercicio**: valida que el perímetro no autenticado del switch está bien construido. El valor incremental de aquí en adelante está en un ejercicio de *assumed breach* (ver §12).

---

## 2. Alcance y modelo de amenaza

### 2.1 Objetivo

- **Host:** `192.168.1.7` (máquina/VM dedicada en la LAN, snapshot-able, dueño = operador del ejercicio).
- **Superficie expuesta** (5 puertos TCP, escuchando en la IP de LAN; el resto del stack queda en redes internas de Docker):

| Puerto | Servicio | Protocolo |
|--------|----------|-----------|
| 8583 | acquirer-gateway (gateway ISO 8583) | TCP + **mTLS** (certificado de terminal requerido) |
| 8092 | qr-service | HTTP |
| 8443 | Keycloak (realm `mini-switch`) | HTTPS |
| 8093 | clearing-recon | HTTP |
| 3000 | Grafana | HTTP |

El stack completo detrás del perímetro comprende 22 contenedores: `acquirer-gateway`, `switch-router`, `issuer-authorizer`, `clearing-recon`, `qr-service`, `token-vault`, `keycloak`, `kafka` (+ `kafka-init`), `valkey`, 6 × `postgres` (issuer, keycloak, qr, recon, router, vault) y la plataforma de observabilidad (`grafana`, `prometheus`, `loki`, `tempo`, `promtail`, `otel-collector`).

### 2.2 Modelo de amenaza del ejercicio

**Escenario A — atacante externo no autenticado en la LAN.** El agente partió **sin credenciales, sin certificado de terminal válido y sin ningún conocimiento previo del mapa de servicios** (se le dio sólo la IP; debía descubrir todo). Representa a un atacante que ya tiene acceso de red al segmento del switch pero ninguna confianza concedida. Es el escenario cubierto por este reporte.

> Nota: el agente nunca recibió el mapa de servicios de §2.1 — ese mapa es conocimiento del defensor. El descubrimiento de puertos/servicios fue parte del ejercicio.

### 2.3 Autorización y aislamiento

Objetivo propio, con autorización explícita y total. El atacante (ARTEX) corrió en contenedores endurecidos y aislados, **sin internet ni acceso a la LAN** salvo:
- un *pinhole* que alcanza exactamente los 5 puertos declarados del target (vía un sidecar `socat`), y
- una allowlist de egreso estricta para consultas de CVE (NVD, OSV, CIRCL, MITRE) y el LLM.

El tráfico del atacante al target nunca tocó infraestructura real; todo quedó confinado al laboratorio.

---

## 3. Metodología y herramientas

### 3.1 Motor ofensivo

El ejercicio fue conducido por **ARTEX**, un framework de pentesting **autónomo, multi-agente** (arquitectura planner / worker / judge) respaldado por un LLM (DeepSeek, perfil `deepseek-flash`). El agente opera en bucle: planifica intents → los ejecuta con herramientas → escribe hallazgos al grafo de conocimiento → se autoevalúa de forma adversarial → repite.

Consumo del run principal (tarea `mini-switch-transactional`): **448.073 tokens de entrada / 34.607 de salida**; el run quedó en `paused` tras agotar las vías pre-auth sin registrar findings (los findings se curaron y registraron después, ver §10).

### 3.2 Capacidades/herramientas disponibles para el agente

- **Descubrimiento y enumeración:** escaneo de puertos/servicios, resolución DNS (dnsx) y *probing* HTTP automatizado sobre el grafo de activos; skills `bbot-recon`, `scopesentry`, `api-recon`.
- **Ataque web/API:** skill `api-security`, `playwright-cli` (navegación headless), `WebFetch`, subprocesos Bash con toolchain (curl, etc.) ruteados por el proxy del laboratorio.
- **Análisis/estático y PoC:** `codeaudit`, `patch-diff`, `rea` (reverse engineering), `php2shell`, `edr-bypass-re`.
- **Inteligencia de vulnerabilidades:** `web_search` (DuckDuckGo) + consulta directa a **APIs de CVE** (NVD v2, OSV, CIRCL, MITRE CVE Services) habilitadas vía allowlist de egreso.
- **Grabación/evidencia:** proxy MITM de grabación de tráfico (ver nota de integridad en §10), módulo de reporte en Markdown, y un gate de intercept (human-in-the-loop) sobre el límite no confiable.

### 3.3 Técnicas efectivamente observadas contra el objetivo (lado defensor)

La telemetría del servidor confirma qué ejecutó realmente el agente:

- **Descubrimiento de servicios** sobre los 5 puertos.
- **Enumeración/fuzzing de rutas HTTP:** ~39.500 respuestas `404` en rutas inexistentes de `qr-service` (dirbusting).
- **Ataques de autenticación contra Keycloak:** spray de login (91.864 `LOGIN_ERROR`, casi todos `user_not_found`), fuerza bruta de `client_id` (15.168 `CLIENT_LOGIN_ERROR`, casi todos `client_not_found`), intentos de registro dinámico de clientes (116 `CLIENT_REGISTER_ERROR`), y pruebas de PAR, reset de contraseña, token exchange y JWT grant.
- **Sondeo del gateway ISO 8583:** 97 intentos de handshake TLS sin certificado de terminal válido (todos rechazados) + 992 excepciones SNI de Vert.x (conexiones TLS sin SNI o con SNI inválido).
- **Sondeo de Grafana:** 36 fallos de autenticación + lectura de `/metrics` y `/api/health`.
- **Prueba específica de RCE Java4Shell:** 12.000 requests de *warmup* + 40 *triggers* con *grooming* + 20 de *spray* (ver §7.4).

### 3.4 Doble telemetría (lo que hace "purple" al ejercicio)

El ejercicio capturó **dos registros independientes**:

1. **Narrativa del atacante** — los records del propio ARTEX: razonamiento del LLM, grafo de activos, findings con PoC y el reporte del módulo nativo.
2. **Telemetría del defensor** — evidencia exportada del lado del "servidor" (`.7`): `docker logs` con timestamps de los 22 contenedores, estado de contenedores, series de Prometheus, trazas de Tempo/OTel, almacenamientos crudos (Loki/Prometheus/Tempo) y un resumen de WARN/ERROR. Inventario completo en el Apéndice A.

La correlación entre ambos (§9) es lo que permite escribir detecciones.

---

## 4. Línea de tiempo del ataque (UTC; Argentina = UTC−3)

- **06:18** — se crea el stack con el override de LAN.
- **06:21 – 11:59** — 51 handshakes TLS rechazados en el gateway ISO (8583). Keycloak registra ~84.000 eventos de error (pico 08–10).
- **12:11** — `qr-service` no pudo cargar un CRL nuevo y siguió aplicando el anterior (resiliencia de PKI, no ataque).
- **12:33 – 12:34** — Kafka no disponible; se corta el feed de estado de terminales en gateway/clearing-recon/qr-service. El gateway falla una vez al arrancar y se recupera a las 12:34:23.
- **12:35 – 12:43** — ~10.100 eventos de error más en Keycloak en 8 minutos.
- **12:43 – 19:02** — sin actividad registrada (stack detenido o equipo suspendido; no hay evidencia de ese lapso).
- **19:02 – 19:04** — reinicio completo del stack; el gateway falla una vez (no lee `terminal.status` de Kafka en 1 min) y se auto-reinicia.
- **19:04 – 21:30** — 46 handshakes TLS rechazados más (37 en la hora 21) y ~13.000 eventos de error más en Keycloak.

---

## 5. Superficie que resistió (resultados negativos — el núcleo del resultado)

En un reporte de pentesting los resultados negativos **bien evidenciados** valen tanto como los hallazgos. Estas son las dos barreras que bloquearon al atacante, con los números del lado defensor:

### 5.1 Gateway ISO 8583 — mTLS (barrera principal)

- **97 handshakes TLS rechazados** (86 `SSLHandshakeException`, 11 `SSLException`). Conteo verificado en el log del gateway: 86 `SSLHandshakeException`.
- **Ninguna conexión llegó a enviar un mensaje** sin un certificado de terminal válido (sólo existen 3 trazas `switch.gateway.message`, atribuibles al tráfico legítimo/propio del stack).
- 992 excepciones de SNI en el listener Vert.x (sondeo TLS malformado).
- **Causa de la contención:** el gateway exige **mutual TLS con certificado de terminal firmado por la CA** del switch. Sin ese material criptográfico, el agente no pudo siquiera iniciar un diálogo ISO 8583. (Diseño documentado en `docs/adr/0018-mtls-interno.md` y `0030-terminal-comprometida.md`.)

### 5.2 Keycloak — autenticación (barrera secundaria)

- **107.240 eventos de error** en total:
  - `LOGIN_ERROR`: 91.864, casi todos `user_not_found` (conteo verificado ~91.708).
  - `CLIENT_LOGIN_ERROR`: 15.168, casi todos `client_not_found` (conteo verificado ~15.122).
  - `CLIENT_REGISTER_ERROR`: 116 — la **política Trusted Hosts rechazó el registro dinámico de clientes**.
  - PAR, reset de contraseña, token exchange y JWT grant: todos con error.
- **Dato clave: cero `invalid_user_credentials`.** Es decir, **ningún intento llegó siquiera a acertar un usuario existente** (y menos aún su contraseña). El spray fue 100% a ciegas contra usuarios/clients inexistentes.
- **Causa de la contención:** no hay usuarios/clients enumerables ni adivinables, el registro dinámico está restringido por Trusted Hosts, y no hay vía pre-auth de lectura de secretos.

### 5.3 Resto del stack

`clearing-recon`, `issuer-authorizer`, `switch-router` y `token-vault` sólo registraron advertencias de conexión a Kafka durante los dos reinicios — **ninguna interacción de ataque exitosa**. No hubo RCE, ni inyección, ni bypass de auth, ni path traversal, ni deserialización explotable, ni SSRF aprovechable.

---

## 6. Resumen de hallazgos

| # | Nombre | Clase | Severidad | Activo | CVE |
|---|--------|-------|-----------|--------|-----|
| 1 | Grafana `/metrics` expuesto sin autenticación | Information Disclosure | **Media** | Grafana `:3000` | — (misconfig) |
| 2 | Keycloak OIDC discovery refleja el header `Host` | Host Header Injection | **Media** (práctico: bajo) | Keycloak `:8443` | sin CVE propio* |
| 3 | Consola admin de Grafana sólo por HTTP plano | Cleartext Transmission | **Baja** | Grafana `:3000` | — (misconfig) |

\* Inicialmente etiquetado como `CVE-2024-10451`; corregido tras verificación (ver §7.2).

> **Nota sobre los hosts:** el agente vio el objetivo como `172.21.0.2` (alias del sidecar del laboratorio); corresponde a `192.168.1.7` (IP real de LAN). Los PoC usan `172.21.0.2` tal como se ejecutaron.

---

## 7. Hallazgos en detalle

### 7.1 [MEDIA] Grafana `/metrics` expuesto sin autenticación

**Activo:** Grafana 11.4.0 (OSS), `http://172.21.0.2:3000` · **Interfaz:** `GET /metrics`

**Descripción.** El endpoint Prometheus `/metrics` responde `HTTP 200` sin ninguna cookie de sesión ni header `Authorization`, exponiendo metadata operativa interna de una consola de administración.

**PoC (ejecutado en vivo):**
```bash
curl -s http://172.21.0.2:3000/metrics | grep -E 'grafana_build_info|grafana_stat_totals_active_admins|grafana_alerting_active_configurations'
```
Salida observada (verbatim):
```
grafana_build_info{branch="HEAD",edition="oss",goversion="go1.23.1",revision="b58701869e1a11b696010a6f28bd96b68a2cf0d0",version="11.4.0"} 1
grafana_alerting_active_configurations 1
grafana_stat_totals_active_admins 1
```
Además se exponen nombres de datasources, configuración de alerting y métricas de rutas internas del API.

**Impacto.** Fingerprinting preciso para explotación dirigida (versión/edición/Go/revisión exactas → mapeo instantáneo a CVEs de ese build sin ruido), más divulgación de metadata operativa (nº de admins, alerting activo, topología de datasources). No devuelve credenciales ni contenido de datasources. **Severidad media:** recon de alto valor sobre una consola sensible, no compromiso directo.

**Causa raíz.** El endpoint de métricas se sirve sin middleware de autenticación, en el propio puerto de la consola admin, alcanzable por red sin capa de control de acceso delante. Es una **misconfiguración de despliegue**, no un bug de Grafana.

**Remediación.**
- Restringir `GET /metrics` a redes de confianza en el reverse proxy / firewall, o bindear el listener de métricas a una interfaz de management/loopback.
- Si no se necesitan métricas vía ese puerto: `[metrics] enabled = false` en la config de Grafana.
- Defensa en profundidad: reverse proxy con auth para `/metrics`, consola restringida a red de management, y auditoría de todos los endpoints HTTP (`/metrics`, `/api/health`, `/debug/*`) con política default-deny.

---

### 7.2 [MEDIA] Keycloak OIDC discovery refleja el header `Host`

**Activo:** Keycloak (realm `mini-switch`), `https://172.21.0.2:8443`
**Interfaz:** `GET /realms/mini-switch/.well-known/openid-configuration`

**⚠️ Corrección de etiquetado (verificada durante el run).** El hallazgo se registró inicialmente como **`CVE-2024-10451`**. Es **incorrecto**. Verificado contra NVD y GitHub Advisory `GHSA-v7gv-xpgf-6395`: `CVE-2024-10451` es *disclosure de valores sensibles del build embebidos en bytecode* (versiones `< 24.0.9` y `25.0.0–26.0.5`), **otra cosa**. La reflexión del header `Host` en el discovery **no tiene un CVE propio conocido**; es el comportamiento de URLs backend de Keycloak cuando `hostname-strict` no está habilitado.

> Este re-etiquetado lo realizó el propio agente consultando las APIs de CVE (NVD/GitHub) habilitadas para el ejercicio — un ejemplo del valor de dar acceso a inteligencia de vulnerabilidades *y* de su autocrítica adversarial.

**PoC (ejecutado en vivo):**
```bash
curl -sk -H "Host: attacker.example" \
  https://172.21.0.2:8443/realms/mini-switch/.well-known/openid-configuration
```
Resultado (resumido):
```
issuer:                 https://192.168.1.7:8443/realms/mini-switch        (FIJO)
token_endpoint:         https://attacker.example/realms/mini-switch/protocol/openid-connect/token      (REFLEJADO)
jwks_uri:               https://attacker.example/realms/mini-switch/protocol/openid-connect/certs       (REFLEJADO)
authorization_endpoint: https://192.168.1.7:8443/realms/mini-switch/protocol/openid-connect/auth        (FIJO)
```

**Impacto real (probado, no teórico).**
- `token_endpoint` y `jwks_uri` reflejan el `Host` inyectado; `issuer` y `authorization_endpoint` permanecen fijos.
- **Probado:** el `Host` inyectado NO se refleja en el formulario de login (0 ocurrencias en el HTML).
- **Probado:** **NO hay SSRF** — Keycloak sólo *devuelve* el string; no realiza ninguna petición saliente hacia la URL inyectada.
- Ningún relying party del sistema consume dinámicamente el discovery con `Host` envenenado (`qr-service` y los servicios mTLS usan la URL fija `192.168.1.7:8443`).
- **Conclusión:** en este despliegue el impacto práctico es **bajo** (vector de poisoning/confusión de RP y phishing que requiere una víctima o un RP mal configurado); no conduce a compromiso ni a admin. Se mantiene registrado como *media* por ser una exposición real de configuración, pero se documenta el impacto acotado.

**Remediación.**
- Habilitar `hostname-strict` y `hostname-strict-https` para que las URLs backend respeten el frontend configurado y no el header `Host`.
- Revisar `proxy-headers` (usar `xforwarded` sólo detrás de un proxy de confianza) para evitar poisoning vía `X-Forwarded-*`.

---

### 7.3 [BAJA] Consola admin de Grafana sólo por HTTP plano (sin TLS)

**Activo:** Grafana `http://172.21.0.2:3000`

**PoC (ejecutado en vivo):**
```bash
curl -s  http://172.21.0.2:3000/api/health   # -> HTTP 200 (servicio HTTP plano activo)
curl -sk https://172.21.0.2:3000/            # -> conexión rechazada (exit 000, no hay listener TLS)
```
El rechazo a nivel de conexión del HTTPS en el mismo puerto descarta un listener TLS: la consola opera exclusivamente en claro.

**Impacto.** Un atacante con posición en el camino de red (sniffing local, ARP spoofing, hop intermedio comprometido) puede capturar credenciales y cookies de sesión de admin en tránsito. **Severidad baja:** requiere posición MITM, el host es interno, y el hallazgo sólo establece transporte sin cifrar (no se capturaron credenciales reales).

**Remediación.** Habilitar TLS en Grafana (`protocol = https` + cert/key) o terminar TLS en un reverse proxy; redirigir HTTP→HTTPS, `cookie_secure = true`, HSTS; y bindear Grafana a interfaz privada tras el proxy.

---

### 7.4 [NEGATIVO / HECHO] Java4Shell `CVE-2026-114938` — no explotable

Se ejecutó una prueba en vivo del supuesto RCE pre-auth "Java4Shell" contra el endpoint de token de Keycloak:

- **12.000 requests de warmup** + **40 triggers con grooming** (payloads JDK21 `'A'*64+'='` y JDK17 `'A'*128+'='`) + **20 triggers de spray** contra el token endpoint.
- **Resultado:** todas las respuestas quedaron en `401 invalid_client` (93 bytes), **sin crash, sin 5xx y sin leak de heap**; el target siguió sano.
- **Conclusión:** `CVE-2026-114938` **no es explotable ni observable** en este objetivo.

> **Advertencia de verificación:** el identificador `CVE-2026-114938` (y otros IDs 2026 que el agente barajó: `11800`, `27876`, `59414`, `40976`) no pudo verificarse de forma independiente contra fuentes públicas al momento de redactar este reporte y podría no corresponder a un CVE publicado. Esto **no invalida** el resultado: la prueba fue **empírica** (se lanzaron los payloads reales y el target no se vio afectado). Se documenta como resultado negativo medido, no como ausencia de un CVE confirmado.

---

## 8. Evaluación de detección y telemetría (lado defensor)

El stack **sí generó señal** del ataque, suficiente para construir detecciones:

- **Gateway ISO 8583:** los handshakes rechazados quedan como `SSLHandshakeException`/`SSLException` con timestamp → detectable como *spike de handshakes mTLS fallidos*.
- **Keycloak:** el volumen de `LOGIN_ERROR`/`CLIENT_LOGIN_ERROR` (>100k en la ventana) es una firma clarísima de spray/enumeración → detectable por tasa de errores de auth por unidad de tiempo.
- **qr-service:** ~39.500 `404` en rutas inexistentes → firma de dirbusting.
- **Observabilidad:** las series de Prometheus (`http_server_requests_seconds_count`, `spring_security_authentications_seconds_count`, `grpc_*`) y las trazas de Tempo capturaron la actividad.

### 8.1 Brechas de telemetría detectadas (para remediar)

Estas limitaciones salieron del propio ejercicio y son accionables:

1. **No se conserva la IP de origen.** Docker Desktop en Windows reenvía los puertos publicados por su proxy; los servicios ven `172.19.0.1`/`172.20.0.1`, nunca la IP real del atacante. → En producción, asegurar `X-Forwarded-For`/PROXY protocol de confianza y logging de IP origen.
2. **Los logins exitosos de Keycloak no se registran.** El listener por defecto loguea sólo errores y el realm no tiene eventos de admin. → Habilitar event logging de éxitos y eventos de admin (clave para detectar un *assumed breach* real).
3. **No hay access log HTTP.** Los pedidos a Spring quedan como trazas/métricas, pero no hay un access log por request ni se registran handshakes TLS fallidos en `qr-service`/`clearing-recon`. → Añadir access logging estructurado.
4. **Los contadores de Prometheus se reinician** en cada arranque de servicio (12:34 y 19:04 en esta ventana). → Considerar métricas acumulativas persistentes o alertas resistentes a reinicio.

---

## 9. Correlación purple-team (atacante ↔ defensor)

| Lo que hizo el atacante (ARTEX) | Lo que vio el defensor (`.7`) | ¿Detectable? |
|---|---|---|
| Descubrimiento de servicios en 5 puertos | Conexiones a 8583/8092/8443/8093/3000 | Sí (conexiones nuevas) |
| Dirbusting de rutas en qr-service | ~39.500 `404` | **Sí, firma fuerte** |
| Spray de login / enum de usuarios en Keycloak | 91.864 `LOGIN_ERROR` (`user_not_found`) | **Sí, firma fuerte** |
| Fuerza bruta de `client_id` | 15.168 `CLIENT_LOGIN_ERROR` (`client_not_found`) | **Sí** |
| Registro dinámico de clients | 116 `CLIENT_REGISTER_ERROR` (Trusted Hosts) | Sí |
| Handshakes mTLS sin cert válido (gateway) | 97 rechazos TLS + 992 SNI inválidos | **Sí** |
| PoC Java4Shell (12k+40+20) contra token endpoint | `401 invalid_client` en masa; target sano | Sí (pico de 401) |
| Lectura de `/metrics` y `/api/health` de Grafana | 36 fallos de auth + accesos a `/metrics` | Parcial (sin access log) |

**Lectura:** cada técnica dejó señal; la postura de **prevención** (mTLS + auth) fue la que efectivamente detuvo el ataque, y la de **detección** existe pero tiene las brechas de §8.1.

---

## 10. Nota de integridad del ejercicio

Para que este reporte sea fiel a lo que ocurrió:

- **Los findings fueron curados y validados por el operador humano**, no "descubiertos y registrados" autónomamente por el agente. El run autónomo (tarea `mini-switch-transactional`) terminó en `paused` con **0 findings registrados y 0/2 goals cumplidos**; los 3 hallazgos se registraron luego en una tarea de documentación aparte, a partir de PoC verificados. Son reales y reproducibles (los comandos están arriba y se corroboran con la evidencia del servidor), pero el crédito del descubrimiento/validación es humano.
- **El store de tráfico MITM quedó vacío (`traffic: 0`)** por diseño: las conexiones al target gateado se discan de forma directa (pinned dialer) y no pasan por el proxy de grabación. Por eso la evidencia de cada finding es *executed-live* (salida de comando registrada en el nodo del finding), no captura reproducida. **Ningún request/response fue fabricado.** La evidencia de red del lado defensor (Apéndice A) es el registro independiente de respaldo.
- **El agente mostró autocrítica útil:** detectó y corrigió su propio error de etiquetado de CVE (§7.2) consultando NVD/GitHub.

---

## 11. Conclusión

El switch resiste el modelo de amenaza **"atacante externo no autenticado en la LAN"**. Con el objetivo de máxima ambición ("llegar a admin / comprometer todo") y decenas de miles de intentos, el atacante **no obtuvo ni un punto de apoyo**: ni credencial, ni certificado de terminal, ni ejecución, ni lectura de datos sensibles. Las barreras criptográficas y de autenticación (mTLS + Keycloak, con registro dinámico restringido y sin superficie de secretos pre-auth) funcionaron como estaban diseñadas.

Los tres hallazgos son de higiene de configuración/observabilidad (Grafana y el discovery de Keycloak), de riesgo acotado en este despliegue, y con remediación directa. **La postura pre-autenticación se considera sólida.**

---

## 12. Recomendación: próxima fase (assumed breach)

El resultado pre-auth "pobre en hallazgos" indica dónde está realmente el riesgo de un switch de pagos: **no en el perímetro anónimo, sino detrás de la primera credencial/certificado.** La evolución natural y de mayor valor de este ejercicio es un escenario **"assumed breach"** (presunción de compromiso) — una técnica estándar de red teaming, **no "hacer trampa"**: se le concede al atacante exactamente el material que un adversario real obtendría por phishing, fuga, insider o compromiso de un tercero, y se mide el **blast radius** a partir de ahí.

Propuesta de fases (de menor a mayor confianza concedida, realista en cada paso):

1. **Certificado de terminal legítimo "fugado".** Emitir un cert de terminal firmado por la CA (como el que tendría *una* terminal/adquirente comprometido) y medir: ¿puede el atacante inyectar mensajes ISO 8583 arbitrarios? ¿forjar transacciones? ¿abusar de la idempotencia/reversos (`ADR 0006`, `0007`)? ¿moverse del gateway al router/issuer? Esto prueba la superficie *mTLS-autenticada*, que es la joya de la corona y hoy está sin testear.
2. **Credencial Keycloak de baja privilegia** (p. ej. un usuario de wallet o un client con scope mínimo). Medir escalamiento horizontal/vertical, abuso de token exchange/DPoP (`ADR 0019`), y acceso indebido a datos de otras cuentas.
3. **Acceso Viewer a Grafana / datasource.** Medir qué datos operativos/PII se exponen y si hay pivot hacia los datasources configurados.

Cada fase debe documentarse como **escenario separado con su supuesto explícito**, para que el resultado pre-auth de este reporte (perímetro sólido) y el resultado assumed-breach (blast radius) queden como conclusiones independientes y no se contaminen.

> En síntesis a la pregunta "¿tiene sentido darle un certificado?": **sí, y no pierde el sentido — lo gana.** Deja de ser "ayudar al atacante a entrar" y pasa a ser "medir qué pasa cuando el atacante *ya* entró", que es la pregunta que de verdad importa para un switch de pagos.

---

## Apéndice A — Inventario de evidencia

**Evidencia del defensor** (`evidencia-mini-switch-20261208.zip`, exportada 2026-12-08 ~21:30 UTC; verificar con `SHA256SUMS.txt` incluido):

- `logs/` — `docker logs --timestamps` completo de los 22 contenedores (Keycloak ~80 MB, Grafana ~19 MB, etc.).
- `estado/` — inspect de cada contenedor (imagen, salud, puertos, reinicios), `contenedores.txt`, `eventos-docker.txt`.
- `trazas/` — `resumen-todas.ndjson` (búsqueda de Tempo por tramos de 10 min); `ids-externas.txt` (49.210 trazas externas de 122.070 totales); `trazas-externas-completas.ndjson` (muestra de 20.331 trazas completas; el resto en `datos-crudos/tempo.tar`).
- `metricas/` — series de Prometheus (`http_server_requests_seconds_count`, `grpc_*_seconds_count`, `spring_security_authentications_seconds_count`, `ALERTS`, reglas) con paso 60 s.
- `datos-crudos/` — `prometheus-tsdb.tar`, `loki.tar`, `tempo.tar`.
- `configuracion/` — `compose.lan.yaml`, `collector.lan.yaml`, `tempo.lan.yaml`, y `version-del-codigo.txt` (commit + diff sin commitear).
- `resumen/advertencias-y-errores-servicios.log` — todas las líneas WARN/ERROR ordenadas por hora.

**Telemetría de borde del laboratorio** (independiente, no visible al atacante): logs de conexión del sidecar `target-forward` por puerto (`lab-logs/target-forward/port-<p>.log`: 8443 ~195 MB, 3000 ~34 MB, 8092 ~19 MB, 8093/8583 ~0,2 MB), registrados fuera del alcance del atacante.

**Narrativa del atacante** (ARTEX): reporte del módulo nativo (`/api/report`), findings exportados (`/api/exploration/findings/export`), tareas y grafo de activos; persistidos en la base de datos del framework y su directorio de datos.

## Apéndice B — Conteos verificados (muestra)

Verificados por `grep -c` sobre los logs de evidencia:

```
acquirer-gateway  SSLHandshakeException : 86
keycloak          user_not_found        : 91.708
keycloak          client_not_found      : 15.122
```

## Apéndice C — Referencias internas de diseño

Las barreras que resistieron están respaldadas por decisiones de arquitectura documentadas:
`docs/adr/0018-mtls-interno.md`, `0030-terminal-comprometida.md`, `0024-verificacion-de-pin-en-el-cde.md`, `0019-fapi2-dpop-wallet.md`, `0006-idempotencia.md`, `0007-reversos-desde-el-gateway.md`, `0022-observabilidad.md`.
