# VPC de tres capas (arquitectura §3.15) en dos zonas: publica (balanceadores), app (tareas, sin salida a internet:
# las APIs de AWS por endpoints de VPC) y datos (bases, Kafka, cache). La base del vault (CDE) en subredes propias.
resource "aws_vpc" "this" {
  cidr_block           = "10.20.0.0/16"
  enable_dns_support   = true
  enable_dns_hostnames = true
  tags                 = { Name = var.name }
}

locals {
  tiers = {
    public = { offset = 0, public = true }
    app    = { offset = 10, public = false }
    data   = { offset = 20, public = false }
    cde    = { offset = 30, public = false }
  }
  subnets = merge([for t, v in local.tiers : {
    for i, az in local.azs : "${t}-${i}" => { tier = t, az = az, cidr = "10.20.${v.offset + i}.0/24", public = v.public }
  }]...)
}

resource "aws_subnet" "this" {
  for_each                = local.subnets
  vpc_id                  = aws_vpc.this.id
  cidr_block              = each.value.cidr
  availability_zone       = each.value.az
  map_public_ip_on_launch = false # ni siquiera en la publica: los balanceadores no lo necesitan
  tags                    = { Name = "${var.name}-${each.key}", tier = each.value.tier }
}

locals {
  subnet_ids = { for t in keys(local.tiers) : t => [for k, s in aws_subnet.this : s.id if local.subnets[k].tier == t] }
}

resource "aws_internet_gateway" "this" {
  vpc_id = aws_vpc.this.id
}

resource "aws_route_table" "public" {
  vpc_id = aws_vpc.this.id
  route {
    cidr_block = "0.0.0.0/0"
    gateway_id = aws_internet_gateway.this.id
  }
}

resource "aws_route_table" "private" {
  vpc_id = aws_vpc.this.id # sin ruta a internet: solo la VPC y los endpoints
}

resource "aws_route_table_association" "this" {
  for_each       = local.subnets
  subnet_id      = aws_subnet.this[each.key].id
  route_table_id = each.value.public ? aws_route_table.public.id : aws_route_table.private.id
}

# Las tareas no salen a internet: ECR, logs, secretos, KMS, STS y la CA privada por endpoints de interfaz; S3 por el
# de gateway (las capas de ECR viven en S3).
locals {
  interface_endpoints = ["ecr.api", "ecr.dkr", "logs", "secretsmanager", "kms", "sts", "acm-pca"]
}

resource "aws_vpc_endpoint" "interface" {
  for_each            = toset(local.interface_endpoints)
  vpc_id              = aws_vpc.this.id
  service_name        = "com.amazonaws.${var.region}.${each.key}"
  vpc_endpoint_type   = "Interface"
  subnet_ids          = local.subnet_ids["app"]
  security_group_ids  = [aws_security_group.this["endpoints"].id]
  private_dns_enabled = true
}

resource "aws_vpc_endpoint" "s3" {
  vpc_id            = aws_vpc.this.id
  service_name      = "com.amazonaws.${var.region}.s3"
  vpc_endpoint_type = "Gateway"
  route_table_ids   = [aws_route_table.private.id]
}

# Flow logs de toda la VPC (rechazos incluidos) a CloudWatch, cifrados.
resource "aws_cloudwatch_log_group" "flow" {
  name              = "/${var.name}/vpc-flow"
  retention_in_days = 30
  kms_key_id        = aws_kms_key.logs.arn
}

resource "aws_iam_role" "flow" {
  name = "${var.name}-vpc-flow"
  assume_role_policy = jsonencode({
    Version   = "2012-10-17"
    Statement = [{ Effect = "Allow", Principal = { Service = "vpc-flow-logs.amazonaws.com" }, Action = "sts:AssumeRole" }]
  })
}

resource "aws_iam_role_policy" "flow" {
  name = "escribir-flow-logs"
  role = aws_iam_role.flow.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect   = "Allow"
      Action   = ["logs:CreateLogStream", "logs:PutLogEvents", "logs:DescribeLogStreams"]
      Resource = "${aws_cloudwatch_log_group.flow.arn}:*"
    }]
  })
}

resource "aws_flow_log" "this" {
  vpc_id          = aws_vpc.this.id
  traffic_type    = "ALL"
  log_destination = aws_cloudwatch_log_group.flow.arn
  iam_role_arn    = aws_iam_role.flow.arn
}
