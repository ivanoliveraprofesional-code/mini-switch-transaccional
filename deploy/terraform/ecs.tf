# Contenedores (arquitectura §3.11, §4): ECS Fargate, un servicio por componente, dos tareas, contenedor endurecido.
# Cada tarea lleva el sidecar pki-sync (ADR 0036): escribe el certificado de la tarea y el CRL en volumenes que el
# servicio lee (switch-tls no cambia); el servicio arranca cuando pki-sync esta listo.

# ------------------------------------------------------------------------------------------------ ECR
resource "aws_ecr_repository" "this" {
  for_each             = toset(local.images)
  name                 = "${var.name}/${each.key}"
  image_tag_mutability = "IMMUTABLE"
  force_delete         = var.emulator
  image_scanning_configuration { scan_on_push = true }
  encryption_configuration {
    encryption_type = "KMS"
    kms_key         = aws_kms_key.domain["data"].arn
  }
}

locals {
  image = { for i in local.images : i => "${aws_ecr_repository.this[i].repository_url}:${var.image_tag}${
  contains(keys(var.image_digests), i) ? "@${var.image_digests[i]}" : ""}" }
}

# ------------------------------------------------------------------------------------------------ EFS (SAF del gateway)
# El store-and-forward de reversos tiene que sobrevivir a la tarea (ADR 0007): el almacenamiento de Fargate no.
resource "aws_efs_file_system" "saf" {
  encrypted  = true
  kms_key_id = aws_kms_key.domain["data"].arn
  tags       = { Name = "${var.name}-gateway-saf" }
}

resource "aws_efs_mount_target" "saf" {
  for_each        = { for k, s in local.subnets : k => s if s.tier == "app" }
  file_system_id  = aws_efs_file_system.saf.id
  subnet_id       = aws_subnet.this[each.key].id
  security_groups = [aws_security_group.this["efs"].id]
}

resource "aws_efs_access_point" "saf" {
  file_system_id = aws_efs_file_system.saf.id
  posix_user {
    uid = 65532
    gid = 65532
  }
  root_directory {
    path = "/saf"
    creation_info {
      owner_uid   = 65532
      owner_gid   = 65532
      permissions = "0700"
    }
  }
}

# ------------------------------------------------------------------------------------------------ Cloud Map
resource "aws_service_discovery_private_dns_namespace" "this" {
  name = local.namespace
  vpc  = aws_vpc.this.id
}

resource "aws_service_discovery_service" "this" {
  for_each = { for s, v in local.services : s => v if v.port != null }
  name     = each.key
  dns_config {
    namespace_id   = aws_service_discovery_private_dns_namespace.this.id
    routing_policy = "MULTIVALUE"
    dns_records {
      type = "A"
      ttl  = 10
    }
  }
}

# ------------------------------------------------------------------------------------------------ cluster y logs
resource "aws_ecs_cluster" "this" {
  name = var.name
  setting {
    name  = "containerInsights"
    value = "enabled"
  }
}

resource "aws_cloudwatch_log_group" "service" {
  for_each          = local.services
  name              = "/${var.name}/${each.key}"
  retention_in_days = 30
  kms_key_id        = aws_kms_key.logs.arn
}

# ------------------------------------------------------------------------------------------------ roles de ejecucion
# Uno por servicio: baja SU imagen, escribe SUS logs y lee SOLO sus secretos (el emulador evalua IAM: lo prueba S7).
resource "aws_iam_role" "execution" {
  for_each = local.services
  name     = "${var.name}-${each.key}-execution"
  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect = "Allow"
      Principal = merge({ Service = "ecs-tasks.amazonaws.com" },
      var.smoke_principal_arn == "" ? {} : { AWS = var.smoke_principal_arn })
      Action = "sts:AssumeRole"
    }]
  })
}

