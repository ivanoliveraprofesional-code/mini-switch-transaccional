#!/usr/bin/env bash
# Compatibilidad: el pipeline completo es scripts/pipeline.sh (ADR 0028). Lo usa tambien .github/workflows/ci.yml.
#   scripts/ci.sh            # todas las etapas
#   scripts/ci.sh seguridad  # solo secretos, SAST y configuracion
set -euo pipefail
cd "$(dirname "$0")/.."
if [[ "${1:-}" == "seguridad" ]]; then
  exec bash scripts/pipeline.sh secretos sast config
fi
exec bash scripts/pipeline.sh "$@"
