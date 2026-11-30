#!/usr/bin/env bash
# Pipeline de verificacion completo del switch (ADR 0028). Un solo comando:
#
#   scripts/pipeline.sh                    # todas las etapas (chequeo final antes de un merge)
#   scripts/pipeline.sh tests sonar        # solo esas etapas (el modo normal de trabajo)
#   scripts/pipeline.sh --lista            # etapas disponibles
#   PIPELINE_SERIAL=1 scripts/pipeline.sh  # una etapa por vez (para aislar un problema de recursos)
#
# Recursos (se adapta solo a la maquina; ADR 0028): cada etapa tiene un peso aproximado en GB de RAM y solo arranca si
# entra en el presupuesto (RAM de Docker - 2 GB); los ZAP, los Trivy y los builds de imagenes en paralelo tambien se
# acotan por la RAM. En una maquina chica el pipeline se vuelve mas serial, no se queda sin memoria.
#   PIPELINE_MEMORIA_GB=8   forzar el presupuesto (por defecto: la RAM que ve Docker)
#   PIPELINE_ATTEST=1       imagenes con SBOM y provenance (CI siempre; en local no: son imagenes descartables
#                           del pipeline y la SBOM se genera escaneando cada imagen, I/O pura en un disco lento)
#
# Las etapas corren EN PARALELO salvo sus dependencias reales (ADR 0028), en tres carriles:
#   maven:    compilar -> tests -> sonar -> fuzz      (comparten target/: Maven no admite dos builds sobre el mismo arbol)
#   entorno:  compilar -> imagenes -> dast             (los JAR de compilar; el Compose con las imagenes nuevas)
#   sueltas:  secretos, lean, sast, config; dependencias despues de compilar
#   faraday al final (consolida los reportes de todas). tests espera a lean (Java == Lean usa su ejecutable).
# Una etapa cuya entrada fallo (p. ej. dast sin imagenes) queda OMITIDA y cuenta como falla. La salida de cada etapa
# va a target/pipeline/etapa-<nombre>.log y se imprime entera al terminar, sin mezclarse con las demas.
#
# Etapas (cada una con su propio criterio de corte; el pipeline corre todas y falla si alguna fallo):
#   compilar      ./mvnw install -DskipTests de todo el reactor + scripts/jars.sh (entrada de imagenes, dast y
#                 dependencias); se agrega sola si se pide una etapa que la necesita
#   secretos      gitleaks sobre todo el historial
#   lean          lake build + auditoria de axiomas (ningun teorema con sorryAx)
#   tests         ./mvnw verify: unitarios, propiedades, Java == Lean, integracion, punta a punta (regresion) y
#                 pisos de cobertura por modulo
#   sast          semgrep (reglas publicas + reglas propias de invariantes)
#   sonar         SonarQube: bugs, vulnerabilidades, hotspots, code smells, duplicacion y cobertura con quality gate
#   dependencias  trivy: vulnerabilidades conocidas de las dependencias (SCA)
#   config        trivy: Dockerfile y Compose (IaC)
#   imagenes      construccion de las imagenes (servicios y broker Kafka) + trivy sobre cada una
#   fuzz          Jazzer (guiado por cobertura) sobre el framing, el parser ISO 8583 y el procesador del gateway
#   dast          entorno Compose desde cero, demo de humo, OWASP ZAP baseline (pasivo) y escaneo ACTIVO de todas las
#                 APIs HTTP con su OpenAPI y el certificado de cliente de la identidad que cada una permite
#   aws           M6 (ADR 0035): aws-emulator limpio, terraform apply + plan sin cambios, certificados de ACM Private
#                 CA y smoke tests S1-S4 con los adaptadores de los servicios, terraform destroy (scripts/aws.sh)
#   k8s           M6b (ADR 0036): el switch completo en kind con Helm (Pod Security restricted), la demo y una
#                 NetworkPolicy probada por la negativa (scripts/k8s.sh); usa los puertos del Compose: va despues
#   faraday       consolida los reportes de todas las etapas en un workspace de Faraday por corrida
#
# Etapas APARTE (spec M4, ADR 0031): no entran en la corrida completa; se piden por nombre, p. ej.
# scripts/pipeline.sh imagenes dast carga. Si se piden con dast, van despues (usan el mismo Compose).
#   caos          scripts/caos.sh: Compose con Toxiproxy (caos.yaml), escenarios C1-C7 e invariantes de cada uno
#   carga         scripts/carga.sh contra el Compose: terminales en paralelo, conciliacion e invariantes I1-I6
#
# Requisitos: Docker, JDK 21 (JAVA_HOME) y elan/lake (PATH o ELAN_HOME). Reportes en target/pipeline/.
set -uo pipefail
cd "$(dirname "$0")/.."
# Git Bash en Windows: no reescribir las rutas de los -v de docker. Solo para docker: java.exe (mvnw) SI necesita la
# conversion de rutas del classpath.
docker() { MSYS_NO_PATHCONV=1 command docker "$@"; }

ETAPAS=(secretos lean compilar tests sast sonar dependencias config imagenes fuzz dast aws k8s faraday)
ETAPAS_APARTE=(caos carga)
# Dependencias. ORDEN: solo esperar (no se pisan). DATO: necesita lo que produce (si fallo, se omite).
declare -A ORDEN=( [tests]="lean compilar" [sonar]="tests" [fuzz]="compilar tests sonar" [faraday]="*"
                   [caos]="imagenes dast" [carga]="imagenes dast caos" [k8s]="imagenes dast caos carga" )
