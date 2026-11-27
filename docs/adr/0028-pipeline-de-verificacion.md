# ADR 0028 — Pipeline de verificación con un solo comando

**Estado:** Propuesto (borrador del agente, 2026-11-26). Pedido del humano: "todos estos chequeos se deben poder
lanzar con solo un comando".

## Contexto
Había tests unitarios, de propiedades, contra el modelo Lean, de integración y de punta a punta, más gitleaks,
semgrep y Trivy, pero repartidos entre `./mvnw verify`, `lake build` y `scripts/ci.sh`. Faltaban análisis de calidad
del código (SonarQube), un escaneo dinámico de la superficie expuesta y una vista consolidada de los hallazgos de
seguridad (Faraday). El repo no tiene remoto todavía: el pipeline tiene que correr completo en local.

## Decisión
`scripts/pipeline.sh` corre, en orden, diez etapas con su propio criterio de corte. Corre todas aunque una falle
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
| dast | Compose desde cero + demo + OWASP ZAP baseline | el demo no aprueba o una regla FAIL de `zap-baseline.conf` |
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

## Alternativas descartadas
- *GitHub Actions como única vía*: no hay remoto. El workflow existente puede llamar al mismo script cuando lo haya.
- *SonarCloud*: requiere publicar el código. SonarQube Community corre local.
- *OWASP Dependency-Check*: descarga toda la NVD en cada máquina; Trivy cubre las dependencias Maven con su base.
- *DefectDojo en lugar de Faraday*: equivalente; el humano pidió Faraday y la edición Community es gratuita.

## Consecuencias
- Una corrida completa tarda (tests E2E, imágenes, Compose desde cero): se pueden correr etapas sueltas.
- SonarQube pide ~2–3 GB de RAM mientras corre.
- `scripts/ci.sh` queda como atajo de compatibilidad que delega en el pipeline.
