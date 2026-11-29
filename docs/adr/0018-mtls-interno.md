# ADR 0018 — mTLS interno y de terminales, con allowlist por identidad

**Estado:** Aceptado por el humano (2026-11-27), con la etapa 3 pedida por él ("Kafka seguro por certificado y con su
propia autenticación; Postgres también con certificado; una terminal comprometida completamente aislada y su certificado
revocado"). Etapas 1 y 2: ramas `feat/mtls-stip-compartido` y `feat/tls-datos-y-pipeline`; etapa 3:
`feat/aislamiento-y-pipeline-dast`.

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
   | | `/v1/wallets/**` | sin certificado de cliente: access token DPoP del realm de esa wallet (ADR 0019) |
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
   rodante. **Revocación**: por CRL desde la etapa 3 (punto 10). Hasta entonces una terminal comprometida solo se
   daba de baja en el registro de terminales (sin TAK no pasa el MAC) y su certificado vencía solo.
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

10. **Tercera etapa (dos factores en los datos y revocación)**:
   - **Kafka: certificado + SCRAM, y la misma identidad que el resto del switch.** El listener de clientes es
     `SASL_SSL` con certificado de cliente obligatorio y `SCRAM-SHA-512` (usuario y contraseña por servicio,
     credenciales creadas al formatear el almacenamiento). Un *principal builder* propio
     (`libs/kafka-spiffe-principal`, en el classpath del broker) toma la identidad del **SAN URI SPIFFE** del
     certificado, no del CN, y exige que el usuario SCRAM sea ese mismo servicio: el principal es `User:<servicio>`
     solo si coinciden; si no, `ANONYMOUS`, que no tiene ninguna ACL. Robar el certificado o la contraseña de un
     servicio no alcanza: hacen falta los dos, del mismo servicio. El listener entre brokers (solo TLS) acepta
     únicamente al broker (`svc/kafka`). Con TLS habilitado, `KafkaTlsDefaults` configura `SASL_SSL` y SCRAM con la
     contraseña del servicio (`switch.kafka.password`); si el servicio usa Kafka y falta la contraseña, no arranca.
   - **Postgres: certificado de cliente + contraseña.** `pg_hba`: `hostssl ... scram-sha-256 clientcert=verify-full
     map=switch`. Postgres verifica la cadena contra la CA de servicios y que el CN del certificado corresponda al rol
     según `pg_ident.conf` (cada servicio solo puede entrar con sus roles: el de la app y, para migrar, el owner).
     Postgres no lee el SAN: el CN es la identidad, y la PKI emite CN == nombre del servicio == SPIFFE ID. El cliente
     JDBC presenta el certificado PEM del servicio con `PemSslSocketFactory` (`libs/switch-tls`), el mismo material
     que el resto del TLS, y verifica el servidor (`verify-full`).
   - **Revocación por CRL.** Cada CA publica un CRL firmado (`scripts/revoke-terminal.sh`, con la clave de la CA, que
     ningún contenedor monta). Todo servidor que acepta certificados de cliente lo verifica en el handshake (firma
     de la CA, vigencia) y lo **recarga sin reiniciar** (cada 30 s); al aparecer un serial revocado se cortan las
     conexiones abiertas de ese certificado. Falla cerrada: si se configuró un CRL y no se puede leer o su firma no
     verifica, el servicio no arranca; si vence (`nextUpdate`), se sigue aplicando el último y se alerta
     (`TlsCrlStale`), porque dejar entrar a todos o a nadie por un CRL vencido es peor. Detección y cuarentena de
     terminales: ADR 0030.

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
| V12 | Kafka: el principal sale del SAN y exige el usuario SCRAM del mismo servicio; certificado de uno + contrasena de otro, contrasena mala o certificado sin SAN ⇒ sin permisos; los listeners solo TLS son del broker | `SpiffePrincipalBuilderTest`, `TlsDatosIT` |
| V13 | Servicios: Kafka por SASL_SSL + SCRAM sin configurar nada; sin contrasena no arrancan | `KafkaTlsDefaultsTest` |
| V14 | Postgres: certificado de cliente del rol (CN == rol) + contrasena; sin certificado, de otro rol, de servicio comun, de terminal, revocado o con contrasena mala ⇒ rechazo; aplica el CRL | `TlsDatosIT` |
| V15 | CRL: solo de las CA del switch, falla cerrada al arrancar, recarga sin reiniciar, una recarga rota no borra revocaciones, vencido se sigue aplicando y se marca | `RevocacionTlsTest` |
| V16 | Un certificado revocado pierde el handshake (TLS crudo y Tomcat) y el gateway corta sus conexiones abiertas sin reiniciar | `RevocacionTlsTest`, `HttpsMtlsTest`, `IsoTcpServerCuarentenaTest` |

## Alternativas descartadas
- *Identidad por CN*: es texto libre y no distingue tipos. El SAN URI es el estándar (RFC 5280, SPIFFE X.509-SVID).
- *Una sola CA*: una terminal comprometida podría presentar un certificado válido ante los servicios internos.
- *Service mesh (sidecar con mTLS)*: suma infraestructura y deja la autorización fuera del servicio. Cada servicio
  aplica su allowlist igual (defensa en profundidad).
- *Seguir con `X-Caller` + segmentación de red*: cualquier proceso comprometido dentro de la red se hace pasar por otro.
- *Kafka solo con certificado (etapa 2)*: la identidad salía del CN y un solo secreto bastaba. *Solo SCRAM*: una
  contraseña filtrada alcanzaba desde cualquier lado. Los dos juntos y atados entre sí cierran ambos casos.
- *OCSP en lugar de CRL*: suma un servicio en línea en el camino del handshake; con pocas terminales y certificados
  cortos un CRL recargado cada 30 s alcanza y no tiene un punto de falla nuevo.

## Consecuencias
- `X-Caller` desaparece: la identidad sale del certificado del par. Los tests de cada servidor prueban que se
  rechaza sin certificado, con un certificado de la otra CA y con una identidad fuera de la allowlist.
- Con TLS en el gateway, el handshake suma latencia en la conexión (no por mensaje: la conexión ISO es persistente).
- Con la segunda etapa no queda tráfico de negocio en texto plano. Inyectar en `auth.requests` exige el certificado
  del gateway, y aun con el certificado de otro servicio el broker lo rechaza por ACL.
- Con la etapa 3 la identidad de Kafka es el SAN (validado por la CA) y además hace falta la contraseña SCRAM del mismo
  servicio. En Postgres la identidad sigue siendo el CN (Postgres no lee el SAN) más la contraseña: la CA de servicios
  nunca emite para terceros y su clave no se monta en ningún contenedor.
- Cada servicio con Kafka tiene un secreto más (su contraseña SCRAM). Una terminal o un servicio revocado queda fuera
  en a lo sumo 30 s, también en las conexiones que ya tenía abiertas.
