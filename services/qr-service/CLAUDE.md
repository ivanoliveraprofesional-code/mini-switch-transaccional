# qr-service (M3)

Extracción y depósito con QR de un solo uso. Fuera del CDE: solo ve el token de la tarjeta virtual de la wallet.
Spec: `docs/specs/M3-qr.md`; ADR 0026.

- Núcleo: `domain/QrStateMachine` es 1:1 con `Switch.Qr.step` (`formal/Switch/Qr.lean`). Cambiar una transición rompe
  `QrLeanModelProperties` a propósito: cambiar las dos cosas juntas y volver a probar el teorema 4.
- Toda transición pasa por `QrService.apply`/`store.transition`: compare-and-set `WHERE state = :desde`. Nunca un
  `UPDATE` directo del estado. El trigger `qr_session_guard` impide salir de un estado final y tocar los datos atados
  al token (importe, wallet, tarjeta, vencimiento); el historial `qr_session_event` es append-only.
- Lo que mueve dinero después de decidir (reverso 0420, crédito 0220) va al outbox `qr_issuer_command` en la MISMA
  transacción que la transición; lo entrega `relay()` con backoff. No llamar al emisor dentro de una transacción.
- Sin confirmación no se libera ni se acredita (ADR 0026): `expireDue` solo toca CREATED/SCANNED.
- El crédito es por el importe **verificado** por la conciliación (`svc/clearing-recon` por mTLS, ADR 0018), nunca el
  declarado por la wallet ni el contado por la terminal.
- Ante el emisor: terminal ISO `QRSRV001`, STAN de `qr_stan_seq`, campo 42 = terminal real, sin PIN block.
- Nunca loguear el QR ni el token completos. Errores HTTP sin detalle (`{"error": "..."}`).
- Clave HMAC: `QR_TOKEN_KEY` (≥ 256 bits). Sin clave el servicio no arranca.
- Tests: `QrServiceTest` (Q1–Q12, en memoria), `QrLeanModelProperties` (Java == Lean), `EmvQrTokenTest`,
  `QrServiceIT` (Postgres con rol `qr_app`, gRPC falso), `e2e-tests/QrEndToEndIT` (emisor real).
- mTLS (ADR 0018): HTTPS con `client-auth: want`; `/v1/terminals/{id}/**` exige el certificado de esa terminal,
  `/internal/**` exige `svc/clearing-recon`. Al emisor va como `svc/qr-service`.
- Wallet (ADR 0019, `config/WalletSecurityConfiguration`): `/v1/wallets/**` es la unica cadena de Spring Security;
  access token del realm (JWKS por HTTPS, `iss` exacto, `aud` qr-service, `cnf.jkt`) + proof DPoP (Spring Security
  `dPoP`, mas el `jti` de un solo uso en Valkey), `wallet_id` == `{walletId}` y scope por operacion. `Bearer`: 401.
  Las demas rutas van por una segunda cadena que permite todo: su identidad es el certificado y la decide el
  controlador (no mover esa decision a Spring Security sin un ADR).
- Rate limiting (ADR 0034, `adapter/ratelimit`): por IP antes del token y por usuario (crear / consultar) despues; token
  bucket en Valkey (Lua) con respaldo local si no responde. Valkey no es de consistencia: nada de dinero ni de estado
  del QR ahi. Su health no cuenta para readiness.
- Tests: `QrServiceIT` W1-W12 con `WalletTokens` (emisor de prueba de `switch-tls-testing`) y Valkey con TLS; el realm
  real en `tools/wallet-client/KeycloakRealmIT` (K1-K6).
- ADR 0030: `/v1/terminals/{id}/**` tambien exige que la terminal este ACTIVE (`TerminalStatusBoard`, feed de
  `terminal.status`): en cuarentena 403 sin efecto, estado todavia desconocido 503. `qr.terminal-status-enabled=false`
  solo en tests sin Kafka (deja un WARN).
- OpenAPI solo en el puerto de management (`/actuator/openapi`, ADR 0028); en el de negocio, 404.
- Reverso parcial (spec `qr-reverso-parcial.md`): evento `PARTIALLY_DISPENSED` (AUTHORIZED → DISPENSED, sin estado
  nuevo) con `dispensed_minor`; el mismo comando `REVERSE` del outbox lleva el campo 95. El trigger ata
  `dispensed_minor` (rango, solo DISPENSED, no cambia). Tests P1-P11 en `QrServiceTest`/`QrServiceIT`.
- Detras del ALB (M6, ADR 0035): `adapter/web/TrustedProxyFilter` (solo `/v1/wallets/**`, antes de Spring Security).
  `X-Forwarded-For/Proto/Port` valen solo desde un CIDR de `qr.trusted-proxies` (vacio = ninguno): IP del rate limiting
  = la primera desde la derecha que no es proxy; `htu` del proof = URL publica. No usar
  `server.forward-headers-strategy` (Tomcat confia en todas las redes privadas). Tests: `TrustedProxyFilterTest` (A8),
  `QrServiceIT` m6_a9.