resource "aws_iam_role_policy" "execution" {
  for_each = local.services
  name     = "imagen-logs-secretos"
  role     = aws_iam_role.execution[each.key].id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      { Sid = "Token", Effect = "Allow", Action = ["ecr:GetAuthorizationToken"], Resource = "*" },
      {
        Sid      = "Imagenes"
        Effect   = "Allow"
        Action   = ["ecr:BatchGetImage", "ecr:GetDownloadUrlForLayer", "ecr:BatchCheckLayerAvailability"]
        Resource = [aws_ecr_repository.this[each.key].arn, aws_ecr_repository.this["pki-sync"].arn]
      },
      {
        Sid      = "Logs"
        Effect   = "Allow"
        Action   = ["logs:CreateLogStream", "logs:PutLogEvents"]
        Resource = "${aws_cloudwatch_log_group.service[each.key].arn}:*"
      },
      {
        Sid      = "SusSecretos"
        Effect   = "Allow"
        Action   = ["secretsmanager:GetSecretValue"]
        Resource = distinct([for v in values(local.task_secrets[each.key]) : split(":password::", v)[0]])
      },
      {
        Sid       = "DescifrarSusSecretos"
        Effect    = "Allow"
        Action    = ["kms:Decrypt"]
        Resource  = [aws_kms_key.domain["data"].arn]
        Condition = { StringEquals = { "kms:ViaService" = "secretsmanager.${var.region}.amazonaws.com" } }
      }
    ]
  })
}

resource "aws_iam_role_policy" "saf" {
  name = "montar-saf"
  role = aws_iam_role.task["acquirer-gateway"].id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Action    = ["elasticfilesystem:ClientMount", "elasticfilesystem:ClientWrite"]
      Resource  = aws_efs_file_system.saf.arn
      Condition = { StringEquals = { "elasticfilesystem:AccessPointArn" = aws_efs_access_point.saf.arn } }
    }]
  })
}

# Permisos de la tarea (no de la ejecucion): pki-sync lee el CRL; el vault usa su KEK (kms.tf) y la conciliacion su
# bucket (iam.tf).
resource "aws_iam_role_policy" "crl" {
  for_each = local.services
  name     = "leer-crl"
  role     = aws_iam_role.task[each.key].id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect   = "Allow"
      Action   = ["s3:GetObject"]
      Resource = "${aws_s3_bucket.crl.arn}/crl/*"
    }]
  })
}

