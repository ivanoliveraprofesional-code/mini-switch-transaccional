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
   desarrollo (`switch.tls.enabled=false`). Kafka: certificado + SCRAM del MISMO servicio (principal SPIFFE,
   `libs/kafka-spiffe-principal`), ACL por servicio. Postgres: certificado de base por rol (CN == rol) + contrasena,
   `verify-full`, solo TLS 1.3 (JDBC con `PemSslSocketFactory`). CRL de las CA en todo servidor que verifica clientes,
   recargado sin reiniciar. Si se reemplaza la request factory de un `RestClient`, usar `SwitchTls.httpRequestFactory`
   o se pierde el mTLS. La wallet (sin certificado) se identifica con un access token del realm **ligado por DPoP**
   (ADR 0019): nunca aceptar un `Bearer` ni confiar en el `walletId` de la URL sin el `wallet_id` del token.
10. **Una terminal no ACTIVE no mueve dinero** (ADR 0030, teorema 9): en cuarentena (automatica, la levanta solo
   `svc/ops`) o revocada (humano, CRL, absorbente) el gateway corta y no rutea, y qr-service responde 403. El estado
   viaja por `terminal.status` (compactado) y se lee entero antes de aceptar terminales.

## Estructura
```
libs/switch-common     modelo canónico (AuthorizationRequest/Response), Pan/PanToken, Luhn, filtro de logs
libs/iso8583           perfil ISO 8583 sobre jPOS 2.1.10, framing 2 bytes, MAC, parsers
libs/payment-crypto    interfaces MacService / PinTranslator / KeyManager
libs/auth-api          contrato gRPC router→issuer (Authorize, Reverse) y topics Kafka
libs/switch-observability  auto-config de telemetría: OTLP, Prometheus :8081, baggage rrn, defaults
libs/switch-tls        mTLS (ADR 0018): material PEM, identidad SPIFFE por CA, allowlist gRPC, auto-config Spring
libs/switch-tls-testing  solo tests: PKI efímera (TestPki, CRL, certificados por rol) y Kafka/Postgres con TLS; nunca en scope compile
libs/kafka-spiffe-principal  principal builder del broker Kafka (corre DENTRO del broker; kafka-clients 4.3.0 provided, imagen endurecida)
libs/terminal-status   estado de terminales (ADR 0030): tablero + feed del topic compactado terminal.status
libs/switch-aws        clientes AWS (M6, ADR 0035): KMS y S3 con endpoint/region/CA configurables (aws-emulator)
services/hsm-mock      HSM simulado (AES-CMAC, ISO 9564 formato 0 con TDES) — didáctico
services/token-vault   única bóveda del PAN (envelope encryption, índice HMAC)
services/acquirer-gateway  TCP ISO 8583 → MAC → tokenizar → PIN → Kafka request/reply; origina 0420 (SAF)
services/switch-router     ruteo por BIN → gRPC al emisor con deadline; reenvía reversos con reintento
services/issuer-authorizer ledger encadenado por hash, holds, idempotencia, outbox
services/terminal-simulator ATM simulado
services/qr-service     QR de un solo uso (M3): maquina de estados (teorema 4), saga con el emisor, outbox
services/clearing-recon  clearing diario (M5): captura, cadena verificada y anclada, archivo, conciliacion tripartita
libs/ledger-core       ledger de doble entrada + cadena de hash (v1 congelada + 16 cadenas v2, raiz Merkle, ADR 0033)
tools/invariant-checker  invariantes de dinero I1-I6 (caos, carga)
tools/load-generator, tools/chaos-runner  carga ISO 8583 y escenarios de caos contra el Compose (ADR 0031)
tools/wallet-client    la wallet de prueba: FAPI 2.0 (PAR, PKCE, private_key_jwt, DPoP) contra Keycloak (ADR 0019)
tools/aws-ops          M6: certificados de ACM Private CA (clave local, solo el CSR a la CA) y smoke tests S1-S9
tools/pki-sync         M6b: sidecar de las tareas de ECS (certificado de la tarea + CRL de S3 a los archivos de switch-tls)
deploy/helm/mini-switch  M6b (ADR 0036): el switch en Kubernetes, traduccion del Compose (HelmComposeDriftTest)
deploy/terraform       M6 (ADR 0035/0036): toda la topologia AWS (red, SG por flujo, RDS, MSK, ECS, NLB/ALB), aws-emulator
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
scripts/pipeline.sh tests sonar                  # etapas sueltas: el modo normal de trabajo (ADR 0028)
scripts/pipeline.sh                              # todo, en paralelo salvo dependencias (chequeo final antes de un merge,
                                                #   ~1 h): secretos, lean, compilar, tests, sast, sonar, dependencias,
                                                #   config, imagenes, fuzz, dast (ZAP activo), faraday
./mvnw -DskipTests package && scripts/jars.sh && docker buildx bake   # imagenes: empaquetan el JAR, no compilan
scripts/revoke-terminal.sh <id>                  # revocacion humana de una terminal (o --service <nombre>)
scripts/aws.sh                                   # M6: aws-emulator limpio, terraform apply/plan/destroy y smoke
                                                #   (etapa aws del pipeline; terraform >= 1.11, aca en D:\terraform)
scripts/k8s.sh                                   # M6b: el switch en kind con Helm, demo y NetworkPolicy (etapa k8s)
scripts/pipeline.sh caos carga                   # M4 (aparte de la corrida completa): caos sobre el Compose con Toxiproxy
                                                #   (C1-C7) y carga con invariantes; scripts/caos.sh y scripts/carga.sh
```
Tests: `*Test`/`*Tests`/`*Properties` (surefire), `*IT` (failsafe, Testcontainers). `*FuzzTest` (Jazzer) corre su
corpus como regresion en `tests` y fuzzea en la etapa `fuzz`; un hallazgo nuevo queda en `src/test/resources/.../*Inputs`.

## Convenciones
- Java 21, Spring Boot 4.1 (ADR 0029: starters modulares, Jackson 3 `tools.jackson`), virtual threads. Dominio sin Spring (puertos/adaptadores), p. ej. `AuthorizationEngine`.
- Versiones fijadas en el POM raíz. jPOS 3.x requiere Java 24: se usa 2.1.10.
- Código y comentarios en español sin tildes en identificadores; nombres de tests descriptivos en español.
- Toda feature: spec en `docs/specs/` → tests de aceptación → implementación → entrada en `docs/agent-log.md`.
- Toda decisión de arquitectura nueva o cambio de una existente: ADR en `docs/adr/`.
- Si un cambio toca el núcleo (ledger, idempotencia, máquinas de estado), actualizar también el modelo Lean y los
  tests basados en modelo (`LeanModelProperties`): Java y Lean deben seguir coincidiendo.
- Mensajes de excepción nunca incluyen PAN, PIN, claves ni el contenido crudo de un mensaje.
- Un cliente de red nuevo en el camino de una autorización registra un `WarmUp` (`switch-observability`, sin efectos):
  el servicio no queda listo (readiness, HEALTHCHECK) hasta hacer sus primeros handshakes (spec preparacion-m4).

## Fuera de alcance por ahora
Descartado (decisión del humano, 2026-11-30): contracargos (fuera del switch), AWS real (todo contra aws-emulator y
kind), Renovate/Dependabot, demos grabadas y la métrica de código agente vs. humano. El pentest lo resuelve el humano
aparte. Terraform y Helm los escribe el agente (decisión del humano, 2026-11-29). La carga (22–26 TPS) está limitada
por I/O del disco (ADR 0033): no perseguir la meta de 500 TPS en esta máquina.