declare -A DATO=( [imagenes]="compilar" [dast]="imagenes" [dependencias]="compilar" [carga]="compilar" [caos]="compilar"
                  [aws]="compilar" [k8s]="imagenes" )
# RAM aproximada de cada etapa en GB (medida en esta maquina; las que no estan: 1).
declare -A PESO=( [compilar]=2 [tests]=6 [sonar]=3 [imagenes]=4 [fuzz]=2 [dast]=9 [faraday]=2 [carga]=11 [caos]=9
                  [aws]=2 [k8s]=9 )
# CPU: las etapas que miden contra el reloj (la demo de dast, los escenarios de caos, la carga) no comparten la maquina
# con las que la saturan (tests, sonar, Jazzer). Con Keycloak y Valkey en el Compose, superpuestas daban 91 por
# lentitud y no por un defecto. Solo se bloquea el arranque (nunca una espera circular).
CRONOMETRADAS=" dast caos carga "
PESADAS_CPU=" tests sonar fuzz "
choca_cpu() {   # choca_cpu <etapa>: 0 si arrancarla ahora la pondria junto a una del otro grupo
  local e=$1 r
  for r in "${!PID[@]}"; do
    [[ $CRONOMETRADAS == *" $e "* && $PESADAS_CPU == *" $r "* ]] && return 0
    [[ $PESADAS_CPU == *" $e "* && $CRONOMETRADAS == *" $r "* ]] && return 0
  done
  return 1
}
OUT=target/pipeline
RUN_ID=$(date +%Y%m%d-%H%M%S)
ROOT=$(pwd -W 2>/dev/null || pwd)          # ruta que entiende Docker (tambien en Windows)
# pki-sync: el sidecar de las tareas de ECS (M6b, ADR 0036); misma imagen base que los servicios
SERVICIOS=(acquirer-gateway switch-router issuer-authorizer token-vault qr-service clearing-recon pki-sync)
GITLEAKS=zricethezav/gitleaks:v8.24.0
SEMGREP=semgrep/semgrep:1.110.0
TRIVY=aquasec/trivy:0.59.1
ZAP=zaproxy/zap-stable:2.17.0
CURL=curlimages/curl:8.11.1
SONAR_URL=http://127.0.0.1:9000
FARADAY_URL=http://127.0.0.1:5985
PIPE_COMPOSE=(docker compose -f deploy/pipeline/compose.yaml --env-file deploy/pipeline/.env)
SWITCH_COMPOSE=(docker compose -f deploy/compose/compose.yaml)

declare -A RESULTADO DURACION
paso() { printf '\n\033[1m==> %s\033[0m\n' "$*"; }
nota() { printf '    %s\n' "$*"; }

# ------------------------------------------------------------------------------------------------ entorno

