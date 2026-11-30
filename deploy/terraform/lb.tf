# Entradas (arquitectura §3.12): NLB TCP para lo que termina mTLS en el servicio (ISO 8583, terminales QR, journal) y
# ALB HTTPS para la wallet (token DPoP; ADR 0035: qr-service solo confia en X-Forwarded-* de las subredes del ALB).

#trivy:ignore:AVD-AWS-0053 entrada publica por diseno: terminales; el mTLS lo termina cada servicio
resource "aws_lb" "nlb" {
  name                             = "${var.name}-terminales"
  load_balancer_type               = "network"
  internal                         = false
  subnets                          = local.subnet_ids["public"]
  security_groups                  = [aws_security_group.this["nlb"].id]
  enable_cross_zone_load_balancing = true
  enable_deletion_protection       = !var.emulator
}

#trivy:ignore:AVD-AWS-0053 entrada publica por diseno: la wallet
resource "aws_lb" "alb" {
  name                       = "${var.name}-wallet"
  load_balancer_type         = "application"
  internal                   = false
  subnets                    = local.subnet_ids["public"]
  security_groups            = [aws_security_group.this["alb"].id]
  drop_invalid_header_fields = true
  enable_deletion_protection = !var.emulator
}

resource "aws_lb_target_group" "this" {
  for_each    = local.lb_targets
  name        = "${var.name}-${each.key}"
  port        = each.value.port
  protocol    = startswith(each.key, "nlb") ? "TCP" : "HTTPS"
  target_type = "ip"
  vpc_id      = aws_vpc.this.id
  health_check {
    port     = tostring(local.services[each.value.service].mgmt)
    protocol = "HTTP"
    path     = each.value.service == "keycloak" ? "/health/ready" : "/actuator/health/readiness"
  }
}

resource "aws_lb_listener" "nlb" {
  for_each          = { for k, t in local.lb_targets : k => t if startswith(k, "nlb") }
  load_balancer_arn = aws_lb.nlb.arn
  port              = each.value.port
  protocol          = "TCP" # TLS passthrough: el mTLS (y la identidad) los termina el servicio, no el balanceador
  default_action {
    type             = "forward"
    target_group_arn = aws_lb_target_group.this[each.key].arn
  }
}

# Certificado del ALB: de la CA privada de servicios (en una cuenta real, uno publico de ACM para el dominio).
resource "aws_acm_certificate" "wallet" {
  domain_name               = "wallet.${var.public_domain}"
  subject_alternative_names = ["auth.${var.public_domain}"]
  certificate_authority_arn = module.services_ca.arn
  key_algorithm             = "EC_prime256v1" # gitleaks:allow (nombre del algoritmo, no una clave)
}

resource "aws_lb_listener" "alb" {
  load_balancer_arn = aws_lb.alb.arn
  port              = 443
  protocol          = "HTTPS"
  ssl_policy        = "ELBSecurityPolicy-TLS13-1-2-2021-06"
  certificate_arn   = aws_acm_certificate.wallet.arn
  default_action {
    type = "fixed-response"
    fixed_response {
      content_type = "application/json"
      message_body = "{\"error\":\"not_found\"}"
      status_code  = "404"
    }
  }
}

resource "aws_lb_listener_rule" "alb" {
  for_each     = { "alb-qr" = "wallet", "alb-kc" = "auth" }
  listener_arn = aws_lb_listener.alb.arn
  priority     = each.key == "alb-qr" ? 10 : 20
  action {
    type             = "forward"
    target_group_arn = aws_lb_target_group.this[each.key].arn
  }
  condition {
    host_header { values = ["${each.value}.${var.public_domain}"] }
  }
}
