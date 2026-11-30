# Operación local: Compose, demo y CI

## Levantar todo

```bash
./scripts/dev-secrets.sh                              # deploy/compose/.env con secretos aleatorios (en .gitignore)
./scripts/dev-pki.sh                                  # deploy/compose/pki: CA y certificados mTLS (ADR 0018, en .gitignore)
./mvnw -DskipTests package && scripts/jars.sh       # los JAR que empaquetan las imágenes (target/jars)
docker buildx bake                                    # 7 imágenes (6 servicios + broker Kafka)
docker compose -f deploy/compose/compose.yaml up -d --wait
./scripts/demo.sh                                     # alta de 2 tarjetas de prueba + 3 retiros desde ATM00001
```

Grafana: <http://127.0.0.1:3000> (usuario `admin`, contraseña `GRAFANA_ADMIN_PASSWORD` de `deploy/compose/.env`),
carpeta **Mini Switch**. Ahí están las métricas (Prometheus), los logs (Loki, filtrables por `service_name`; con clic en
`trace.id` se abre la traza) y las trazas (Tempo).

| Servicio | Redes | Publicado en el host |
|---|---|---|
| acquirer-gateway | edge, cde, app, obs | `127.0.0.1:8583` (ISO 8583 de terminales) |
| token-vault | cde, pin, obs | `127.0.0.1:18091` (solo para `demo.sh`) |
| qr-service | public, app, qr, obs | `127.0.0.1:8092` (API de wallet con token DPoP y de terminales, M3) |
| keycloak | public | `127.0.0.1:8443` (realm `mini-switch` de la wallet, ADR 0019; sin consola de admin) |
| valkey | qr | — (rate limiting y jti de DPoP de qr-service, ADR 0034) |
| clearing-recon | app, recon, obs | `127.0.0.1:8093` (journals de terminal y corrida manual, M5) |
| issuer-authorizer | app, pin, obs | — |
| switch-router | app, obs | — |
| postgres-issuer / -vault / -qr / -recon | app+admin / cde / qr+admin / recon | `127.0.0.1:15432` y `15433` (solo para `demo.sh`) |
| kafka (KRaft, 1 nodo) | app | — |
| otel-collector, tempo, prometheus, loki, promtail | obs | — |
| grafana | obs | `127.0.0.1:3000` |

`cde`, `app`, `pin`, `qr` y `recon` son redes `internal` (sin salida). qr-service no esta en `cde` ni en `pin`: nunca ve un PAN. La red `pin` existe solo para issuer → vault
(`/v1/pin/verify`, ADR 0024): el router y la base del issuer no ven el vault.

Contenedores del switch: `read_only`, `cap_drop: ALL`, `no-new-privileges`, `/tmp` en tmpfs `noexec`, usuario 65532.
El único directorio escribible es `/var/lib/mini-switch` (volumen `gateway-saf`: journal durable del SAF).

## Muestreo de trazas

El collector hace *tail sampling*: guarda **todas** las trazas con error o de más de 300 ms, y el 10 % del resto. En la
demo, de 3 retiros en caliente suele aparecer 1 traza. Para ver todas en local, subir `sampling_percentage` en
`deploy/compose/otel/collector.yaml`. Las requests a `/actuator/**` (health checks, scrape) no generan trazas ni
métricas HTTP (`SwitchObservabilityAutoConfiguration`).

## Pipeline de verificación (ADR 0028)

`scripts/pipeline.sh tests sonar` corre solo esas etapas (el modo normal de trabajo); `scripts/pipeline.sh` corre
todas, como chequeo final antes de un merge (~1 h). Las etapas van **en paralelo** salvo sus dependencias reales: el
carril Maven (compilar, tests, sonar, fuzz) en fila, el de entorno (compilar, imagenes, dast) en fila, y el resto
suelto; faraday al final. La salida de cada etapa queda en `target/pipeline/etapa-<nombre>.log`.
`PIPELINE_SERIAL=1` corre una por vez. El paralelismo se adapta a la RAM que ve Docker (`PIPELINE_MEMORIA_GB` lo fuerza):
en una máquina chica corre más en serie en lugar de quedarse sin memoria. Reportes en `target/pipeline/`. Etapas: secretos (gitleaks), lean, tests
(`mvnw verify`, incluye el corpus de fuzzing como regresion), sast (Semgrep), sonar (quality gate propio), dependencias
(Trivy sobre POM y JAR), config (Trivy IaC), imagenes (bake + Trivy, tambien el broker Kafka), fuzz (Jazzer sobre el
8583, 2 min por objetivo), dast (Compose desde cero + demo + ZAP baseline + **ZAP activo** de las 7 combinaciones
API/identidad con su OpenAPI) y faraday (todos los reportes en un workspace por corrida).

