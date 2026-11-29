# ADR 0019 — FAPI 2.0 con DPoP para la API de la wallet

**Estado:** Aceptado (2026-11-29). El diseño (`arquitectura-punta-a-punta.md` §7.8) pedía OAuth 2.1 / OIDC con perfil
FAPI 2.0, PKCE, tokens de 5 minutos ligados al cliente con DPoP y Keycloak local en Compose; el humano aceptó los
detalles del agente: Keycloak con base en memoria (H2) en desarrollo y **Postgres en M6**, y Keycloak fuera del DAST
(producto de terceros; su configuración la prueban K1–K6). Spec: `docs/specs/wallet-fapi-rate-limit.md`. Completa ADR 0018
(la wallet era la única superficie sin autenticación fuerte).

## Contexto
La wallet llega por red pública y no tiene certificado de cliente: hasta ahora `/v1/wallets/{walletId}/**` confiaba
en el `walletId` de la URL. Cualquiera que lo conociera podía crear extracciones a nombre de otra wallet (BOLA). Los
bearer tokens comunes no alcanzan para una API que mueve dinero: un token filtrado (log, proxy, malware) se reusa.

## Decisión
1. **Emisor de identidad: Keycloak 26.8** (realm `mini-switch`, importado al arrancar), con la política de cliente
   **FAPI 2.0 Security Profile + DPoP** que trae Keycloak: authorization code con **PAR**, **PKCE S256**,
   **`private_key_jwt`**, tokens **DPoP**, `iss` en la respuesta (RFC 9207). Es un producto mantenido y probado contra
   la suite de conformidad de FAPI: escribir un servidor de autorización propio sería código de seguridad crítico
   sin ese respaldo. Corre con HTTPS de la PKI local; la consola de administración no se publica.
2. **Access token de 5 min**, audiencia `qr-service`, claims `wallet_id` y `scope`. Sin refresh tokens en la wallet de
   prueba.
3. **`qr-service` como resource server** (Spring Security 7, sin Spring en el dominio):
   - Valida firma (JWKS del realm por HTTPS interno), `iss` exacto (el público del realm), `aud`, `exp` y que el
     token esté ligado por DPoP (`cnf.jkt`). Un token presentado como `Bearer` se rechaza.
   - Valida el proof DPoP: firma con la clave de `cnf.jkt`, `htm`/`htu` del pedido, `ath` del token, `iat` reciente
     y **`jti` de un solo uso compartido entre instancias** (Valkey, ADR 0034; si Valkey no responde, por instancia).
   - Autoriza: `wallet_id` del token == `{walletId}` de la URL, y el scope de la operación (`qr:withdraw`,
     `qr:deposit`, `qr:read`). Fallo: 403 sin efecto.
4. **Las rutas de terminales e internas no cambian** (mTLS, ADR 0018): un token de wallet no da acceso ahí.
5. **`tools/wallet-client`**: la wallet de prueba, con el flujo completo (PAR, PKCE, `private_key_jwt`, DPoP). La
   usan la demo y los tests del realm contra un Keycloak real.

## Alternativas descartadas
- *Servidor de autorización propio (Spring Authorization Server)*: menos memoria, pero el perfil FAPI 2.0 completo
  queda a cargo del proyecto; Keycloak lo trae como política y certificado.
- *mTLS de cliente para la wallet (certificate-bound tokens, RFC 8705)*: FAPI 2.0 lo admite, pero exige emitir y
  rotar un certificado por dispositivo; DPoP liga el token a una clave que la app genera sola.
- *Tokens opacos con introspección*: un viaje al emisor por pedido; el JWT se valida local con la clave pública.

## Consecuencias
- Un contenedor más en el Compose (Keycloak, ~600 MB): el presupuesto de memoria del pipeline lo cuenta.
- M6: Keycloak sobre Postgres (hoy H2 en tmpfs, el realm se reimporta en cada arranque).
- ZAP no ataca Keycloak; la etapa dast ataca la API de la wallet sin token (y con el límite por IP alto, ADR 0034).
- La demo y los e2e obtienen tokens: la demo por el flujo real; los e2e con un emisor de prueba (clave efímera) para
  no depender de Keycloak, que se prueba aparte (K1–K6).
- El `htu` del proof es la URL que ve `qr-service`: detrás de un balanceador (M6) hay que fijar la URL pública.