# ------------------------------------------------------------------------------------------------ configuracion
locals {
  rds  = { for d, _ in local.databases : d => aws_db_instance.this[d] }
  jdbc = { for d, i in local.rds : d => "jdbc:postgresql://${i.address}:${i.port}/${d}?sslmode=verify-full&sslrootcert=/run/secrets/tls/rds-ca.pem" }
  # la contrasena del owner la administra RDS: secreto JSON, clave "password"
  master = { for d, i in local.rds : d => "${i.master_user_secret[0].secret_arn}:password::" }
  secret = { for k, s in aws_secretsmanager_secret.this : k => s.arn }
  url    = { for s, v in local.services : s => "https://${s}.${local.namespace}:${coalesce(v.port, v.mgmt)}" }

  common_env = {
    DEPLOY_ENV                   = "aws"
    AWS_REGION                   = var.region
    SWITCH_TLS_ENABLED           = "true"
    SWITCH_TLS_CERT              = "/run/secrets/tls/cert.pem"
    SWITCH_TLS_KEY               = "/run/secrets/tls/key.pem"
    SWITCH_TLS_CA                = "/run/secrets/tls/ca.pem"
    SWITCH_TLS_TERMINAL_CA       = "/run/secrets/tls/terminal-ca.pem"
    SWITCH_TLS_CRL               = "/run/secrets/crl/crl.pem"
    SWITCH_KAFKA_AUTH            = "mtls" # MSK: certificado (ADR 0036)
    KAFKA_BOOTSTRAP              = aws_msk_cluster.this.bootstrap_brokers_tls
    TRACING_SAMPLING_PROBABILITY = "0.1"
  }

  task_env = {
    "acquirer-gateway" = {
      TOKEN_VAULT_URL = local.url["token-vault"]
      GATEWAY_SAF_DIR = "/var/lib/mini-switch/saf"
    }
    "token-vault" = {
      VAULT_DB_URL         = local.jdbc["vault"]
      VAULT_DB_USER        = "vault_owner"
      VAULT_FLYWAY_ENABLED = "true"
      VAULT_KMS_KEY_ALIAS  = aws_kms_alias.vault_kek.name
    }
    "issuer-authorizer" = {
      ISSUER_DB_URL         = local.jdbc["issuer"]
      SPRING_FLYWAY_URL     = local.jdbc["issuer"]
      ISSUER_DB_USER        = "issuer_app"
      ISSUER_MIGRATOR_USER  = "issuer_owner"
      ISSUER_FLYWAY_ENABLED = "true"
      ISSUER_OUTBOX_RELAY   = "true"
      ISSUER_PIN_VAULT_URL  = local.url["token-vault"]
    }
    "switch-router" = {
      ISSUER_A_TARGET       = "issuer-authorizer.${local.namespace}:9090"
      ROUTER_DB_URL         = local.jdbc["router"]
      SPRING_FLYWAY_URL     = local.jdbc["router"]
      ROUTER_DB_USER        = "router_app"
      ROUTER_MIGRATOR_USER  = "router_owner"
      ROUTER_FLYWAY_ENABLED = "true"
    }
    "qr-service" = {
      ISSUER_A_TARGET    = "issuer-authorizer.${local.namespace}:9090"
      QR_DB_URL          = local.jdbc["qr"]
      SPRING_FLYWAY_URL  = local.jdbc["qr"]
      QR_DB_USER         = "qr_app"
      QR_MIGRATOR_USER   = "qr_owner"
      QR_FLYWAY_ENABLED  = "true"
      VALKEY_HOST        = aws_elasticache_replication_group.valkey.primary_endpoint_address
      WALLET_ISSUER      = "https://auth.${var.public_domain}/realms/mini-switch"
      WALLET_JWKS_URI    = "${local.url["keycloak"]}/realms/mini-switch/protocol/openid-connect/certs"
      QR_TRUSTED_PROXIES = join(",", [for k, s in local.subnets : s.cidr if s.tier == "public"]) # el ALB (ADR 0035)
    }
    "clearing-recon" = {
      ISSUER_A_TARGET       = "issuer-authorizer.${local.namespace}:9090"
      QR_URL                = local.url["qr-service"]
      RECON_CLEARING_BUCKET = aws_s3_bucket.clearing.id
      RECON_DB_URL          = local.jdbc["recon"]
      SPRING_FLYWAY_URL     = local.jdbc["recon"]
      RECON_DB_USER         = "recon_app"
      RECON_MIGRATOR_USER   = "recon_owner"
      RECON_FLYWAY_ENABLED  = "true"
      RECON_LEDGER_URL      = local.jdbc["issuer"]
      RECON_LEDGER_USER     = "recon_ro"
    }
    "keycloak" = {
      KC_HOSTNAME                     = "https://auth.${var.public_domain}"
      KC_HOSTNAME_BACKCHANNEL_DYNAMIC = "true"
      KC_HTTPS_CERTIFICATE_FILE       = "/run/secrets/tls/cert.pem"
      KC_HTTPS_CERTIFICATE_KEY_FILE   = "/run/secrets/tls/key.pem"
      KC_HTTPS_PROTOCOLS              = "TLSv1.3"
      KC_LOG_CONSOLE_OUTPUT           = "json"
      KC_DB_URL                       = "jdbc:postgresql://${local.rds["keycloak"].address}:5432/keycloak?sslmode=verify-full&sslrootcert=/run/secrets/tls/rds-ca.pem"
      KC_DB_USERNAME                  = "keycloak_owner"
    }
  }

  # Secretos por referencia (ARN): nunca un valor en la task definition (spec M6b B2).
  task_secrets = {
    "acquirer-gateway" = { PKI_SYNC_TLS_JSON = aws_secretsmanager_secret.tls["acquirer-gateway"].arn }
    "token-vault" = {
      PKI_SYNC_TLS_JSON = aws_secretsmanager_secret.tls["token-vault"].arn
      VAULT_DB_PASSWORD = local.master["vault"]
      VAULT_INDEX_KEY   = local.secret["token-vault/index-key"]
    }
    "issuer-authorizer" = {
      PKI_SYNC_TLS_JSON        = aws_secretsmanager_secret.tls["issuer-authorizer"].arn
      ISSUER_DB_PASSWORD       = local.secret["db/issuer_app"]
      ISSUER_MIGRATOR_PASSWORD = local.master["issuer"]
    }
    "switch-router" = {
      PKI_SYNC_TLS_JSON        = aws_secretsmanager_secret.tls["switch-router"].arn
      ROUTER_DB_PASSWORD       = local.secret["db/router_app"]
      ROUTER_MIGRATOR_PASSWORD = local.master["router"]
    }
    "qr-service" = {
      PKI_SYNC_TLS_JSON    = aws_secretsmanager_secret.tls["qr-service"].arn
      QR_DB_PASSWORD       = local.secret["db/qr_app"]
      QR_MIGRATOR_PASSWORD = local.master["qr"]
      QR_TOKEN_KEY         = local.secret["qr-service/token-key"]
      VALKEY_PASSWORD      = local.secret["valkey/qr-service-password"]
    }
    "clearing-recon" = {
      PKI_SYNC_TLS_JSON       = aws_secretsmanager_secret.tls["clearing-recon"].arn
      RECON_DB_PASSWORD       = local.secret["db/recon_app"]
      RECON_LEDGER_PASSWORD   = local.secret["db/recon_ro"]
      RECON_MIGRATOR_PASSWORD = local.master["recon"]
    }
    "keycloak" = {
      PKI_SYNC_TLS_JSON = aws_secretsmanager_secret.tls["keycloak"].arn
      KC_DB_PASSWORD    = local.master["keycloak"]
    }
  }

  # ECS no usa el HEALTHCHECK de la imagen: el mismo comando (readiness del puerto de management, docker/HealthCheck)
  health_check = {
    command = ["CMD", "/opt/java/bin/java", "-Xshare:off", "-XX:TieredStopAtLevel=1", "-XX:+UseSerialGC", "-Xmx16m",
    "-cp", "/opt/health", "HealthCheck"]
    interval    = 15
    timeout     = 5
    retries     = 3
    startPeriod = 180
  }
  keycloak_health = {
    command = ["CMD", "bash", "-c",
    "exec 3<>/dev/tcp/127.0.0.1/9000 && printf 'GET /health/ready HTTP/1.1\\r\\nHost: localhost\\r\\nConnection: close\\r\\n\\r\\n' >&3 && grep -q UP <&3"]
    interval    = 15
    timeout     = 5
    retries     = 3
    startPeriod = 180
  }

  # PKI_SYNC_TLS_JSON es solo de pki-sync; el resto, del servicio.
  app_secrets = { for s, m in local.task_secrets : s => { for k, v in m : k => v if k != "PKI_SYNC_TLS_JSON" } }
}

