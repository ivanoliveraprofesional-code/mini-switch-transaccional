variable "region" {
  type    = string
  default = "us-east-1" # el emulador es una sola region
}

variable "emulator" {
  description = "true contra aws-emulator (scripts/aws.sh); false en una cuenta real"
  type        = bool
  default     = true
}

variable "name" {
  description = "Prefijo de los recursos"
  type        = string
  default     = "mini-switch"
}

variable "clearing_retention_days" {
  description = "Retencion COMPLIANCE del archivo de clearing. En AWS es irreversible: nadie la acorta, ni la cuenta raiz"
  type        = number
  default     = 7
  validation {
    condition     = var.clearing_retention_days >= 1
    error_message = "La retencion es de al menos un dia."
  }
}

variable "smoke_principal_arn" {
  description = "Principal que asume los roles de las tareas en los smoke tests (scripts/aws.sh); vacio en AWS real"
  type        = string
  default     = ""
}

variable "account_id" {
  description = "Cuenta para las politicas (el emulador es 000000000000)"
  type        = string
  default     = "000000000000"
}

variable "image_tag" {
  description = "Tag de las imagenes en ECR (inmutable)"
  type        = string
  default     = "0.1.0-SNAPSHOT"
}

variable "image_digests" {
  description = "Digest por imagen (sha256:...): si esta, la tarea pide <tag>@<digest>"
  type        = map(string)
  default     = {}
}

variable "public_domain" {
  description = "Dominio publico de la wallet: wallet.<dominio> (qr-service) y auth.<dominio> (Keycloak)"
  type        = string
  default     = "mini-switch.example"
}

variable "desired_count" {
  description = "Tareas por servicio (arquitectura §4: dos)"
  type        = number
  default     = 2
}
