# ADR 0018 — mTLS interno y de terminales, con allowlist por identidad

**Estado:** Propuesto (borrador del agente, 2026-11-26). Implementación: rama `feat/mtls-stip-compartido`.

## Contexto
Hasta M5 todo el tráfico interno viajaba en texto plano y la identidad del llamador era un header (`X-Caller`) que
cualquiera dentro de la red podía falsificar. La única defensa era la segmentación de redes del Compose. La
arquitectura (§7.6) pide mTLS en todo el tráfico interno y allowlist por identidad del certificado; la tabla de
amenazas pide certificado por terminal contra la suplantación (PCI DSS 4.2.1 y 8.3, NIST SP 800-207).
Hallazgo del relevamiento: `POST /v1/tokens` del vault no controlaba al llamador; cualquiera en la red podía usarlo
como oráculo PAN → token. Peor: `POST /v1/detokenize` devolvía el PAN en
claro a quien mandara cualquier `X-Caller`, y ningún servicio lo usa.

## Decisión
1. **Dos CA separadas** (ECDSA P-256): una para **servicios** y otra para **terminales**. Un certificado de terminal
   nunca puede hacerse pasar por un servicio: la identidad se acepta solo si el certificado lo firmó la CA de su tipo
   (se verifica la firma contra esa CA, no alcanza con que algún CA del truststore lo valide).
2. **Identidad en el SAN URI** (formato SPIFFE, estándar público): `spiffe://mini-switch.local/svc/<servicio>` y
   `spiffe://mini-switch.local/terminal/<id>`. El CN no se usa para autorizar. Un certificado sin SAN URI válido no
   tiene identidad y se rechaza.
3. **TLS 1.3 únicamente**, con autenticación de cliente obligatoria en los puertos internos. El cliente verifica el
   nombre DNS del servidor (SAN DNS).
4. **Allowlist por operación**, aplicada por cada servicio (no hay un punto central que si cae abre todo):

   | Servidor | Operación | Identidades permitidas |
   |---|---|---|
   | issuer-authorizer (gRPC) | `Authorize`, `Reverse` | `svc/switch-router`, `svc/qr-service` |
   | | `Advise` | `svc/switch-router` |
   | | `Credit` | `svc/qr-service` |
   | | `Capture` | `svc/clearing-recon` |
   | token-vault (HTTP) | `POST /v1/tokens` | `svc/acquirer-gateway`, `svc/demo-provisioner` |
   | | `POST /v1/detokenize` | **ninguna**: no hay consumidor; queda cerrado hasta que un ADR lo justifique |
   | | `POST /v1/pin/verify` | `svc/issuer-authorizer` |
   | qr-service (HTTP) | `/internal/**` | `svc/clearing-recon` |
   | | `/v1/terminals/{id}/**` | `terminal/{id}` (el de la ruta) |
   | | `/v1/wallets/**` | sin certificado de cliente: OAuth 2.1/FAPI pendiente |
   | clearing-recon (HTTP) | `PUT /v1/terminals/{id}/journal/**` | `terminal/{id}` |
   | | `/internal/**` | `svc/ops` |
   | acquirer-gateway (TCP 8583) | todo mensaje | `terminal/{id}` con `id` == campo 41 del mensaje |

   En el gateway, un mensaje cuyo campo 41 no coincide con la identidad de la conexión se descarta y se cuenta
   (`switch_gateway_message` con `outcome="identity_mismatch"`): no se responde, porque no hay terminal legítima a quién responder.
5. **Falla cerrada**: `switch.tls.enabled` vale `true` por defecto; sin material de claves el servicio no arranca.
   Desactivarlo exige configurarlo explícitamente y deja un WARN en cada arranque. Solo los tests que no prueban
   transporte lo desactivan.
6. **Material por archivo PEM** montado como secreto (`SWITCH_TLS_CERT`, `SWITCH_TLS_KEY`, `SWITCH_TLS_CA`,
   `SWITCH_TLS_TERMINAL_CA`). En AWS lo emite ACM Private CA (M6). En local, `scripts/dev-pki.sh` genera las CA y
   un certificado por servicio y terminal de demo, con vigencia corta.
7. **Rotación**: certificados de vida corta (servicios 30 días, terminales 90 en local) y reemplazo por reinicio
   rodante. **Revocación**: no hay CRL/OCSP; una terminal comprometida se da de baja en el registro de terminales
   (sin TAK no pasa el MAC) y su certificado vence solo.
8. **Primera etapa**: gRPC, HTTP interno y terminales. El puerto de management (8081: health y métricas, sin datos
   de negocio) sigue en texto plano dentro de la red interna.
