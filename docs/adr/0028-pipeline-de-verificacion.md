# ADR 0028 — Pipeline de verificación con un solo comando

**Estado:** Aceptado por el humano (2026-11-27): "tal cual; tiene que haber una forma de correr una etapa o ciertas
etapas, y la corrida completa queda para el chequeo final". Con las ampliaciones del mismo día (Sonar optimizado y
apagado al terminar, ZAP activo con APIs internas y OpenAPI, fuzzing del 8583 y gRPC). Pedido original: "todos estos
chequeos se deben poder lanzar con solo un comando".

## Contexto
Había tests unitarios, de propiedades, contra el modelo Lean, de integración y de punta a punta, más gitleaks,
semgrep y Trivy, pero repartidos entre `./mvnw verify`, `lake build` y `scripts/ci.sh`. Faltaban análisis de calidad
del código (SonarQube), un escaneo dinámico de la superficie expuesta y una vista consolidada de los hallazgos de
seguridad (Faraday). El repo no tiene remoto todavía: el pipeline tiene que correr completo en local.

## Decisión
`scripts/pipeline.sh` corre, en orden, once etapas con su propio criterio de corte. Corre todas aunque una falle
(para tener el reporte completo) y termina con error si alguna falló. `scripts/pipeline.sh <etapa...>` corre solo
algunas. Los reportes quedan en `target/pipeline/`.

| Etapa | Herramienta | Corta si |
|---|---|---|
| secretos | gitleaks (historial completo) | aparece un secreto |
| lean | `lake build` + `#print axioms` | no compila o algún teorema usa `sorryAx` |
| tests | `./mvnw verify -Dlean.model.required=true` | falla un test (unitario, propiedad, Java vs Lean, IT, E2E) o un piso de cobertura |
| sast | semgrep (reglas públicas + `.semgrep.yml`) | hay hallazgos |
| sonar | SonarQube Community + quality gate `mini-switch` | el gate falla (ver abajo) |
| dependencias | Trivy fs (SCA) | vulnerabilidad HIGH/CRITICAL con fix |
| config | Trivy config (Dockerfile, Compose) | mala configuración HIGH/CRITICAL |
| imagenes | `docker buildx bake` + Trivy image | vulnerabilidad HIGH/CRITICAL con fix |
| fuzz | Jazzer (guiado por cobertura) sobre el parser 8583 y el procesador del gateway | un crash, un cuelgue o una invariante violada |
| dast | Compose desde cero + demo + OWASP ZAP (pasivo y **activo**) contra **todas** las APIs HTTP, con OpenAPI y certificado de cliente | el demo no aprueba o una alerta de riesgo medio o alto, o una regla FAIL de `zap-baseline.conf` |
| faraday | Faraday Community | no se pueden subir los reportes |

- **Quality gate propio sobre todo el código**, no solo el nuevo: A en confiabilidad, seguridad y mantenibilidad,
  100 % de hotspots revisados, cobertura ≥ 80 % y duplicación ≤ 3 %. El gate por defecto de Sonar solo mira el
  código nuevo, y en un repo sin historial de análisis eso no exige nada.
- **DAST sobre la superficie HTTP pública** (API de qr-service). ZAP baseline es pasivo, no destructivo. El resto de
  los puertos HTTP exige certificado de cliente; el 8583 es ISO 8583, no HTTP.
- **Faraday consolida**; no decide. Cada etapa ya corta con su herramienta; Faraday junta gitleaks, semgrep, Trivy y
  ZAP en un workspace por corrida para revisar y hacer seguimiento de los hallazgos.
- **Las herramientas viven aparte** (`deploy/pipeline/compose.yaml`), con secretos propios (`deploy/pipeline/.env`) y
  las UIs solo en `127.0.0.1`. Todas son open source y gratuitas; versiones fijadas.

### Ampliaciones (2026-11-27)
- **Etapas sueltas**: `scripts/pipeline.sh <etapa...>` es el modo normal de trabajo; la corrida completa se deja para
  el chequeo final antes de un merge.
- **SonarQube liviano y apagado al terminar.** Heaps fijos por proceso (web 512 MB, motor de análisis 512 MB,
  Elasticsearch 768 MB; tope del contenedor 2 GB, antes 3) y la etapa **baja Sonar al terminar** (y la de Faraday
  a Faraday): en reposo no consumen memoria; los datos quedan en sus volúmenes. Menos que esos heaps vuelve inestable
  al Elasticsearch embebido.
- **ZAP activo y sobre todas las APIs.** Además del baseline pasivo, un escaneo **activo** (inyecciones, path
  traversal, etc.) contra el entorno del pipeline, que es descartable. ZAP usa el **certificado de cliente** de la
  identidad que cada API permite (ADR 0018): la API pública de la wallet sin certificado; las de terminal con
  `terminal/ATM00001`; las internas de qr-service con `svc/clearing-recon`; las de la conciliación con `svc/ops`; la
  bóveda con `svc/acquirer-gateway`. Cada API publica su **OpenAPI** (springdoc) en el puerto de **management**
  (8081, red interna; no en el puerto de negocio): ZAP importa la definición y ataca todos los endpoints en lugar de
  adivinarlos rastreando.
