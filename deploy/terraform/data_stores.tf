# Bases, Kafka y cache (arquitectura §4). Todo cifrado con su CMK, TLS obligatorio y sin acceso publico.

# ------------------------------------------------------------------------------------------------ RDS PostgreSQL
resource "aws_db_subnet_group" "this" {
  for_each   = toset(["data", "cde"])
  name       = "${var.name}-${each.key}"
  subnet_ids = local.subnet_ids[each.key]
}

# TLS obligatorio y solo 1.3, como los Postgres del Compose (ADR 0018). Sin certificado de cliente: RDS no autentica
# por certificado; cada servicio usa su usuario y su contrasena de Secrets Manager (spec M6b).
resource "aws_db_parameter_group" "pg17" {
  name   = "${var.name}-pg17"
  family = "postgres17"
  parameter {
    name  = "rds.force_ssl"
    value = "1"
  }
  parameter {
    name  = "ssl_min_protocol_version"
    value = "TLSv1.3"
  }
  parameter {
    name  = "log_connections"
    value = "1"
  }
}

resource "aws_db_instance" "this" {
  for_each                    = local.databases
  identifier                  = "${var.name}-${each.key}"
  db_name                     = each.key
  engine                      = "postgres"
  engine_version              = "17.4"
  instance_class              = "db.t4g.small"
  allocated_storage           = 20
  storage_type                = "gp3"
  storage_encrypted           = true
  kms_key_id                  = aws_kms_key.domain[each.value.cde ? "cde" : "data"].arn
  username                    = "${each.key}_owner"
  manage_master_user_password = true # la contrasena la genera y rota RDS en Secrets Manager: no pasa por Terraform
  # master_user_secret_kms_key_id: con la CMK de datos, aws-emulator 1.0.826 no crea el secreto (InternalFailure, M6b):
  # el secreto queda con la clave administrada de Secrets Manager.
  db_subnet_group_name                = aws_db_subnet_group.this[each.value.cde ? "cde" : "data"].name
  vpc_security_group_ids              = [aws_security_group.this["db-${each.key}"].id]
  parameter_group_name                = aws_db_parameter_group.pg17.name
  publicly_accessible                 = false
  iam_database_authentication_enabled = true
  backup_retention_period             = 7
  copy_tags_to_snapshot               = true
  deletion_protection                 = !var.emulator
  skip_final_snapshot                 = var.emulator
  final_snapshot_identifier           = var.emulator ? null : "${var.name}-${each.key}-final"
  performance_insights_enabled        = !var.emulator
  performance_insights_kms_key_id     = var.emulator ? null : aws_kms_key.domain["data"].arn
  auto_minor_version_upgrade          = true
  enabled_cloudwatch_logs_exports     = ["postgresql"]
}

# ------------------------------------------------------------------------------------------------ MSK
# TLS en transito (cliente-broker y entre brokers), cifrado en reposo con la CMK de datos. Autenticacion por
# certificado de la CA privada de servicios (el principal es el DN del certificado: CN=<servicio>); sin texto plano.
resource "aws_msk_configuration" "this" {
  name           = "${var.name}-kafka"
  kafka_versions = ["3.9.x"]
  server_properties = join("\n", [
    "auto.create.topics.enable=false",
    "allow.everyone.if.no.acl.found=false",
    "min.insync.replicas=2",
    "default.replication.factor=2",
  ])
}

resource "aws_cloudwatch_log_group" "kafka" {
  name              = "/${var.name}/kafka"
  retention_in_days = 30
  kms_key_id        = aws_kms_key.logs.arn
}

resource "aws_msk_cluster" "this" {
  cluster_name           = var.name
  kafka_version          = "3.9.x"
  number_of_broker_nodes = 2
  broker_node_group_info {
    instance_type   = "kafka.t3.small"
    client_subnets  = local.subnet_ids["data"]
    security_groups = [aws_security_group.this["kafka"].id]
    storage_info {
      ebs_storage_info { volume_size = 20 }
    }
  }
  configuration_info {
    arn      = aws_msk_configuration.this.arn
    revision = aws_msk_configuration.this.latest_revision
  }
  client_authentication {
    unauthenticated = false
    tls { certificate_authority_arns = [module.services_ca.arn] }
  }
  encryption_info {
    encryption_at_rest_kms_key_arn = aws_kms_key.domain["data"].arn
    encryption_in_transit {
      client_broker = "TLS"
      in_cluster    = true
    }
  }
  logging_info {
    broker_logs {
      cloudwatch_logs {
        enabled   = true
        log_group = aws_cloudwatch_log_group.kafka.name
      }
    }
  }
}

# ------------------------------------------------------------------------------------------------ ElastiCache (Valkey)
# Rate limiting y jti de DPoP (ADR 0034): vida corta, no es de consistencia. TLS + AUTH; el token sale del secreto
# de M6a (efimero: ni en el plan ni en el estado).
resource "aws_elasticache_subnet_group" "this" {
  name       = "${var.name}-valkey"
  subnet_ids = local.subnet_ids["data"]
}

ephemeral "aws_secretsmanager_secret_version" "valkey" {
  secret_id  = aws_secretsmanager_secret.this["valkey/qr-service-password"].id
  depends_on = [aws_secretsmanager_secret_version.this]
}

resource "aws_elasticache_replication_group" "valkey" {
  replication_group_id       = "${var.name}-valkey"
  description                = "${var.name}: rate limiting y jti de DPoP de qr-service"
  engine                     = "valkey"
  engine_version             = "8.0"
  node_type                  = "cache.t4g.micro"
  num_cache_clusters         = 1
  port                       = 6379
  subnet_group_name          = aws_elasticache_subnet_group.this.name
  security_group_ids         = [aws_security_group.this["valkey"].id]
  transit_encryption_enabled = true
  at_rest_encryption_enabled = true
  kms_key_id                 = aws_kms_key.domain["data"].arn
  auth_token_wo              = ephemeral.aws_secretsmanager_secret_version.valkey.secret_string
  auth_token_wo_version      = local.secret_version
  snapshot_retention_limit   = 0 # sin persistencia: todo es de vida corta (ADR 0034)
  automatic_failover_enabled = false
  # aws-emulator devuelve el puerto de su listener (no 6379) y forzaria reemplazarlo en cada plan.
  lifecycle { ignore_changes = [port] }
}
