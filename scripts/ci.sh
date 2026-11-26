#!/usr/bin/env bash
# El mismo pipeline que .github/workflows/ci.yml, en local (el repo todavia no tiene remoto).
#   scripts/ci.sh            # todo
#   scripts/ci.sh seguridad  # solo gitleaks + semgrep + trivy config
# Requiere Docker, JDK 21 y elan (lake) en el PATH.
set -euo pipefail
cd "$(dirname "$0")/.."
paso() { printf '\n==> %s\n' "$*"; }
export MSYS_NO_PATHCONV=1   # Git Bash en Windows: no reescribir rutas de los -v de docker

seguridad() {
  if [[ -d .git ]]; then
    paso "gitleaks (historial completo)"
    docker run --rm -v "$PWD:/repo" zricethezav/gitleaks:v8.24.0 git /repo --redact --exit-code 1
  else
    # Worktree: .git es un archivo que apunta fuera del montaje. Se escanea el arbol de trabajo (el historial lo
    # cubre la corrida desde el checkout principal y el CI). .env y target/ quedan fuera: no se commitean.
    paso "gitleaks (arbol de trabajo; worktree)"
    docker run --rm -v "$PWD:/repo" zricethezav/gitleaks:v8.24.0 dir /repo --redact --exit-code 1 \
      --config /repo/.gitleaks.toml
  fi
  paso "semgrep (SAST + reglas propias)"
  docker run --rm -v "$PWD:/src" semgrep/semgrep:1.110.0 semgrep scan --error --metrics=off \
    --config p/java --config p/secrets --config p/dockerfile --config .semgrep.yml \
    --exclude '**/target/**' --exclude 'formal/**'
  paso "trivy config (Dockerfile y Compose)"
  docker run --rm -v "$PWD:/src" aquasec/trivy:0.59.1 config --exit-code 1 --severity HIGH,CRITICAL /src
}

if [[ "${1:-}" == "seguridad" ]]; then
  seguridad
  exit 0
fi

seguridad
paso "Lean: lake build + auditoria de axiomas"
(cd formal && lake build && lake env lean Switch.lean 2>&1 | tee /tmp/axioms.txt && ! grep -q sorryAx /tmp/axioms.txt)
paso "mvnw verify (modelo Lean obligatorio)"
./mvnw -B -ntp verify -Dlean.model.required=true
paso "imagenes + trivy"
docker buildx bake
for s in acquirer-gateway switch-router issuer-authorizer token-vault qr-service clearing-recon; do
  docker run --rm -v /var/run/docker.sock:/var/run/docker.sock aquasec/trivy:0.59.1 image \
    --exit-code 1 --severity HIGH,CRITICAL --ignore-unfixed "mini-switch/$s:0.1.0-SNAPSHOT"
done
paso "CI local OK"