- **Lo que ZAP no cubre.** El 8583 no es HTTP: **fuzzing guiado por cobertura** (Jazzer) del framing, el parser y el
  procesador del gateway, con invariantes (nunca una excepción no controlada, nunca un mensaje de error con datos del
  mensaje, nunca una aprobación sin MAC válido). Los corpus encontrados quedan como **tests de regresión** en la
  etapa tests. gRPC: tests de propiedades con mensajes al azar o malformados contra el servidor real con mTLS
  (`INVALID_ARGUMENT` sin efecto), límite de tamaño de mensaje, deadline y reflexión deshabilitada; la allowlist ya
  está cubierta (ADR 0018, V3).

### Ampliaciones (2026-11-28): tiempo de la corrida completa
Medido en esta máquina (16 CPU, 31 GB para Docker, disco mecánico) la corrida en serie tardaba ~2,5 h: DAST 80 min
(los 7 escaneos activos en fila: 63 min), imágenes 20 min (siete Maven en paralelo **dentro** de Docker), tests ~25
min y el resto en fila aunque no dependa de nada. El humano pidió bajarlo y preguntó por qué no correr todas las
pruebas en paralelo. Decisión:
- **Todo en paralelo salvo las dependencias reales.** Son pruebas sin efecto entre sí; lo único que obliga a esperar:
  - *Maven sobre el mismo árbol*: `compilar → tests → sonar → fuzz` van en fila (dos builds sobre el mismo `target/`
    se pisan clases y reportes; Sonar necesita la cobertura de tests).
  - *Datos*: `imagenes` necesita los JAR de `compilar`, `dast` las imágenes, `dependencias` los JAR; `faraday` todos
    los reportes. `tests` espera a `lean` (Java == Lean usa su ejecutable).
  - Quedan dos carriles largos en paralelo (Maven y entorno) más las etapas sueltas.
- **Las imágenes no compilan**: empaquetan el JAR de la etapa `compilar` (`target/jars`, contexto `jars` del bake),
  que es además el mismo binario que pasó los tests. Trivy baja su base una vez y escanea las 7 imágenes en paralelo.
- **Los 7 escaneos activos de ZAP en paralelo** (un contenedor cada uno).
- **Adaptativo a la máquina** (el pipeline va a pasar a una máquina con muchos menos recursos y Docker queda en un
  disco mecánico: hay que ganar por software). Cada etapa tiene un peso en GB y arranca solo si entra en el
  presupuesto (RAM de Docker − 2 GB); los ZAP, los Trivy y los builds de imágenes simultáneos también se acotan por la
  RAM. Cada ZAP con heap fijo (768 MB): con cgroup v2 `zap.sh` no ve el límite del contenedor y tomaba 1/4 de la RAM
  del host por instancia.
- **Evitar trabajo antes que paralelizar.** JAR reproducibles (`project.build.outputTimestamp`): un servicio sin cambios
  sale entero del caché de Docker (jlink y AppCDS incluidos). La imagen de Kafka solo se reconstruye si cambia el POM
  raíz o una vez por semana (parches de Alpine, `APK_SEMANA`). `compilar` usa `-T 1C`. Sonar se levanta al empezar
  (si hay RAM) y está listo cuando terminan los tests. Las imágenes locales van sin SBOM ni provenance
  (`PIPELINE_ATTEST=1` las agrega; CI siempre): son descartables y la SBOM es I/O pura.
- Resultado esperado: ~1 h. Lo que queda es el carril más largo (Compose desde cero + ZAP, o tests E2E + Sonar).
  `PIPELINE_SERIAL=1` vuelve a una etapa por vez para aislar un problema de recursos (p. ej. un test con deadline
  que falla solo con la máquina cargada).

## Alternativas descartadas
- *GitHub Actions como única vía*: no hay remoto. El workflow existente puede llamar al mismo script cuando lo haya.
- *SonarCloud*: requiere publicar el código. SonarQube Community corre local.
- *OWASP Dependency-Check*: descarga toda la NVD en cada máquina; Trivy cubre las dependencias Maven con su base.
- *DefectDojo en lugar de Faraday*: equivalente; el humano pidió Faraday y la edición Community es gratuita.

## Consecuencias
- Una corrida completa tarda ~1 h (dos carriles en paralelo); para el trabajo diario, etapas sueltas.
- En paralelo la máquina va cargada: un test sensible al tiempo puede fallar solo así. Se corrige el test (o el
  timeout), no se vuelve a la corrida en serie.
- SonarQube pide hasta 2 GB de RAM mientras corre y nada cuando no (se apaga al terminar su etapa).
- El escaneo activo y el fuzzing alargan la corrida completa; por eso las etapas sueltas son el modo normal.
- `scripts/ci.sh` queda como atajo de compatibilidad que delega en el pipeline.
