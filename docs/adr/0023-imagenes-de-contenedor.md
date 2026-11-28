# ADR 0023 — Imágenes de contenedor: distroless + JRE jlink + AppCDS

**Estado:** Aceptado por el humano (2026-11-26).

## Contexto
Todos los servicios corren en contenedores (ECS Fargate en el diseño, §3.11). Requisitos: superficie de ataque mínima
(PCI DSS 2.2, CIS Docker, NIST SP 800-190), imágenes chicas y arranque rápido (escalado y recuperación).

## Decisión
Un único `Dockerfile` multi-etapa parametrizado por `SERVICE` (+ `docker-bake.hcl` para construir todos):
1. **Build** en `eclipse-temurin:21-jdk`, con caché de `~/.m2` (BuildKit) y contexto mínimo (`.dockerignore` deja
   solo POMs y `src/main`).
2. **JRE mínima con jlink**: módulos calculados con `jdeps` sobre la app y sus dependencias, más los que se cargan por
   reflexión (`jdk.crypto.ec`, `jdk.management`, `jdk.localedata`, ...).
3. **AppCDS**: corrida de entrenamiento (`spring.context.exit=onRefresh`) que genera el archivo de clases. Medido con
   el gateway: arranque en frío 3,4 s contra 4,7 s sin CDS (−26 %); lista para recibir tráfico en 1,3 s.
4. **Runtime `gcr.io/distroless/java-base-debian13:nonroot`** (debian12 hasta nov-2026: Trivy encontro brotli, expat, lcms2 y pcre2 sin parche en su ultimo digest): sin shell ni gestor de paquetes, usuario 65532,
   archivos de la app propiedad de root (la app no puede modificar su propio código). Funciona con `--read-only`,
   `--cap-drop=ALL` y `no-new-privileges` (verificado).
5. Imágenes base **fijadas por digest**; HEALTHCHECK con un programa Java mínimo (no hay curl) contra
   **readiness** (desde 2026-11-28: un servicio no está sano hasta terminar su warm-up, spec preparacion-m4), con
   `start-period` de 180 s y `start-interval` de 3 s.
6. **Sin heap dumps** ante OOM: un volcado del gateway o del vault tendría PAN en claro (PCI DSS 3.3).

## Alternativas descartadas
- *Imagen JRE completa (temurin:21-jre)*: ~+100 MB, con shell y apt.
- *Native image (GraalVM)*: arranque en ms, pero build lento, reflexión de jPOS/Spring/gRPC frágil y otro runtime
  distinto del de los tests.
- *Buildpacks*: menos control sobre la base y los flags de la JVM.

## Consecuencias
- El archivo CDS agrega ~49 MB a la imagen (comprimido en el registry pesa bastante menos).
- Sin shell no se puede hacer `docker exec ... sh`: para depurar se usa una imagen efímera de debug o `jcmd` desde un
  sidecar.
- Trivy escanea configuración e imágenes en CI (`scripts/ci.sh`). Pendiente: renovar los digests con Renovate o
  Dependabot cuando el repo tenga remoto.
