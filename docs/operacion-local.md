# Operación local: Compose, demo y CI

## Levantar todo

```bash
./scripts/dev-secrets.sh                              # deploy/compose/.env con secretos aleatorios (en .gitignore)
./scripts/dev-pki.sh                                  # deploy/compose/pki: CA y certificados mTLS (ADR 0018, en .gitignore)
docker buildx bake                                    # 6 imágenes (Dockerfile + docker-bake.hcl)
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
| qr-service | public, app, qr, obs | `127.0.0.1:8092` (API de wallet y terminales, M3) |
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

`scripts/pipeline.sh` corre las diez etapas con un solo comando y deja los reportes en `target/pipeline/`;
`scripts/pipeline.sh tests sonar` corre solo esas. Etapas: secretos (gitleaks), lean, tests (`mvnw verify`), sast
(Semgrep), sonar (SonarQube con quality gate propio), dependencias (Trivy sobre los POM y sobre los JAR construidos),
config (Trivy IaC), imagenes (bake + Trivy), dast (Compose desde cero + demo + ZAP baseline) y faraday (sube todos los
reportes al workspace `mini-switch`). SonarQube (<http://127.0.0.1:9000>) y Faraday (<http://127.0.0.1:5985>, usuario
`faraday`, contraseña `FARADAY_PASSWORD` de `deploy/pipeline/.env`) viven en `deploy/pipeline/compose.yaml`.

TLS de datos: Kafka escucha solo SSL (TLS 1.3, certificado de cliente obligatorio, ACL por servicio con el CN del
certificado) y cada Postgres rechaza conexiones sin TLS (`hostnossl reject`); los servicios se conectan con
`sslmode=verify-full` contra la CA de servicios.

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
