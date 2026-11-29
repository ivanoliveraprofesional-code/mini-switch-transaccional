# ADR 0034 — Rate limiting de la wallet en la aplicación, con Valkey

**Estado:** Aceptado (2026-11-29). El diseño (`arquitectura-punta-a-punta.md` §3.9, §3.12 y §7.8) pedía rate limiting
por IP y por usuario en la aplicación, con Redis, no en un WAF; el agente propuso **Valkey en lugar de Redis** y el
humano lo aceptó ("está bien, usá Valkey"), igual que el resto de los detalles. Spec:
`docs/specs/wallet-fapi-rate-limit.md`.

## Contexto
La API de la wallet es pública: flooding de creación de QR (cada uno reserva un token de un solo uso y puede terminar
en una autorización al emisor) y abuso de un token válido. Con más de una instancia de `qr-service` un límite en
memoria se multiplica por la cantidad de instancias.

## Decisión
1. **Token bucket atómico en Valkey** (script Lua: lee, recarga por tiempo transcurrido, descuenta y fija TTL en una
   operación). Valkey es el fork de Redis con licencia BSD (Redis dejó de ser open source desde 7.4), mismo protocolo
   y mismo cliente.
2. Dos niveles: **por IP** sobre todo `/v1/wallets/**`, antes de validar el token (lo barato primero); **por usuario**
   (`sub` del token), después, con buckets separados para crear QR y para consultar. Valores en `qr.wallet.*` (`ip-per-minute`, `create-per-minute`, `read-per-minute`).
3. Excedido: **429** `{"error":"rate_limited"}` con `Retry-After`, sin efecto; métrica `switch_qr_rate_limited_total{scope}`.
4. **Valkey caído: buckets locales por instancia** (los límites siguen, menos estrictos con varias instancias),
   métrica `switch_qr_rate_limit_backend` (1 = Valkey, 0 = local) y alerta. No es un componente de consistencia: nunca bloquea dinero ni
   decide un QR (eso sigue en Postgres, compare-and-set). Lo mismo para el `jti` de los proofs DPoP (ADR 0019).
5. Valkey con **TLS 1.3 y certificado de cliente** de la PKI local (ADR 0018), usuario ACL `qr-service` con
   contraseña y solo los comandos que usa; sin persistencia (todo es de vida corta).

## Alternativas descartadas
- *En Postgres*: una escritura con `fsync` por pedido (61 ms en este disco, M4); justo lo que no hay que gastar ante
  un flooding.
- *En memoria solamente*: el límite real sería N × el configurado con N instancias, y un reinicio lo borra.
- *WAF/ALB*: no conoce al usuario del token; el diseño lo descarta (§3.12).

## Consecuencias
- Un contenedor más (Valkey, ~10 MB).
- La IP sale de la conexión: detrás del ALB (M6) hay que tomar `X-Forwarded-For` solo del balanceador de confianza.
