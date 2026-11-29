# Seguridad de la wallet: OAuth 2.1 / FAPI 2.0 con DPoP y rate limiting

> Estado: **implementada y aceptada** (2026-11-29; Valkey, Keycloak con Postgres en M6 y Keycloak fuera del DAST:
> aceptados por el humano). Pedido del humano: "seguí con la seguridad de la wallet y el rate
> limiting" (prioridad 1 después de M4). El rumbo lo fija el diseño (`arquitectura-punta-a-punta.md` §7.8, §3.9,
> §3.12 y la fila 0019 de su tabla de ADRs): OAuth 2.1 / OIDC con perfil FAPI 2.0, PKCE, tokens de 5 minutos
> ligados al cliente con DPoP, Keycloak local en el Compose, y rate limiting por IP y por usuario en la aplicación.
> Lo demás: **[DECISIÓN DEL AGENTE]** (ADR 0019, ADR 0034).

## Alcance
`/v1/wallets/{walletId}/**` de `qr-service` es hoy la única superficie sin autenticación fuerte (ADR 0018: la wallet
va sin certificado). Después de esta tanda:

- Solo acepta **access tokens del emisor de identidad** (Keycloak, realm `mini-switch`) **ligados por DPoP** (RFC
  9449) a la clave de la wallet que los pidió: un token robado sin la clave privada no sirve.
- Cada token es de **una wallet** (claim `wallet_id`) y solo opera sobre esa wallet (sin BOLA).
- Cada operación pide su **scope**: `qr:withdraw` (crear extracción), `qr:deposit` (crear depósito), `qr:read`
  (consultar).
- **Rate limiting** por IP (antes de autenticar) y por usuario (después), compartido entre instancias (Valkey).

Fuera de alcance: la app de la wallet (la simula `tools/wallet-client`), el registro de usuarios (los de prueba los
crea el realm), proxies delante de `qr-service` (`X-Forwarded-For` de confianza: M6, con el ALB), refresh tokens
(la wallet de prueba vuelve a autenticarse) y las rutas de terminales e internas, que siguen con mTLS (ADR 0018).

## Emisor de identidad (Keycloak, realm `mini-switch`)
- Perfil **FAPI 2.0 Security Profile con DPoP** como política de cliente de Keycloak sobre el cliente `wallet-app`:
  solo *authorization code*, **PAR** obligatorio (RFC 9126), **PKCE S256**, autenticación del cliente por
  **`private_key_jwt`** (sin secretos compartidos), tokens **DPoP** (`cnf.jkt`), `iss` en la respuesta de
  autorización (RFC 9207), redirect URI exacta.
- Access token de **5 minutos**, audiencia `qr-service`, claims `wallet_id` (atributo del usuario) y `scope`.
- Protección contra fuerza bruta del login (credential stuffing): bloqueo temporal tras 5 intentos fallidos.
- HTTPS con certificado de la PKI local (`keycloak`, ADR 0018); la consola de administración no se publica.

## Resource server (`qr-service`)
| Id | Caso | Resultado |
|---|---|---|
| W1 | Sin `Authorization` | 401 con `WWW-Authenticate: DPoP`, sin efecto |
| W2 | Token como `Bearer` (sin proof DPoP) | 401 |
| W3 | Proof DPoP firmado con otra clave que la del `cnf.jkt` del token | 401 |
| W4 | Proof de otro método o de otra URL (`htm`/`htu`), o sin `ath` del token | 401 |
| W5 | El mismo proof dos veces (mismo `jti`), aunque sea en otra instancia | 401 la segunda |
| W6 | Token vencido, de otro `iss`, de otra audiencia o firmado con otra clave | 401 |
| W7 | Token de la wallet A sobre `/v1/wallets/B/**` | 403, sin efecto |
| W8 | Token sin el scope de la operación | 403, sin efecto |
| W9 | Más creaciones de QR por usuario que las permitidas en la ventana | 429 con `Retry-After`, sin sesión creada |
| W10 | Más pedidos por IP que los permitidos (aun sin token) | 429 antes de validar el token |
| W11 | Valkey caído | los límites siguen, por instancia (buckets locales), con métrica y alerta; vuelve solo a Valkey |
| W12 | Un token de wallet en `/v1/terminals/**` o `/internal/**` | no da acceso: esas rutas siguen siendo solo mTLS |

## Realm (contra un Keycloak real, `tools/wallet-client`)
| Id | Caso | Resultado |
|---|---|---|
| K1 | Flujo completo PAR + PKCE + `private_key_jwt` + DPoP | access token DPoP de 5 min con `cnf.jkt`, `aud` `qr-service`, `wallet_id` y los scopes |
| K2 | Autorización sin PAR | rechazada |
| K3 | Token sin `code_verifier` o con otro | rechazado |
| K4 | Cliente sin `private_key_jwt` (secreto o ninguno) | rechazado |
| K5 | Pedido de token sin proof DPoP | rechazado |
| K6 | 5 contraseñas incorrectas | el usuario queda bloqueado temporalmente |

## Rate limiting (ADR 0034)
- Token bucket atómico en Valkey (script Lua): `ip` 60/min en `/v1/wallets/**`; `usuario` 10 creaciones/min y 60
  consultas/min. Configurable (`qr.wallet.*`).
- Respuesta 429 `{"error":"rate_limited"}` con `Retry-After`; métrica `switch_qr_rate_limited_total{scope}` y alerta.
- Valkey con TLS 1.3 y certificado de cliente (ADR 0018), usuario ACL propio de `qr-service` limitado a los
  comandos que usa.
