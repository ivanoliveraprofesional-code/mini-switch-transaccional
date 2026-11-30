# Topologia del switch (M6b, spec M6b-despliegue): un lugar para los servicios, sus puertos y los flujos permitidos.
# Lo que no esta en local.flows no pasa (security groups de denegar por defecto, ADR 0018: allowlist por servidor).
locals {
  # port: el puerto de negocio (null: no atiende, solo consume Kafka). mgmt: health/metricas (red interna).
  services = {
    "acquirer-gateway"  = { port = 8583, mgmt = 8081, cpu = 512, memory = 1024, cde = true, kafka = true }
    "token-vault"       = { port = 8091, mgmt = 8081, cpu = 512, memory = 1024, cde = true, kafka = false }
    "issuer-authorizer" = { port = 9090, mgmt = 8081, cpu = 512, memory = 1024, cde = false, kafka = true }
    "switch-router"     = { port = null, mgmt = 8081, cpu = 512, memory = 1024, cde = false, kafka = true }
    "qr-service"        = { port = 8092, mgmt = 8081, cpu = 512, memory = 1024, cde = false, kafka = true }
    "clearing-recon"    = { port = 8093, mgmt = 8081, cpu = 512, memory = 1024, cde = false, kafka = true }
    "keycloak"          = { port = 8443, mgmt = 9000, cpu = 512, memory = 1024, cde = false, kafka = false }
  }

  # Bases RDS: una por dominio (como el Compose). La del vault es CDE: su propia subred, SG y CMK.
  databases = {
    issuer   = { cde = false }
    vault    = { cde = true }
    qr       = { cde = false }
    recon    = { cde = false }
    router   = { cde = false }
    keycloak = { cde = false }
  }

  # Quien habla con quien (origen -> destino:puerto). Destinos: un servicio, "db-<base>", "kafka" o "valkey".
  flows = [
    { from = "nlb", to = "acquirer-gateway", port = 8583 }, # terminales ISO 8583 (mTLS en el gateway)
    { from = "nlb", to = "qr-service", port = 8092 },       # terminales QR (mTLS en qr-service: TCP passthrough)
    { from = "nlb", to = "clearing-recon", port = 8093 },   # journal de las terminales (mTLS)
    { from = "alb", to = "qr-service", port = 8092 },       # wallet (token DPoP; ADR 0019)
    { from = "alb", to = "keycloak", port = 8443 },         # login de la wallet
    { from = "acquirer-gateway", to = "token-vault", port = 8091 },
    { from = "issuer-authorizer", to = "token-vault", port = 8091 }, # verificacion de PIN (ADR 0024)
    { from = "switch-router", to = "issuer-authorizer", port = 9090 },
    { from = "qr-service", to = "issuer-authorizer", port = 9090 },
    { from = "clearing-recon", to = "issuer-authorizer", port = 9090 },
    { from = "clearing-recon", to = "qr-service", port = 8092 },
    { from = "qr-service", to = "keycloak", port = 8443 }, # JWKS
    { from = "qr-service", to = "valkey", port = 6379 },
    { from = "issuer-authorizer", to = "db-issuer", port = 5432 },
    { from = "clearing-recon", to = "db-issuer", port = 5432 }, # recon_ro: solo lectura del ledger
    { from = "clearing-recon", to = "db-recon", port = 5432 },
    { from = "token-vault", to = "db-vault", port = 5432 },
    { from = "qr-service", to = "db-qr", port = 5432 },
    { from = "switch-router", to = "db-router", port = 5432 },
    { from = "keycloak", to = "db-keycloak", port = 5432 },
    { from = "acquirer-gateway", to = "efs", port = 2049 }, # SAF durable del gateway (ADR 0007)
  ]
  kafka_flows = [for s, v in local.services : { from = s, to = "kafka", port = 9094 } if v.kafka]
  all_flows   = concat(local.flows, local.kafka_flows)

  # Grupos de seguridad: uno por servicio, por base, Kafka, Valkey, cada balanceador y los endpoints de AWS.
  sg_names = concat(keys(local.services), [for d in keys(local.databases) : "db-${d}"],
  ["kafka", "valkey", "alb", "nlb", "endpoints", "efs"])

  azs = ["${var.region}a", "${var.region}b"]

  # Imagenes: los servicios, Keycloak y el sidecar. En ECR con tags inmutables; las tareas las piden por tag+digest
  # cuando var.image_digests lo trae (despliegue por digest, arquitectura §4).
  images = concat(keys(local.services), ["pki-sync"])
  # Nombres internos (Cloud Map): <servicio>.<namespace>; los certificados llevan ese DNS (scripts/aws-pki.sh).
  namespace = "internal.${var.name}"
}
