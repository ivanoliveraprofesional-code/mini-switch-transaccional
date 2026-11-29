# Roles de las tareas que usan AWS (M6b los asigna en ECS). Minimo privilegio. aws-emulator 1.0.826 evalua las
# politicas de clave de KMS (no las de IAM en general): la de la KEK del vault se prueba de verdad (scripts/aws.sh).
#
# smoke_principal_arn: quien hace de la tarea en los smoke tests (en el emulador, su unico usuario) puede asumir el
# rol, como lo haria ECS. Vacio en una cuenta real.
locals {
  tasks = ["token-vault", "clearing-recon"]
}

resource "aws_iam_role" "task" {
  for_each = toset(local.tasks)
  name     = "${var.name}-${each.key}-task"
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

resource "aws_iam_role_policy" "clearing_recon" {
  name = "archivo-de-clearing"
  role = aws_iam_role.task["clearing-recon"].id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Sid      = "EscribirElArchivo"
        Effect   = "Allow"
        Action   = ["s3:PutObject"]
        Resource = "${aws_s3_bucket.clearing.arn}/clearing/*"
      },
      {
        Sid      = "VerificarElLockAlArrancar"
        Effect   = "Allow"
        Action   = ["s3:GetBucketVersioning", "s3:GetBucketObjectLockConfiguration"]
        Resource = aws_s3_bucket.clearing.arn
      },
      {
        Sid      = "CifrarElArchivoPorS3"
        Effect   = "Allow"
        Action   = ["kms:GenerateDataKey", "kms:Decrypt"]
        Resource = aws_kms_key.clearing.arn
      }
    ]
  })
}