# ------------------------------------------------------------------------------------------------ task definitions
resource "aws_ecs_task_definition" "this" {
  for_each                 = local.services
  family                   = "${var.name}-${each.key}"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = each.value.cpu
  memory                   = each.value.memory
  execution_role_arn       = aws_iam_role.execution[each.key].arn
  task_role_arn            = aws_iam_role.task[each.key].arn
  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = "X86_64"
  }

  volume { name = "tls" }
  volume { name = "crl" }
  volume { name = "tmp" }
  dynamic "volume" {
    for_each = each.key == "keycloak" ? [1] : []
    content { name = "kcdata" } # temporales de Quarkus; los datos van a RDS
  }
  dynamic "volume" {
    for_each = each.key == "acquirer-gateway" ? [1] : []
    content {
      name = "saf"
      efs_volume_configuration {
        file_system_id     = aws_efs_file_system.saf.id
        transit_encryption = "ENABLED"
        authorization_config {
          access_point_id = aws_efs_access_point.saf.id
          iam             = "ENABLED"
        }
      }
    }
  }

  container_definitions = jsonencode([
    {
      name                   = "pki-sync"
      image                  = local.image["pki-sync"]
      essential              = true # sin CRL al dia la tarea no sirve: si muere, ECS la reemplaza
      readonlyRootFilesystem = true
      user                   = "65532"
      memoryReservation      = 128
      linuxParameters        = { capabilities = { drop = ["ALL"] }, initProcessEnabled = true }
      environment = [for k, v in {
        PKI_SYNC_CRL_BUCKET = aws_s3_bucket.crl.id
        PKI_SYNC_CA_ARNS    = join(",", [module.services_ca.arn, module.terminals_ca.arn])
        AWS_REGION          = var.region
      } : { name = k, value = v }]
      secrets     = [{ name = "PKI_SYNC_TLS_JSON", valueFrom = local.task_secrets[each.key]["PKI_SYNC_TLS_JSON"] }]
      healthCheck = local.health_check
      mountPoints = [{ sourceVolume = "tls", containerPath = "/run/secrets/tls" }, { sourceVolume = "crl", containerPath = "/run/secrets/crl" }, { sourceVolume = "tmp", containerPath = "/tmp" }]
      logConfiguration = {
        logDriver = "awslogs"
        options = { "awslogs-group" = aws_cloudwatch_log_group.service[each.key].name, "awslogs-region" = var.region,
        "awslogs-stream-prefix" = "pki-sync" }
      }
    },
    {
      name                   = each.key
      image                  = local.image[each.key]
      essential              = true
      readonlyRootFilesystem = true
      user                   = each.key == "keycloak" ? "1000" : "65532"
      linuxParameters        = { capabilities = { drop = ["ALL"] }, initProcessEnabled = true }
      dependsOn              = [{ containerName = "pki-sync", condition = "HEALTHY" }]
      healthCheck            = each.key == "keycloak" ? local.keycloak_health : local.health_check
      portMappings           = [for p in [each.value.port, each.value.mgmt] : { containerPort = p, protocol = "tcp" } if p != null]
      environment = [for k, v in merge(each.key == "keycloak" ? {} : local.common_env, local.task_env[each.key]) :
      { name = k, value = v }]
      secrets = [for k, v in local.app_secrets[each.key] : { name = k, valueFrom = v }]
      mountPoints = concat(
        [{ sourceVolume = "tls", containerPath = "/run/secrets/tls", readOnly = true },
          { sourceVolume = "crl", containerPath = "/run/secrets/crl", readOnly = true },
        { sourceVolume = "tmp", containerPath = "/tmp" }],
        each.key == "acquirer-gateway" ? [{ sourceVolume = "saf", containerPath = "/var/lib/mini-switch/saf" }] : [],
      each.key == "keycloak" ? [{ sourceVolume = "kcdata", containerPath = "/opt/keycloak/data" }] : [])
      logConfiguration = {
        logDriver = "awslogs"
        options = { "awslogs-group" = aws_cloudwatch_log_group.service[each.key].name, "awslogs-region" = var.region,
        "awslogs-stream-prefix" = "app" }
      }
    }
  ])
}