preparar() {
  mkdir -p "$OUT"
  [[ -f deploy/compose/.env && -f deploy/pipeline/.env ]] || bash scripts/dev-secrets.sh >/dev/null
  # deploy/pipeline/.env (local, fuera de git) tambien puede fijar JAVA_HOME y ELAN_HOME de esta maquina.
  set -a; source deploy/pipeline/.env; set +a
  # JAVA_HOME: en Git Bash un symlink de Windows no se resuelve; se busca un JDK 21 conocido.
  if [[ -z "${JAVA_HOME:-}" || ! -x "${JAVA_HOME}/bin/java" && ! -x "${JAVA_HOME}/bin/java.exe" ]]; then
    for c in "/c/Program Files/Java/jdk-21"* /usr/lib/jvm/*21*; do
      if [[ -x "$c/bin/java" || -x "$c/bin/java.exe" ]]; then export JAVA_HOME="$c"; break; fi
    done
  fi
  if [[ -n "${ELAN_HOME:-}" ]]; then
    export PATH="$(cygpath -u "$ELAN_HOME" 2>/dev/null || echo "$ELAN_HOME")/bin:$PATH"
  fi
  export PATH="$HOME/.elan/bin:$PATH"
  local falta=()
  command -v docker >/dev/null || falta+=(docker)
  command -v lake >/dev/null || falta+=("lake (instalar elan o fijar ELAN_HOME en deploy/pipeline/.env)")
  [[ -x "${JAVA_HOME:-}/bin/java" || -x "${JAVA_HOME:-}/bin/java.exe" ]] || falta+=("JDK 21 (JAVA_HOME)")
  if [[ ${#falta[@]} -gt 0 ]]; then printf 'falta: %s\n' "${falta[@]}"; exit 2; fi
  local mem
  mem=$(docker info --format '{{.MemTotal}}' 2>/dev/null || echo 8589934592)
  MEMORIA_GB=${PIPELINE_MEMORIA_GB:-$(( mem / 1073741824 ))}
  PRESUPUESTO=$(( MEMORIA_GB - 2 ))
  [[ -z "${PIPELINE_SERIAL:-}" ]] || PRESUPUESTO=0
  # Cuantos procesos pesados en paralelo dentro de una etapa (ZAP ~1 GB, build de imagen ~2 GB, Trivy ~0,5 GB).
  ZAP_PARALELO=$(acotar $(( MEMORIA_GB - 16 )) 1 7)
  BAKE_PARALELO=$(acotar $(( MEMORIA_GB / 4 )) 1 7)
  TRIVY_PARALELO=$(acotar $(( MEMORIA_GB / 3 )) 1 7)
  nota "recursos: ${MEMORIA_GB} GB para Docker; en paralelo hasta ${ZAP_PARALELO} ZAP, ${BAKE_PARALELO} imagenes, ${TRIVY_PARALELO} Trivy"
}

acotar() { local v=$1; (( v < $2 )) && v=$2; (( v > $3 )) && v=$3; echo "$v"; }

# Windows: que la maquina no se suspenda por inactividad en medio de una corrida (paso: se durmio a los 10 min y la
# corrida quedo congelada 8 h). SetThreadExecutionState vale mientras vive el proceso de PowerShell, que termina solo
# cuando muere este script (lo vigila por su PID de Windows), aunque lo maten. La pantalla si puede apagarse.
mantener_despierta() {
  command -v powershell.exe >/dev/null 2>&1 || return 0
  local yo
  yo=$(cat "/proc/$$/winpid" 2>/dev/null) || return 0
  powershell.exe -NoProfile -NonInteractive -Command "
    \$k = Add-Type -Name Energia -Namespace Pipeline -PassThru -MemberDefinition '[DllImport(\"kernel32.dll\")] public static extern uint SetThreadExecutionState(uint f);'
    [void]\$k::SetThreadExecutionState([uint32]'0x80000001')
    while (Get-Process -Id $yo -ErrorAction SilentlyContinue) { Start-Sleep -Seconds 20 }" >/dev/null 2>&1 &
  nota "la maquina no se suspende mientras corre el pipeline"
}

# en_paralelo <max> <cmd...>: lanza en segundo plano sin pasar de <max> trabajos vivos de este shell.
en_paralelo() {
  local max=$1; shift
  while (( $(jobs -rp | wc -l) >= max )); do wait -n; done
  "$@" &
}

# ------------------------------------------------------------------------------------------------ etapas

# git dentro de un contenedor que monta el repo en $1. En un worktree, .git es un archivo con una ruta del host que el
# contenedor no ve: se monta el .git comun y se apunta GIT_DIR al del worktree (sin eso gitleaks no ve la historia y
# semgrep no respeta el .gitignore, y escanea las claves de desarrollo de deploy/compose/pki).
git_en_contenedor() {
  local dest=$1
  printf '%s
' -e GIT_CONFIG_COUNT=1 -e GIT_CONFIG_KEY_0=safe.directory -e GIT_CONFIG_VALUE_0='*'
  [[ -f "$ROOT/.git" ]] || return 0
  local gitdir common
  gitdir=$(git -C "$ROOT" rev-parse --absolute-git-dir) && common=$(git -C "$ROOT" rev-parse --path-format=absolute --git-common-dir) || return 1
  printf '%s
' -v "$common:/gitcomun" -e "GIT_DIR=/gitcomun/${gitdir#"$common"/}" -e "GIT_WORK_TREE=$dest"
}

etapa_secretos() {
  local git_args; mapfile -t git_args < <(git_en_contenedor /repo)
  docker run --rm -v "$ROOT:/repo" "${git_args[@]}" "$GITLEAKS" git /repo --redact --exit-code 1 --config /repo/.gitleaks.toml \
    --report-format json --report-path "/repo/$OUT/gitleaks.json"
}

etapa_lean() {
  (cd formal && lake build && lake env lean Switch.lean) > "$OUT/lean.txt" 2>&1 || { tail -20 "$OUT/lean.txt"; return 1; }
  local teoremas; teoremas=$(grep -c "depends on axioms" "$OUT/lean.txt")
  if grep -q sorryAx "$OUT/lean.txt"; then nota "hay teoremas que dependen de sorryAx"; return 1; fi
  nota "$teoremas teoremas, ninguno con sorryAx"
}

etapa_compilar() {
  ./mvnw -B -ntp -T 1C install -DskipTests -Djacoco.skip=true > "$OUT/compilar.log" 2>&1 || { tail -30 "$OUT/compilar.log"; return 1; }
  bash scripts/jars.sh || return 1
  nota "$(ls target/jars | wc -l) JAR en target/jars"
}

etapa_tests() {
  ./mvnw -B -ntp verify -Dlean.model.required=true > "$OUT/maven.log" 2>&1
  local rc=$?
  grep -E "Tests run: [0-9]+, Failures" "$OUT/maven.log" | grep -v " in " \
    | awk -F'[ ,]+' '{s+=$4; f+=$6; e+=$8} END {printf "    %d tests, %d fallas, %d errores\n", s, f, e}'
  grep -E "Rule violated|<<< (FAILURE|ERROR)" "$OUT/maven.log" | head -10
  [[ $rc -eq 0 ]] || tail -30 "$OUT/maven.log"
  return $rc
}

etapa_sast() {
  local git_args; mapfile -t git_args < <(git_en_contenedor /src)
  docker run --rm -v "$ROOT:/src" -w /src "${git_args[@]}" "$SEMGREP" semgrep scan --error --metrics=off \
    --config p/java --config p/secrets --config p/dockerfile --config .semgrep.yml \
    --exclude '**/target/**' --exclude 'formal/**' --json --output "/src/$OUT/semgrep.json"
  local rc=$?
  nota "$(grep -o '"check_id"' "$OUT/semgrep.json" 2>/dev/null | wc -l) hallazgos"
  return $rc
}

sonar_api() { curl -sf -u "admin:$SONAR_ADMIN_PASSWORD" "$@"; }

etapa_sonar() {
  "${PIPE_COMPOSE[@]}" up -d --wait sonar-db sonarqube || return 1
  # Primera vez: la clave de fabrica (admin/admin) se reemplaza por la de deploy/pipeline/.env.
  local fabrica="admin:"; fabrica+="admin"   # clave de fabrica de SonarQube (publica), no un secreto
  if curl -sf -u "$fabrica" "$SONAR_URL/api/authentication/validate" | grep -q '"valid":true'; then
    curl -sf -u "$fabrica" -X POST "$SONAR_URL/api/users/change_password" \
      --data-urlencode "login=admin" --data-urlencode "previousPassword=admin" \
      --data-urlencode "password=$SONAR_ADMIN_PASSWORD" || return 1
  fi
  sonar_quality_gate || return 1
  local token
  token=$(sonar_api -X POST "$SONAR_URL/api/user_tokens/generate" --data-urlencode "name=pipeline-$RUN_ID" \
    | sed -E 's/.*"token":"([^"]+)".*/\1/') || return 1
  ./mvnw -B -ntp -DskipTests org.sonarsource.scanner.maven:sonar-maven-plugin:5.1.0.4751:sonar \
    -Dsonar.host.url="$SONAR_URL" -Dsonar.token="$token" -Dsonar.projectKey=mini-switch \
    -Dsonar.projectName="Mini Switch Transaccional" -Dsonar.qualitygate.wait=true -Dsonar.qualitygate.timeout=600 \
    -Dsonar.coverage.jacoco.xmlReportPaths="$PWD/e2e-tests/target/site/jacoco-aggregate/jacoco.xml" \
    -Dsonar.coverage.exclusions="**/tools/**,**/switch-tls-testing/**" \
    > "$OUT/sonar.log" 2>&1
  local rc=$?
  sonar_api "$SONAR_URL/api/qualitygates/project_status?projectKey=mini-switch" > "$OUT/sonar-gate.json"
  sonar_api "$SONAR_URL/api/measures/component?component=mini-switch&metricKeys=bugs,vulnerabilities,security_hotspots,code_smells,coverage,duplicated_lines_density,reliability_rating,security_rating,sqale_rating" \
    > "$OUT/sonar-medidas.json"
  sonar_api "$SONAR_URL/api/issues/search?componentKeys=mini-switch&resolved=false&ps=500" > "$OUT/sonar-issues.json"
  sonar_api -X POST "$SONAR_URL/api/user_tokens/revoke" --data-urlencode "name=pipeline-$RUN_ID" >/dev/null
  nota "quality gate: $(sed -E 's/.*"status":"([A-Z_]+)".*/\1/' "$OUT/sonar-gate.json" | head -c 10)"
  nota "$(sed -E 's/.*"measures":\[(.*)\].*/\1/; s/\{"metric":"([a-z_]+)","value":"([^"]+)"[^}]*\}/\1=\2/g' "$OUT/sonar-medidas.json")"
  nota "detalle: $SONAR_URL/dashboard?id=mini-switch"
  [[ $rc -eq 0 ]] || tail -20 "$OUT/sonar.log"
  # En reposo no consume memoria (ADR 0028): los datos quedan en sus volumenes. Para ver el tablero despues:
  #   docker compose -f deploy/pipeline/compose.yaml --env-file deploy/pipeline/.env up -d sonarqube
  "${PIPE_COMPOSE[@]}" stop sonarqube sonar-db >/dev/null 2>&1
  nota "SonarQube apagado (resultados en $OUT/sonar-*.json)"
  return $rc
}

