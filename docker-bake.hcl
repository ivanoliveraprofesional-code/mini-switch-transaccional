// Build de todas las imagenes: `docker buildx bake` (o `docker buildx bake acquirer-gateway`). Antes: los JAR en
// target/jars (`./mvnw -DskipTests package && scripts/jars.sh`, o `scripts/pipeline.sh imagenes`).
// Variables: VERSION, REVISION (git sha), REGISTRY.
variable "REGISTRY" { default = "mini-switch" }
variable "VERSION"  { default = "0.1.0-SNAPSHOT" }
variable "REVISION" { default = "unknown" }
variable "APK_SEMANA" { default = "" }   // scripts/pipeline.sh: anio + semana ISO (parches de Alpine semanales)

group "default" {
  targets = ["acquirer-gateway", "token-vault", "switch-router", "issuer-authorizer", "qr-service", "clearing-recon",
             "kafka", "keycloak", "pki-sync"]
}

target "_base" {
  context    = "."
  dockerfile = "Dockerfile"
  contexts   = { jars = "target/jars" }
  platforms  = ["linux/amd64"]
  attest     = ["type=provenance,mode=max", "type=sbom"]
  args       = { VERSION = VERSION, REVISION = REVISION }
}

target "acquirer-gateway" {
  inherits = ["_base"]
  args     = { SERVICE = "acquirer-gateway", PORTS = "8583 8081" }
  tags     = ["${REGISTRY}/acquirer-gateway:${VERSION}"]
}
target "token-vault" {
  inherits = ["_base"]
  args     = { SERVICE = "token-vault", PORTS = "8091 8081" }
  tags     = ["${REGISTRY}/token-vault:${VERSION}"]
}
target "switch-router" {
  inherits = ["_base"]
  args     = { SERVICE = "switch-router", PORTS = "8081" }
  tags     = ["${REGISTRY}/switch-router:${VERSION}"]
}
target "issuer-authorizer" {
  inherits = ["_base"]
  args     = { SERVICE = "issuer-authorizer", PORTS = "9090 8081" }
  tags     = ["${REGISTRY}/issuer-authorizer:${VERSION}"]
}
target "qr-service" {
  inherits = ["_base"]
  args     = { SERVICE = "qr-service", PORTS = "8092 8081" }
  tags     = ["${REGISTRY}/qr-service:${VERSION}"]
}
target "clearing-recon" {
  inherits = ["_base"]
  args     = { SERVICE = "clearing-recon", PORTS = "8093 8081" }
  tags     = ["${REGISTRY}/clearing-recon:${VERSION}"]
}

// Broker Kafka con el principal builder SPIFFE (ADR 0018 etapa 3). Otro Dockerfile: no es un servicio Spring Boot.
target "kafka" {
  context    = "."
  dockerfile = "docker/kafka.Dockerfile"
  contexts   = { jars = "target/jars" }
  platforms  = ["linux/amd64"]
  attest     = ["type=provenance,mode=max", "type=sbom"]
  args       = { APK_SEMANA = APK_SEMANA }
  tags       = ["${REGISTRY}/kafka:${VERSION}"]
}

// Sidecar de las tareas de ECS (M6b, ADR 0036): certificado de la tarea y CRL de las CA privadas. Solo management.
target "pki-sync" {
  inherits = ["_base"]
  args     = { SERVICE = "pki-sync", PORTS = "8081" }
  tags     = ["${REGISTRY}/pki-sync:${VERSION}"]
}

// Emisor de identidad de la wallet (ADR 0019): Keycloak con el build hecho en la imagen (arranca --optimized).
target "keycloak" {
  context    = "."
  dockerfile = "docker/keycloak.Dockerfile"
  platforms  = ["linux/amd64"]
  attest     = ["type=provenance,mode=max", "type=sbom"]
  tags       = ["${REGISTRY}/keycloak:${VERSION}"]
}