SonarQube y Faraday se **apagan al terminar** su etapa (no consumen memoria en reposo; los datos quedan en sus
volumenes). Para revisarlos:

```bash
docker compose -f deploy/pipeline/compose.yaml --env-file deploy/pipeline/.env up -d sonarqube              # :9000
docker compose -f deploy/pipeline/compose.yaml --env-file deploy/pipeline/.env up -d faraday-server faraday-worker  # :5985
```

## Caos y carga (M4, ADR 0031)

Etapas aparte de la corrida completa (se piden por nombre; van después de `dast` porque usan el mismo Compose):

```bash
scripts/pipeline.sh caos      # Compose desde cero + deploy/compose/caos.yaml (Toxiproxy); C1-C7 con invariantes
scripts/pipeline.sh carga     # regresion (30 terminales a 15 TPS) + saturacion (50, solo reporta); invariantes I1-I6
CARGA_TPS=20 CARGA_SEGUNDOS=300 scripts/carga.sh    # a mano, con el Compose levantado
```

Reportes: `target/pipeline/caos.json`, `carga.json` (regresión) y `carga-saturacion.json` (TPS, p50/p95/p99, códigos,
RRN con 91). La carga pasa si los invariantes se cumplen (después de las dos fases) y los errores inesperados de la
**regresión**, que corre por debajo del techo medido, no superan el 0,1 %; la saturación solo reporta el techo contra
la meta (500 TPS, p99 < 300 ms) (decisión del humano). En esta máquina el techo lo pone el `fsync` del disco de Docker (61 ms): ver ADR 0033.

## Seguridad de datos y terminales (ADR 0018 etapa 3, ADR 0030)

- **Kafka**: certificado + SCRAM del mismo servicio (`KAFKA_SCRAM_*` en `deploy/compose/.env`). El broker es
  `mini-switch/kafka` (imagen oficial + `libs/kafka-spiffe-principal`).
- **Postgres**: certificado de base por rol (`pki/<servicio>/db/<rol>/`, CN == rol) + contrasena, `verify-full`.
- **CRL**: `pki/crl/crl.pem` (dos CA). `scripts/dev-pki.sh` lo re-firma (vale 7 dias); `--crl-only` solo eso.
- **Terminal sospechosa**: el detector la pone en cuarentena solo (alerta `TerminalQuarantined`). Operaciones
  (`svc/ops`, certificado `pki/ops`) la consulta y decide:

  ```bash
  # dentro de la red del Compose (curl de Windows no acepta certificados PEM): curlimages/curl con pki/ops montado
  GET  https://clearing-recon:8093/internal/v1/terminals/ATM00002              # estado y motivos (D1..D6, OPS)
  POST https://clearing-recon:8093/internal/v1/terminals/ATM00002/release      # falso positivo
  POST https://clearing-recon:8093/internal/v1/terminals/ATM00002/quarantine   # a mano
  ```

  Compromiso confirmado: `scripts/revoke-terminal.sh ATM00002` (irreversible; en <= 30 s ningun servidor la acepta y
  se cortan sus conexiones). Para que vuelva a operar: borrar `pki/ATM00002`, `scripts/dev-pki.sh` (certificado nuevo)
  y release. Un servicio: `scripts/revoke-terminal.sh --service <nombre>`.

## AWS en el emulador (M6, ADR 0035)