# ------------------------------------------------------------------------------------------------ servicios
locals {
  # Balanceador -> (servicio, puerto): los target groups de lb.tf
  lb_targets = {
    "nlb-8583" = { service = "acquirer-gateway", port = 8583 }
    "nlb-8092" = { service = "qr-service", port = 8092 }
    "nlb-8093" = { service = "clearing-recon", port = 8093 }
    "alb-qr"   = { service = "qr-service", port = 8092 }
    "alb-kc"   = { service = "keycloak", port = 8443 }
  }
}

resource "aws_ecs_service" "this" {
  for_each               = local.services
  name                   = each.key
  cluster                = aws_ecs_cluster.this.id
  task_definition        = aws_ecs_task_definition.this[each.key].arn
  desired_count          = var.desired_count
  launch_type            = "FARGATE"
  enable_execute_command = false # nadie entra a un contenedor
  propagate_tags         = "SERVICE"
  network_configuration {
    subnets          = local.subnet_ids["app"]
    security_groups  = [aws_security_group.this[each.key].id]
    assign_public_ip = false
  }
  deployment_circuit_breaker {
    enable   = true
    rollback = true
  }
  dynamic "service_registries" {
    for_each = each.value.port != null ? [1] : []
    content { registry_arn = aws_service_discovery_service.this[each.key].arn }
  }
  dynamic "load_balancer" {
    for_each = { for k, t in local.lb_targets : k => t if t.service == each.key }
    content {
      target_group_arn = aws_lb_target_group.this[load_balancer.key].arn
      container_name   = each.key
      container_port   = load_balancer.value.port
    }
  }
  depends_on = [aws_lb_listener.nlb, aws_lb_listener.alb]
}
