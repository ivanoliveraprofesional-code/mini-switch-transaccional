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
8. **Alcance de esta etapa**: gRPC, HTTP interno y terminales. **Kafka** (TLS + ACL por topic) y **Postgres**
   (`sslmode=verify-full`) quedan para una etapa siguiente de este mismo ADR. El puerto de management (8081:
   health y métricas, sin datos de negocio) sigue en texto plano dentro de la red interna.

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
- Kafka y Postgres siguen en texto plano hasta la siguiente etapa: lo que viaja ahí ya está tokenizado, pero un
  atacante en la red podría inyectar en `auth.requests`. Es el próximo paso de seguridad.