# Quality gate propio sobre TODO el codigo (no solo el nuevo): A en confiabilidad, seguridad y mantenibilidad,
# hotspots revisados, cobertura >= 80 % y duplicacion <= 3 %.
sonar_quality_gate() {
  local gate=mini-switch
  if ! sonar_api "$SONAR_URL/api/qualitygates/show?name=$gate" >/dev/null 2>&1; then
    sonar_api -X POST "$SONAR_URL/api/qualitygates/create" --data-urlencode "name=$gate" >/dev/null || return 1
    local c
    for c in "reliability_rating GT 1" "security_rating GT 1" "sqale_rating GT 1" "security_hotspots_reviewed LT 100" \
             "coverage LT 80" "duplicated_lines_density GT 3"; do
      set -- $c
      sonar_api -X POST "$SONAR_URL/api/qualitygates/create_condition" --data-urlencode "gateName=$gate" \
        --data-urlencode "metric=$1" --data-urlencode "op=$2" --data-urlencode "error=$3" >/dev/null || return 1
    done
  fi
  sonar_api -X POST "$SONAR_URL/api/qualitygates/set_as_default" --data-urlencode "name=$gate" >/dev/null
}

trivy() { docker run --rm -v trivy-cache:/root/.cache -v "$ROOT:/src" "$TRIVY" "$@"; }

etapa_dependencias() {
  # 1) Lo declarado en los POM. 2) Lo que realmente se empaqueta: las versiones que fija un BOM (Spring Boot)
  #    no aparecen en los POM, asi que se escanean tambien los JAR ejecutables (target/jars, etapa compilar).
  local rc=0
  trivy fs --scanners vuln --severity HIGH,CRITICAL --ignore-unfixed --exit-code 1 \
    --skip-dirs formal --format json --output "/src/$OUT/trivy-dependencias.json" /src || rc=1
  trivy convert --format table "/src/$OUT/trivy-dependencias.json" 2>/dev/null | grep -E "HIGH|CRITICAL" | head -20
  trivy rootfs --scanners vuln --severity HIGH,CRITICAL --ignore-unfixed --exit-code 1 \
    --format json --output "/src/$OUT/trivy-jars.json" /src/target/jars || rc=1
  trivy convert --format table "/src/$OUT/trivy-jars.json" 2>/dev/null | grep -E "HIGH|CRITICAL" | head -20
  return $rc
}

etapa_config() {
  trivy config --severity HIGH,CRITICAL --exit-code 1 --format json --output "/src/$OUT/trivy-config.json" /src
}

