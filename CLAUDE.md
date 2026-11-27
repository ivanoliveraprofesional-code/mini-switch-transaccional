# CLAUDE.md — Mini Switch Transaccional

Switch de pagos simplificado (ISO 8583, ledger de doble entrada, idempotencia) construido con agentes bajo
diseño y revisión humana. Diseño: `proyecto-mini-switch-transaccional.md`; arquitectura y seguridad:
`arquitectura-punta-a-punta.md`.

## Regla de oro
Todo desde cero. Solo estándares públicos (ISO 8583, ISO 9564, ISO 9797, ANSI X9.24, EMVCo QR, PCI DSS).
Nada de código, configuraciones, nombres internos ni especificaciones de ningún empleador.

## Invariantes que NUNCA se pueden romper
1. **Doble entrada balanceada**: todo journal suma 0 (Java `Journal`, trigger diferido en Postgres, teorema Lean 1).
2. **Ledger append-only**: nunca `UPDATE`/`DELETE` de asientos; el saldo es una proyección. Corregir = nuevo journal.
3. **Idempotencia**: un mensaje con la misma clave `(terminal_id, stan, fecha_local, mti_base)` no genera dos efectos;
   misma clave + distinta huella = 94 sin efecto (teorema 2).
4. **PAN nunca fuera del CDE ni en logs**: solo `acquirer-gateway`, `token-vault` y `hsm-mock` ven `Pan`. Fuera del
   CDE solo `PanToken`. Nunca loguear un `ISOMsg` (`dump()`/`toString()` incluyen el PAN). Los logs pasan por
   `pan-safe-logback.xml`, pero el filtro es la última defensa, no la primera.
5. **MAC inválido ⇒ sin efecto** (teorema 7). El gateway verifica antes de tokenizar o rutear.
6. **Sin claves en claro** en código, config o logs: operar por `KeyAlias`. `DevKeys` es solo dev/test.
7. **Dinero en `long` de unidades menores**, nunca punto flotante; sumas con `Math.addExact`.
8. **Solo el gateway origina reversos** (ADR 0007). Timeouts: terminal 30 s > gateway 12 s > router 10 s > issuer 8 s.
9. **Identidad por mTLS, nunca por un header** (ADR 0018): la identidad sale del SAN URI SPIFFE del certificado y solo
   vale si la firmó la CA de su tipo (servicios o terminales). Cada servidor aplica su allowlist (denegar por
   defecto). TLS falla cerrado: sin material el servicio no arranca. `X-Caller` solo existe en el modo inseguro de
   desarrollo (`switch.tls.enabled=false`). Kafka (ACL por servicio, CN = nombre) y Postgres (`sslmode=verify-full`, solo TLS 1.3) tambien van con TLS. Si se reemplaza la request factory de un `RestClient`, usar
   `SwitchTls.httpRequestFactory` o se pierde el mTLS.

## Estructura
```
libs/switch-common     modelo canónico (AuthorizationRequest/Response), Pan/PanToken, Luhn, filtro de logs
libs/iso8583           perfil ISO 8583 sobre jPOS 2.1.10, framing 2 bytes, MAC, parsers
libs/payment-crypto    interfaces MacService / PinTranslator / KeyManager
libs/auth-api          contrato gRPC router→issuer (Authorize, Reverse) y topics Kafka
libs/switch-observability  auto-config de telemetría: OTLP, Prometheus :8081, baggage rrn, defaults
libs/switch-tls        mTLS (ADR 0018): material PEM, identidad SPIFFE por CA, allowlist gRPC, auto-config Spring
libs/switch-tls-testing  solo tests: PKI efímera (TestPki); nunca en scope compile
services/hsm-mock      HSM simulado (AES-CMAC, ISO 9564 formato 0 con TDES) — didáctico
services/token-vault   única bóveda del PAN (envelope encryption, índice HMAC)
services/acquirer-gateway  TCP ISO 8583 → MAC → tokenizar → PIN → Kafka request/reply; origina 0420 (SAF)
services/switch-router     ruteo por BIN → gRPC al emisor con deadline; reenvía reversos con reintento
services/issuer-authorizer ledger encadenado por hash, holds, idempotencia, outbox
services/terminal-simulator ATM simulado
services/qr-service     QR de un solo uso (M3): maquina de estados (teorema 4), saga con el emisor, outbox
services/clearing-recon  clearing diario (M5): captura, cadena verificada y anclada, archivo, conciliacion tripartita
libs/ledger-core       ledger de doble entrada + cadena de hash (formato v1): lo escribe el emisor, lo verifica el recon
formal/                modelo Lean 4 + teoremas + ejecutable para tests basados en modelo
e2e-tests/             tests de punta a punta (Kafka + 2 Postgres reales) y cobertura agregada
observability/         dashboard Grafana (generado) y alertas Prometheus
Dockerfile, docker-bake.hcl  imagen distroless + jlink + AppCDS por servicio
docs/                  specs, ADRs, diagramas, observabilidad, agent-log
```

## Comandos
```bash
./mvnw verify                                   # todo: unit + propiedades + integración (Docker para Testcontainers)
./mvnw -pl services/issuer-authorizer -am verify  # un módulo y sus dependencias
./mvnw verify -Dlean.model.required=true        # exige el modelo Lean (CI)
cd formal && lake build                         # teoremas + ejecutable switch-model; #print axioms sin sorryAx
scripts/pipeline.sh                              # todo el pipeline (ADR 0028): secretos, lean, tests, sast, sonar,
                                                #   dependencias, config, imagenes, dast, faraday; o solo algunas etapas
```
Tests: `*Test`/`*Tests`/`*Properties` (surefire), `*IT` (failsafe, Testcontainers).

## Convenciones
- Java 21, Spring Boot 4.1 (ADR 0029: starters modulares, Jackson 3 `tools.jackson`), virtual threads. Dominio sin Spring (puertos/adaptadores), p. ej. `AuthorizationEngine`.
- Versiones fijadas en el POM raíz. jPOS 3.x requiere Java 24: se usa 2.1.10.
- Código y comentarios en español sin tildes en identificadores; nombres de tests descriptivos en español.
- Toda feature: spec en `docs/specs/` → tests de aceptación → implementación → entrada en `docs/agent-log.md`.
- Toda decisión de arquitectura nueva o cambio de una existente: ADR en `docs/adr/`.
- Si un cambio toca el núcleo (ledger, idempotencia, máquinas de estado), actualizar también el modelo Lean y los
  tests basados en modelo (`LeanModelProperties`): Java y Lean deben seguir coincidiendo.
- Mensajes de excepción nunca incluyen PAN, PIN, claves ni el contenido crudo de un mensaje.

## Fuera de alcance por ahora
Terraform y Helm: los arma el humano. OAuth/FAPI de la wallet,
reverso parcial de una extraccion QR, contracargos (fuera del switch), M4 (chaos tests; la observabilidad ya esta) y
M6 (Terraform en aws-emulator + pentest).
