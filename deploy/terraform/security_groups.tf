# Un security group por componente, sin reglas por defecto: cada flujo de local.flows abre la entrada en el destino y
# la salida en el origen, referenciando el SG (no rangos de IP). Lo publico son solo los listeners de los balanceadores.
resource "aws_security_group" "this" {
  for_each               = toset(local.sg_names)
  name                   = "${var.name}-${each.key}"
  description            = "${var.name}: ${each.key}"
  vpc_id                 = aws_vpc.this.id
  revoke_rules_on_delete = true
}

locals {
  flow_rules = { for f in local.all_flows : "${f.from}->${f.to}:${f.port}" => f }
}

resource "aws_vpc_security_group_ingress_rule" "flow" {
  for_each                     = local.flow_rules
  security_group_id            = aws_security_group.this[each.value.to].id
  referenced_security_group_id = aws_security_group.this[each.value.from].id
  ip_protocol                  = "tcp"
  from_port                    = each.value.port
  to_port                      = each.value.port
  description                  = "desde ${each.value.from}"
  # aws-emulator 1.0.826 devuelve la referencia como "<cuenta>/sg-..." y el plan nunca queda vacio. Ignorarla no oculta
  # cambios: el origen y el destino estan en la clave del for_each (cambiar un flujo es otro recurso).
  lifecycle { ignore_changes = [referenced_security_group_id] }
}

resource "aws_vpc_security_group_egress_rule" "flow" {
  for_each                     = local.flow_rules
  security_group_id            = aws_security_group.this[each.value.from].id
  referenced_security_group_id = aws_security_group.this[each.value.to].id
  ip_protocol                  = "tcp"
  from_port                    = each.value.port
  to_port                      = each.value.port
  description                  = "hacia ${each.value.to}"
  # aws-emulator 1.0.826 devuelve la referencia como "<cuenta>/sg-..." y el plan nunca queda vacio. Ignorarla no oculta
  # cambios: el origen y el destino estan en la clave del for_each (cambiar un flujo es otro recurso).
  lifecycle { ignore_changes = [referenced_security_group_id] }
}

# Health checks de los balanceadores al puerto de management de sus destinos.
locals {
  health_flows = {
    for f in local.flows : "${f.from}->${f.to}:mgmt" => { from = f.from, to = f.to, port = local.services[f.to].mgmt }
    if contains(["alb", "nlb"], f.from)
  }
}

resource "aws_vpc_security_group_ingress_rule" "health" {
  for_each                     = local.health_flows
  security_group_id            = aws_security_group.this[each.value.to].id
  referenced_security_group_id = aws_security_group.this[each.value.from].id
  ip_protocol                  = "tcp"
  from_port                    = each.value.port
  to_port                      = each.value.port
  description                  = "health check desde ${each.value.from}"
  # aws-emulator 1.0.826 devuelve la referencia como "<cuenta>/sg-..." y el plan nunca queda vacio. Ignorarla no oculta
  # cambios: el origen y el destino estan en la clave del for_each (cambiar un flujo es otro recurso).
  lifecycle { ignore_changes = [referenced_security_group_id] }
}

resource "aws_vpc_security_group_egress_rule" "health" {
  for_each                     = local.health_flows
  security_group_id            = aws_security_group.this[each.value.from].id
  referenced_security_group_id = aws_security_group.this[each.value.to].id
  ip_protocol                  = "tcp"
  from_port                    = each.value.port
  to_port                      = each.value.port
  description                  = "health check hacia ${each.value.to}"
  # aws-emulator 1.0.826 devuelve la referencia como "<cuenta>/sg-..." y el plan nunca queda vacio. Ignorarla no oculta
  # cambios: el origen y el destino estan en la clave del for_each (cambiar un flujo es otro recurso).
  lifecycle { ignore_changes = [referenced_security_group_id] }
}

# Tareas -> endpoints de AWS (443) y S3 por el endpoint de gateway (prefix list).
resource "aws_vpc_security_group_ingress_rule" "endpoints" {
  for_each                     = local.services
  security_group_id            = aws_security_group.this["endpoints"].id
  referenced_security_group_id = aws_security_group.this[each.key].id
  ip_protocol                  = "tcp"
  from_port                    = 443
  to_port                      = 443
  description                  = "APIs de AWS desde ${each.key}"
  # aws-emulator 1.0.826 devuelve la referencia como "<cuenta>/sg-..." y el plan nunca queda vacio. Ignorarla no oculta
  # cambios: el origen y el destino estan en la clave del for_each (cambiar un flujo es otro recurso).
  lifecycle { ignore_changes = [referenced_security_group_id] }
}

resource "aws_vpc_security_group_egress_rule" "endpoints" {
  for_each                     = local.services
  security_group_id            = aws_security_group.this[each.key].id
  referenced_security_group_id = aws_security_group.this["endpoints"].id
  ip_protocol                  = "tcp"
  from_port                    = 443
  to_port                      = 443
  description                  = "APIs de AWS"
  # aws-emulator 1.0.826 devuelve la referencia como "<cuenta>/sg-..." y el plan nunca queda vacio. Ignorarla no oculta
  # cambios: el origen y el destino estan en la clave del for_each (cambiar un flujo es otro recurso).
  lifecycle { ignore_changes = [referenced_security_group_id] }
}

resource "aws_vpc_security_group_egress_rule" "s3" {
  for_each          = local.services
  security_group_id = aws_security_group.this[each.key].id
  prefix_list_id    = aws_vpc_endpoint.s3.prefix_list_id
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443
  description       = "S3 (capas de ECR, archivo de clearing, CRL) por el endpoint de gateway"
}

# Lo unico abierto a internet: los listeners publicos. Terminales (NLB) y wallet (ALB).
locals {
  public_listeners = {
    "nlb-8583" = { sg = "nlb", port = 8583 }
    "nlb-8092" = { sg = "nlb", port = 8092 }
    "nlb-8093" = { sg = "nlb", port = 8093 }
    "alb-443"  = { sg = "alb", port = 443 }
  }
}

#trivy:ignore:AVD-AWS-0107 listener publico por diseno (terminales y wallet); detras, mTLS o token DPoP
resource "aws_vpc_security_group_ingress_rule" "public" {
  for_each          = local.public_listeners
  security_group_id = aws_security_group.this[each.value.sg].id
  cidr_ipv4         = "0.0.0.0/0"
  ip_protocol       = "tcp"
  from_port         = each.value.port
  to_port           = each.value.port
  description       = "listener publico ${each.key}"
}