trivy_imagen() {   # deja el rc en $OUT/trivy-imagen-<s>.rc (los trabajos en paralelo no devuelven su rc a wait)
  docker run --rm -v trivy-cache:/root/.cache -v /var/run/docker.sock:/var/run/docker.sock -v "$ROOT:/src" "$TRIVY" \
    image --skip-db-update --severity HIGH,CRITICAL --ignore-unfixed --exit-code 1 --format json -q \
    --output "/src/$OUT/trivy-imagen-$1.json" "mini-switch/$1:0.1.0-SNAPSHOT"
  echo $? > "$OUT/trivy-imagen-$1.rc"
}

etapa_imagenes() {
  local attest=(--provenance=false --sbom=false) objetivos=("${SERVICIOS[@]}" kafka keycloak) i
  [[ "${PIPELINE_ATTEST:-0}" == 1 ]] && attest=()
  : > "$OUT/bake.log"
  # Builds reproducibles (project.build.outputTimestamp): un servicio sin cambios sale entero del cache.
  for (( i = 0; i < ${#objetivos[@]}; i += BAKE_PARALELO )); do
    APK_SEMANA=$(date +%G%V) docker buildx bake "${attest[@]}" "${objetivos[@]:i:BAKE_PARALELO}" >> "$OUT/bake.log" 2>&1 \
      || { tail -20 "$OUT/bake.log"; return 1; }
  done
  nota "$(grep -c ' CACHED' "$OUT/bake.log") pasos del build salieron del cache"
  local s rc=0
  # La base de CVE se baja una vez; despues las imagenes se escanean en paralelo (solo leen el cache).
  docker run --rm -v trivy-cache:/root/.cache "$TRIVY" image --download-db-only -q >/dev/null 2>&1
  for s in "${SERVICIOS[@]}" kafka keycloak; do
    en_paralelo "$TRIVY_PARALELO" trivy_imagen "$s"
  done
  wait
  for s in "${SERVICIOS[@]}" kafka keycloak; do
    [[ "$(cat "$OUT/trivy-imagen-$s.rc" 2>/dev/null)" == 0 ]] || { nota "$s: vulnerabilidades"; rc=1; }
    rm -f "$OUT/trivy-imagen-$s.rc"
  done
  return $rc
}

# Fuzzing guiado por cobertura (Jazzer, ADR 0028) de lo que ZAP no ve: el 8583. Cada objetivo corre su presupuesto de
# tiempo; los hallazgos quedan en src/test/resources/.../*Inputs (corpus de regresion que la etapa tests vuelve a correr).
etapa_fuzz() {
  JAZZER_FUZZ=1 ./mvnw -B -ntp -pl services/acquirer-gateway,libs/iso8583 -am test -Djacoco.skip=true \
    -Dtest='*FuzzTest' -Dsurefire.failIfNoSpecifiedTests=false \
    > "$OUT/fuzz.log" 2>&1
  local rc=$?
  nota "$(grep -cE 'Tests run:.*Fail' "$OUT/fuzz.log") reportes; ejecuciones: $(grep -oE '#[0-9]+.*DONE' "$OUT/fuzz.log" | tail -3 | tr '\n' ' ')"
  [[ $rc -eq 0 ]] || grep -E "FAIL|Exception|==" "$OUT/fuzz.log" | head -20
  return $rc
}

# --- ZAP activo ----------------------------------------------------------------------------------------------------
# Cada API con la identidad que permite (ADR 0018) y su OpenAPI del puerto de management. El certificado va a ZAP en
# PKCS#12 con una clave al azar de esta corrida (los archivos quedan en target/, fuera de git).
ZAP_P12_PASSWORD=""
zap_identidad() {   # zap_identidad <identidad> -> $OUT/zap/<identidad>.p12
  [[ -n "$ZAP_P12_PASSWORD" ]] || ZAP_P12_PASSWORD=$(head -c 18 /dev/urandom | base64 | tr -dc 'A-Za-z0-9')
  mkdir -p "$OUT/zap"
  openssl pkcs12 -export -in "deploy/compose/pki/$1/cert.pem" -inkey "deploy/compose/pki/$1/key.pem" -name zap \
    -out "$OUT/zap/$1.p12" -passout "pass:$ZAP_P12_PASSWORD" 2>/dev/null
}

# zap_api <nombre> <servicio> <puerto de negocio> <identidad o -> : escaneo activo; falla con riesgo medio o alto
zap_api() {
  local nombre=$1 svc=$2 port=$3 id=$4 cert=() quien="sin certificado"
  mkdir -p "$OUT/zap"
  if [[ "$id" != "-" ]]; then
    [[ -s "$OUT/zap/$id.p12" ]] || zap_identidad "$id"
    quien="como $id"
    cert=(-config network.clientCertificates.use=true -config "network.clientCertificates.pkcs12.file=/zap/wrk/$id.p12"
          -config "network.clientCertificates.pkcs12.password=$ZAP_P12_PASSWORD"
          -config network.clientCertificates.pkcs12.index=0 -config network.clientCertificates.pkcs12.store=true)
  fi
  # Heap fijo: con cgroup v2 zap.sh no ve el limite del contenedor y toma 1/4 de la RAM del host POR instancia.
  docker run --rm --network mini-switch_obs -v "$ROOT/$OUT/zap:/zap/wrk:rw" -v "$ROOT/deploy/pipeline:/zap/cfg:ro" \
    -v "$ROOT/deploy/pipeline/zap-jvm.properties:/home/zap/.ZAP/.ZAP_JVM.properties:ro" \
    "$ZAP" zap-api-scan.py -t "/zap/wrk/openapi-$svc.json" -f openapi -O "https://$svc:$port" \
    -c /zap/cfg/zap-baseline.conf -I -J "api-$nombre.json" -x "api-$nombre.xml" -r "api-$nombre.html" \
    -z "${cert[*]} -config scanner.maxScanDurationInMins=${ZAP_MINUTOS:-4} -config scanner.maxRuleDurationInMins=1" \
    > "$OUT/zap/api-$nombre.log" 2>&1
  local rc=$? graves=0
  [[ -s "$OUT/zap/api-$nombre.json" ]] || { nota "$nombre: ZAP no genero reporte (rc=$rc)"; tail -5 "$OUT/zap/api-$nombre.log"; return 1; }
  graves=$(grep -cE '"riskcode": *"(2|3)"' "$OUT/zap/api-$nombre.json")
  nota "$nombre ($svc $quien): $(grep -c '"pluginid"' "$OUT/zap/api-$nombre.json") alertas, $graves de riesgo medio o alto, $(grep -oE 'FAIL-NEW: [0-9]+' "$OUT/zap/api-$nombre.log")"
  if [[ $graves -gt 0 ]]; then
    grep -oE '"alert": *"[^"]+"|"riskcode": *"[23]"' "$OUT/zap/api-$nombre.json" | paste - - | grep -E '"[23]"' | sort -u | head -10
    return 1
  fi
  [[ $rc -le 2 ]]   # 0 = ok, 2 = solo avisos (con -I); 1 = una regla FAIL de zap-baseline.conf
}

zap_api_aparte() {   # zap_api con su salida y su rc en archivos (corre en paralelo con los demas)
  zap_api "$@" > "$OUT/zap/nota-$1.txt" 2>&1
  echo $? > "$OUT/zap/rc-$1.txt"
}

etapa_dast() {
  bash scripts/dev-pki.sh >/dev/null && bash scripts/dev-secrets.sh >/dev/null
  # Entorno desde cero: lo que se prueba es exactamente lo que levanta el Compose.
  "${SWITCH_COMPOSE[@]}" down -v >/dev/null 2>&1
  # ZAP ataca la API de la wallet sin token desde UNA IP: con el limite por IP real (ADR 0034, probado por W10 en
  # QrServiceIT) las respuestas alternan 401/429 y la regla de inyeccion booleana de ZAP lo lee como SQL injection.
  # Solo para este Compose se sube ese limite; el resto (token DPoP, limite por usuario) queda como en produccion.
  QR_WALLET_IP_PER_MINUTE=1000000 \
  "${SWITCH_COMPOSE[@]}" up -d --wait > "$OUT/compose-up.log" 2>&1 || { tail -20 "$OUT/compose-up.log"; return 1; }
  # Sin demo de calentamiento: los servicios no quedan sanos (readiness) hasta terminar su warm-up, asi que el primer
  # retiro despues de un arranque en frio tiene que aprobarse (spec preparacion-m4, W3).
  DEMO_SIN_BUILD=1 bash scripts/demo.sh > "$OUT/demo.log" 2>&1 || { tail -20 "$OUT/demo.log"; return 1; }
  if ! grep -q "rc=00" "$OUT/demo.log" || grep -E "stan=.* rc=(91|96)" "$OUT/demo.log"; then
    nota "el demo no aprobo los retiros"; return 1
  fi
  nota "demo: $(grep -c 'rc=00' "$OUT/demo.log") retiros aprobados por mTLS, QR y clearing ok"
  # OWASP ZAP (baseline: pasivo, no destructivo) contra la superficie HTTP publica: la API de qr-service.
  # Las reglas que cortan el pipeline estan en deploy/pipeline/zap-baseline.conf.
  local session
  session=$(grep -oE 'sesion [0-9a-f-]{36}' "$OUT/demo.log" | tail -1 | cut -d' ' -f2)
  docker run --rm --network mini-switch_public -v "$ROOT/$OUT:/zap/wrk:rw" -v "$ROOT/deploy/pipeline:/zap/cfg:ro" \
    "$ZAP" zap-baseline.py -t "https://qr-service:8092/v1/wallets/W-DEMO-1/qr/sessions/${session:-00000000-0000-0000-0000-000000000000}" \
    -c /zap/cfg/zap-baseline.conf -I -x zap.xml -J zap.json -r zap.html > "$OUT/zap.log" 2>&1
  local rc=$?
  grep -E "^(FAIL|WARN-NEW|PASS):" "$OUT/zap.log" | awk '{print $1}' | sort | uniq -c | sed 's/^/    /'
  grep -E "^FAIL" "$OUT/zap.log" | head -10
  # Escaneo ACTIVO de todas las APIs, cada una con la identidad que permite (ADR 0028). Los 7 en paralelo: cada ZAP
  # es su propio contenedor y casi todo el tiempo espera respuestas. Los .p12 se generan antes (clave compartida).
  local id e escaneos=(
    "qr-wallet       qr-service     8092 -"
    "qr-terminal     qr-service     8092 ATM00001"
    "qr-interna      qr-service     8092 clearing-recon"
    "recon-ops       clearing-recon 8093 ops"
    "recon-terminal  clearing-recon 8093 ATM00001"
    "vault-gateway   token-vault    8091 acquirer-gateway"
    "vault-emisor    token-vault    8091 issuer-authorizer")
  mkdir -p "$OUT/zap"
  for id in ATM00001 clearing-recon ops acquirer-gateway issuer-authorizer; do zap_identidad "$id"; done
  # La OpenAPI de cada servicio se baja UNA vez, antes de atacar: si cada ZAP la pide mientras otro escaneo satura ese
  # mismo servicio, la importacion falla ("Failed to access the target") y el escaneo no corre.
  local svc
  for svc in qr-service clearing-recon token-vault; do
    docker run --rm --network mini-switch_obs -v "$ROOT/$OUT/zap:/out:rw" "$CURL" -sf --retry 10 --retry-all-errors \
      --retry-delay 3 --max-time 60 -o "/out/openapi-$svc.json" "http://$svc:8081/actuator/openapi" \
      || { nota "no se pudo bajar la OpenAPI de $svc"; rc=1; }
  done
  for e in "${escaneos[@]}"; do
    # shellcheck disable=SC2086
    en_paralelo "$ZAP_PARALELO" zap_api_aparte $e
  done
  wait
  cat "$OUT"/zap/nota-*.txt
  for e in "$OUT"/zap/rc-*.txt; do [[ "$(cat "$e")" == 0 ]] || rc=1; done
  rm -f "$OUT"/zap/nota-*.txt "$OUT"/zap/rc-*.txt "$OUT"/zap/*.p12
  return $rc
}

# M6 (ADR 0035): Terraform contra aws-emulator y smoke tests; el detalle en aws.log.
etapa_aws() {
  bash scripts/aws.sh > "$OUT/aws.log" 2>&1
  local rc=$?
  grep -E "^(aws-emulator|Apply complete|plan sin cambios|destroy:)|^    (OK|FALLA) |^(SMOKE|AWS) " "$OUT/aws.log"     | sed 's/^/    /'
  [[ $rc -eq 0 ]] || tail -15 "$OUT/aws.log"
  return $rc
}

# M6b (ADR 0036): el switch en Kubernetes (kind + Helm); el detalle en k8s.log.
etapa_k8s() {
  bash scripts/k8s.sh > "$OUT/k8s.log" 2>&1
  local rc=$?
  grep -E "^(kind |imagenes cargadas|secretos:|helm install|demo:|NetworkPolicy|K8S OK)" "$OUT/k8s.log" | sed 's/^/    /'
  [[ $rc -eq 0 ]] || tail -25 "$OUT/k8s.log"
  return $rc
}

# Caos (spec M4, ADR 0031) sobre el Compose con Toxiproxy; el detalle por escenario en caos.log y caos.json.
etapa_caos() {
  CAOS_SALIDA="$OUT" bash scripts/caos.sh > "$OUT/caos.log" 2>&1
  local rc=$?
  grep -E "^(OK|FALLO) " "$OUT/caos.log" | sed 's/^/    /'
  [[ $rc -eq 0 ]] || tail -15 "$OUT/caos.log"
  return $rc
}

# Carga contra el Compose (spec M4). Lo levanta si no esta (con las imagenes que haya); el detalle en carga.log.
etapa_carga() {
  "${SWITCH_COMPOSE[@]}" up -d --wait --remove-orphans > "$OUT/carga-up.log" 2>&1 || { tail -20 "$OUT/carga-up.log"; return 1; }
  CARGA_SALIDA="$OUT" bash scripts/carga.sh > "$OUT/carga.log" 2>&1
  local rc=$?
  grep -E "^carga:|^saturacion:|^invariantes:|^VIOLACION|errores inesperados" "$OUT/carga.log" | sed 's/^/    /'
  [[ $rc -eq 0 ]] || tail -15 "$OUT/carga.log"
  return $rc
}

faraday_api() { curl -sf -b "$OUT/faraday.cookies" -c "$OUT/faraday.cookies" "$@"; }

etapa_faraday() {
  "${PIPE_COMPOSE[@]}" up -d --wait faraday-db faraday-redis faraday-server faraday-worker \
    > "$OUT/faraday-up.log" 2>&1 || { tail -20 "$OUT/faraday-up.log"; return 1; }
  rm -f "$OUT/faraday.cookies"
  faraday_api -X POST "$FARADAY_URL/_api/login" -H 'Content-Type: application/json' \
    -d "{\"email\":\"faraday\",\"password\":\"$FARADAY_PASSWORD\"}" >/dev/null || { nota "login fallido"; return 1; }
  local ws="mini-switch-$RUN_ID" csrf
  faraday_api -X POST "$FARADAY_URL/_api/v3/ws" -H 'Content-Type: application/json' \
    -d "{\"name\":\"$ws\",\"description\":\"Pipeline $RUN_ID\"}" >/dev/null || { nota "no se pudo crear el workspace"; return 1; }
  csrf=$(faraday_api "$FARADAY_URL/_api/session" | sed -E 's/.*"csrf_token":"([^"]+)".*/\1/')
  local f subidos=0 rc=0
  for f in gitleaks.json semgrep.json trivy-dependencias.json trivy-config.json trivy-imagen-*.json zap.xml zap/api-*.xml; do
    for path in "$OUT"/$f; do
      [[ -s "$path" ]] || continue
      if faraday_api -X POST "$FARADAY_URL/_api/v3/ws/$ws/upload_report" -F "csrf_token=$csrf" \
          -F "file=@$path" >/dev/null; then
        subidos=$((subidos + 1))
      else
        nota "Faraday no acepto $(basename "$path")"; rc=1
      fi
    done
  done
  nota "$subidos reportes en el workspace $ws: $FARADAY_URL/#/ws/$ws"
  # En reposo no consume memoria (ADR 0028). Para revisar el workspace:
  #   docker compose -f deploy/pipeline/compose.yaml --env-file deploy/pipeline/.env up -d faraday-server faraday-worker
  sleep 20   # upload_report es asincronico: que el worker termine de procesar antes de apagar
  "${PIPE_COMPOSE[@]}" stop faraday-worker faraday-server faraday-redis faraday-db >/dev/null 2>&1
  nota "Faraday apagado (para verlo: docker compose -f deploy/pipeline/compose.yaml up -d faraday-server faraday-worker)"
  return $rc
}

# ------------------------------------------------------------------------------------------------ orquestacion

if [[ "${1:-}" == "--lista" ]]; then printf '%s\n' "${ETAPAS[@]}"; printf '%s (aparte)\n' "${ETAPAS_APARTE[@]}"; exit 0; fi
pedidas=("$@")
[[ ${#pedidas[@]} -gt 0 ]] || pedidas=("${ETAPAS[@]}")
for e in "${pedidas[@]}"; do
  declare -F "etapa_$e" >/dev/null || { echo "etapa desconocida: $e (ver --lista)"; exit 2; }
done

# Si se pide una etapa que necesita los JAR (directa o indirectamente), compilar se agrega sola.
necesita_compilar() {
  local d
  for d in ${DATO[$1]:-}; do
    [[ $d == compilar ]] && return 0
    necesita_compilar "$d" && return 0
  done
  return 1
}
for e in "${pedidas[@]}"; do
  if necesita_compilar "$e" && [[ " ${pedidas[*]} " != *" compilar "* ]]; then pedidas+=(compilar); fi
done
ordenadas=()   # orden canonico de ETAPAS (el del resumen)
for e in "${ETAPAS[@]}" "${ETAPAS_APARTE[@]}"; do [[ " ${pedidas[*]} " == *" $e "* ]] && ordenadas+=("$e"); done
pedidas=("${ordenadas[@]}")

pedida() { [[ " ${pedidas[*]} " == *" $1 "* ]]; }
lista() {   # 0 = puede arrancar, 1 = esperar, 2 = omitir (fallo una entrada)
  local e=$1 d orden
  for d in ${DATO[$e]:-}; do
    pedida "$d" || continue
    [[ -n "${RESULTADO[$d]:-}" ]] || return 1
    [[ ${RESULTADO[$d]} == OK ]] || return 2
  done
  orden=${ORDEN[$e]:-}
  [[ "$orden" == "*" ]] && orden="${pedidas[*]}"
  for d in $orden; do
    [[ $d == "$e" ]] && continue
    pedida "$d" || continue
    [[ -n "${RESULTADO[$d]:-}" ]] || return 1
  done
  return 0
}

terminar() {   # terminar <etapa> <rc>
  local e=$1
  if [[ $2 -eq 0 ]]; then RESULTADO[$e]=OK; else RESULTADO[$e]=FALLO; fi
  DURACION[$e]=$((SECONDS - T0[$e]))
  paso "$e  ${RESULTADO[$e]}  ($(( DURACION[$e] / 60 )) min $(( DURACION[$e] % 60 )) s)"
  cat "$OUT/etapa-$e.log"
}

preparar
mantener_despierta
inicio=$SECONDS
declare -A PID T0
pendientes=("${pedidas[@]}")
corriendo=0
usado=0
# Sonar tarda minutos en arrancar (Elasticsearch): si hay RAM, se levanta ya y esta listo cuando terminan los tests.
if pedida sonar && (( MEMORIA_GB >= 16 )); then
  "${PIPE_COMPOSE[@]}" up -d sonar-db sonarqube > "$OUT/sonar-precalentado.log" 2>&1 &
fi
while [[ ${#pendientes[@]} -gt 0 || $corriendo -gt 0 ]]; do
  quedan=()
  for e in "${pendientes[@]}"; do
    lista "$e"; estado=$?
    if [[ $estado -eq 2 ]]; then
      RESULTADO[$e]=OMITIDA; DURACION[$e]=0; paso "$e  OMITIDA (fallo una etapa de la que depende)"
    elif [[ $estado -eq 0 ]] && (( corriendo == 0 || usado + ${PESO[$e]:-1} <= PRESUPUESTO )) && ! choca_cpu "$e"; then
      T0[$e]=$SECONDS
      usado=$(( usado + ${PESO[$e]:-1} ))
      printf '    [%s] arranca %s\n' "$(date +%H:%M:%S)" "$e"
      ( "etapa_$e" ) > "$OUT/etapa-$e.log" 2>&1 &
      PID[$e]=$!
      corriendo=$((corriendo + 1))
    else
      quedan+=("$e")
    fi
  done
  pendientes=("${quedan[@]}")
  [[ $corriendo -gt 0 ]] || continue
  # Esperar a que termine alguna y registrar su resultado (las demas siguen).
  fin=""
  wait -n -p fin "${PID[@]}"; rc=$?
  for e in "${!PID[@]}"; do
    if [[ ${PID[$e]} == "$fin" ]]; then
      unset "PID[$e]"; corriendo=$((corriendo - 1)); usado=$(( usado - ${PESO[$e]:-1} ))
      terminar "$e" "$rc"; break
    fi
  done
done

paso "resumen (corrida $RUN_ID, $(( (SECONDS - inicio) / 60 )) min) — reportes en $OUT/"
fallo=0
for e in "${pedidas[@]}"; do
  printf '    %-13s %-7s %5ss\n' "$e" "${RESULTADO[$e]}" "${DURACION[$e]}"
  [[ ${RESULTADO[$e]} == OK ]] || fallo=1
done
[[ $fallo -eq 0 ]] && echo "PIPELINE OK" || echo "PIPELINE CON FALLOS"
exit $fallo