9. **Segunda etapa (Kafka y Postgres)**:
   - **Kafka**: TLS 1.3 en todos los listeners (también el controller), certificado de cliente obligatorio de la CA
     de servicios y `StandardAuthorizer` con **denegar por defecto**. Kafka solo mapea el DN, no el SAN URI: la PKI
     emite `CN` == nombre del servicio (el mismo de su SPIFFE ID) y el principal es `User:<servicio>`. ACL mínimas
     (`deploy/compose/kafka/init.sh`): el gateway produce `auth.requests` y `auth.reversals` y lee `auth.responses`;
     el router lee lo suyo y produce respuestas, advices y DLT; el emisor solo produce `ledger.events`; recon solo
     lo lee. Super usuarios: el broker y `kafka-admin` (el que crea topics y ACL). Los servicios no tienen que
     configurar nada: con TLS habilitado, `KafkaTlsDefaults` pone `security.protocol=SSL` y el bundle del servicio.
   - **Postgres**: solo TLS 1.3 (`pg_hba`: `hostnossl ... reject`) y clientes con `sslmode=verify-full` contra la CA
     de servicios (se verifica el nombre del servidor). La autenticación sigue siendo por contraseña por servicio
     (roles de mínimo privilegio); certificados de cliente en Postgres no se agregan en esta etapa.
   - Los tests de punta a punta corren con Kafka y Postgres con TLS, montando los mismos archivos que el Compose
     (`TlsContainers`); `TlsDatosIT` prueba permitidos y rechazados.

## Verificación (criterio → test)
| # | Criterio | Test |
|---|---|---|
| V1 | La identidad sale del SAN URI y solo vale si la firmó la CA de su tipo; vencido, sin SAN, otro dominio o cert de terminal que dice ser servicio ⇒ sin identidad | `IdentidadTlsTest` |
| V2 | Falla cerrada: sin material no arranca; el modo inseguro es explícito; con TLS el header `X-Caller` se ignora | `HttpCallersYAutoConfigTest` |
| V3 | gRPC: allowlist por RPC, método no listado ⇒ denegado a todos, terminal o sin certificado ⇒ sin handshake, texto plano no atendido | `GrpcMtlsTest`, `IssuerGrpcMtlsTest` (el gateway no llega al emisor aunque tenga cert válido) |
| V4 | HTTPS de negocio: identidad del cliente, sin cert ⇒ sin handshake, terminal contra servidor de servicios ⇒ rechazo, texto plano no atendido, management en 8081 | `HttpsMtlsTest` |
| V5 | Vault: solo gateway y provisionador tokenizan; nadie destokeniza (cada intento se cuenta); solo el emisor verifica PIN | `TokenControllerTest`, `PinControllerTest` |
| V6 | qr-service: una terminal solo opera en su nombre; `/internal/**` solo `svc/clearing-recon` | `QrServiceIT` |
| V7 | clearing-recon: el journal lo sube solo la terminal de la ruta; `/internal/**` solo `svc/ops` | `ClearingReconIT` |
| V8 | Gateway: campo 41 ≠ identidad ⇒ descartado sin respuesta ni efecto (`identity_mismatch`); cert de servicio u otra CA ⇒ rechazo; sin TLS ⇒ sin respuesta | `IsoTcpServerMtlsTest` |
| V9 | Kafka: cada servicio puede exactamente lo de su ACL; emisor no inyecta en `auth.requests`; gateway no lee `ledger.events`; terminal o texto plano ⇒ rechazo | `TlsDatosIT`, `KafkaTlsDefaultsTest` |
| V10 | Postgres: solo TLS 1.3; sin TLS, con otra CA o con otro nombre de servidor ⇒ rechazo | `TlsDatosIT` |
| V11 | Todo el switch funciona de punta a punta con mTLS, Kafka con ACL y Postgres `verify-full` | `SwitchEndToEndIT`, `QrEndToEndIT`, `ClearingEndToEndIT`; en contenedores, `scripts/pipeline.sh dast` |

## Alternativas descartadas
- *Identidad por CN*: es texto libre y no distingue tipos. El SAN URI es el estándar (RFC 5280, SPIFFE X.509-SVID).
- *Una sola CA*: una terminal comprometida podría presentar un certificado válido ante los servicios internos.
- *Service mesh (sidecar con mTLS)*: suma infraestructura y deja la autorización fuera del servicio. Cada servicio
  aplica su allowlist igual (defensa en profundidad).
- *Seguir con `X-Caller` + segmentación de red*: cualquier proceso comprometido dentro de la red se hace pasar por otro.

## Consecuencias
- `X-Caller` desaparece: la identidad sale del certificado del par. Los tests de cada servidor prueban que se
  rechaza sin certificado, con un certificado de la otra CA y con una identidad fuera de la allowlist.
- Con TLS en el gateway, el handshake suma latencia en la conexión (no por mensaje: la conexión ISO es persistente).
- Con la segunda etapa no queda tráfico de negocio en texto plano. Inyectar en `auth.requests` exige el certificado
  del gateway, y aun con el certificado de otro servicio el broker lo rechaza por ACL.
- Las ACL de Kafka atan permisos al CN: emitir un certificado con el CN de otro servicio equivale a robar su
  identidad en Kafka. Por eso la CA de servicios nunca emite para terceros y sus claves no se montan en ningún
  contenedor.