`scripts/aws.sh` (etapa `aws` del pipeline, ~2 min): aws-emulator 1.0.826 limpio en Docker
(`deploy/aws-emulator/Dockerfile`, telemetría apagada, solo `127.0.0.1`), `terraform apply` de `deploy/terraform`
(workspace `emulator`), un segundo `plan` que tiene que dar sin cambios, los certificados de ACM Private CA
(`scripts/aws-pki.sh`, en `target/aws/pki`) y los smoke tests:

| | Verifica |
|---|---|
| S1 | La KEK del vault envuelve y desenvuelve con el rol del vault; sin el rol, o con otro contexto de cifrado, KMS niega |
| S2 | El archivo de clearing (como el rol de la conciliación) queda en COMPLIANCE, con SHA-256 y SSE-KMS; el rol no lo lee y nadie borra la versión |
| S3 | Cada certificado tiene su identidad SPIFFE para `switch-tls` y el CRL de las dos CA es vigente |
| S4 | Los secretos de Secrets Manager existen (escritos write-only: no están en el estado) |

Al final `terraform destroy`: todo se borra salvo el bucket de clearing con versiones retenidas (COMPLIANCE), y eso
también se verifica. Terraform >= 1.11 en el `PATH` (en esta máquina `D:\terraform`, con la caché de providers en
`D:\terraform\plugin-cache`).

Para usar los adaptadores sin el script: `AWS_ENDPOINT_URL`, `AWS_CA_BUNDLE` y las credenciales del emulador, más
`VAULT_KMS_KEY_ALIAS` (token-vault), `RECON_CLEARING_BUCKET` (clearing-recon) y `QR_TRUSTED_PROXIES` (qr-service).

## Kubernetes (M6b, ADR 0036)

`scripts/k8s.sh` (etapa `k8s`, ~15 min): cluster kind limpio (`deploy/kind/cluster.yaml`: un nodo, Kubernetes 1.34
fijado por digest), las imágenes del switch importadas al nodo, los Secrets y ConfigMaps desde los mismos archivos que
el Compose (`deploy/compose/.env`, `pki/` sin las claves de las CA, `postgres/`, `kafka/`, `valkey/`, `keycloak/`),
`helm install --wait` del chart `deploy/helm/mini-switch` en un namespace con Pod Security `restricted` forzado, la
demo (`scripts/demo.sh` con `DEMO_K8S=1`) por los mismos puertos del Compose y la NetworkPolicy probada por la
negativa. Baja el Compose (usa sus puertos) y borra el cluster al final (`K8S_CONSERVAR=1` lo deja para mirarlo).
kind en `D:\kind`, Helm en `D:\Program Files\Helm`, kubectl el de Docker Desktop.

## CI

`.github/workflows/ci.yml` (para cuando el repo tenga remoto) y `scripts/ci.sh` (subconjunto del pipeline):

| Paso | Qué bloquea |
|---|---|
| gitleaks | cualquier secreto en el historial (en un worktree: en el árbol de trabajo). Config: `.gitleaks.toml` |
| Lean | `lake build` y la auditoría `#print axioms` sin `sorryAx` |
| `mvnw verify -Dlean.model.required=true` | unit, propiedades, Testcontainers, E2E, piso de cobertura, Java == Lean |
| Semgrep | `p/java`, `p/secrets`, `p/dockerfile` + reglas propias `.semgrep.yml` (invariantes 4 y 7) |
| Trivy | configuración (Dockerfile, Compose) y CVE HIGH/CRITICAL con fix en las 6 imágenes |

`scripts/ci.sh seguridad` corre solo gitleaks + Semgrep + Trivy config (un minuto).

Hallazgos aceptados, marcados en el código con `nosemgrep` y motivo: el socket plano del gateway y del simulador, que solo existe en el modo de desarrollo sin TLS (ADR 0018), y TDES/ECB de un bloque en el HSM mock (lo definen ISO 9564 formato 0 y el PVV de Visa).

## Problemas conocidos del entorno

- `otel/opentelemetry-collector-contrib:0.116.0` no arranca en este Docker Desktop (`exec /otelcol-contrib: no such
  file or directory`); se fijó `0.120.0`.
- `apache/kafka-native` no trae `/var/lib/kafka/data` con dueño `appuser`: el volumen quedaba de root. Se usa la imagen
  JVM `apache/kafka`.
