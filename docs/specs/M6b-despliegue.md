# M6b — Despliegue: topología AWS completa en Terraform y el switch en Kubernetes con Helm

> Estado: **implementada** (2026-11-30), pendiente de aceptación humana. B1-B8 con pruebas. Pedido humano: "mergeá y en una nueva rama seguí con el resto de la
> implementación"; Terraform y Helm son del agente. Sigue a M6a (`M6-aws.md`, ADR 0035). ADR 0036.

## Problema
M6a declaró en Terraform solo lo que usan los adaptadores (KMS, S3, CA privadas, roles, secretos). Falta el resto del
diagrama 4 (red, bases, Kafka, caché, contenedores, balanceadores, discovery) y no hay forma de desplegar el switch
fuera del Compose.

## Spike del emulador (aws-emulator 1.0.826, 2026-11-29)

| Servicio | Resultado |
|---|---|
| RDS PostgreSQL | Habla el protocolo de Postgres con TLS 1.3 y crea roles, pero es una traducción sobre SQLite: no hay secuencias, `ALTER TABLE ... ADD CONSTRAINT`, columnas identity, advisory locks, `FOR UPDATE` ni funciones plpgsql (triggers). **El esquema del switch no corre ahí.** |
| MSK (provisionado) | Kafka real para un cliente: crea un topic, produce y consume (bootstrap plano y TLS). |
| ECS Fargate | Acepta clusters, task definitions y `run-task`, y **baja la imagen** (corre las tareas dentro del emulador, con su límite de 2 GB). |
| ElastiCache (Valkey) | Plano de control OK; el de datos no respondió con TLS ni sin TLS. |
| ELBv2 (NLB/ALB), Cloud Map, ECR, EC2 (VPC, subredes, SG) | Plano de control OK. |

## Decisiones
- **[DECISIÓN DEL AGENTE]** El emulador prueba **que la infraestructura se despliega** (apply, plan sin cambios,
  destroy) y lo que tiene plano de datos real; **no corre el switch** (sus bases no pueden: RDS es SQLite). Es lo que
  ya decía el diseño (§3.16, §6): el emulador para infraestructura e integraciones, otro entorno para correr todo.
- **[DECISIÓN DEL AGENTE]** El switch desplegado corre en **Kubernetes (kind) con Helm**, con las mismas imágenes que el
  Compose. El diseño ya preveía `kind` + Helm para simular OpenShift/Kubernetes (`proyecto-mini-switch-transaccional.md`).
- En AWS las bases son RDS: **TLS obligatorio y un usuario por servicio, sin certificado de cliente** (RDS no autentica
  por certificado). Los servicios verifican el servidor (`verify-full` con la CA de RDS) y se autentican con su
  contraseña de Secrets Manager. En Compose y Kubernetes sigue el certificado por rol (ADR 0018 etapa 3).
- Kafka en AWS: MSK con TLS de cliente por la CA privada de servicios + SCRAM, como el broker del Compose.

## Alcance
1. **Terraform** (`deploy/terraform`): VPC de tres capas (pública: balanceadores; app: tareas; datos: bases, Kafka,
   caché) en dos zonas, security groups por servicio (denegar por defecto, solo los flujos del diagrama), ECR
   inmutable con escaneo, las 6 bases RDS (TLS forzado, cifradas con KMS, contraseña maestra administrada por Secrets
   Manager), MSK (TLS + mTLS de la CA privada + SCRAM, cifrado con KMS), ElastiCache Valkey (TLS + AUTH), ECS (cluster,
   una task definition y un servicio por componente, dos tareas, secretos por referencia, filesystem de solo lectura,
   usuario no root, logs a CloudWatch con KMS), Cloud Map, NLB TCP 8583 al gateway y ALB HTTPS 443 a la wallet.
2. **Smoke del emulador** (etapa `aws`): además de S1-S4, la configuración desplegada leída de las APIs (no del plan):
   ninguna task definition con un secreto en claro, todas las bases cifradas y con TLS forzado, MSK sin texto plano,
   servicios con dos tareas; y los planos de datos reales: RDS por TLS 1.3, MSK por TLS.
3. **Helm** (`deploy/helm/mini-switch`): el switch completo (servicios + Postgres, Kafka, Valkey y Keycloak con TLS),
   las mismas imágenes, `NetworkPolicy` equivalentes a las redes del Compose, Pod Security `restricted`, probes por el
   puerto de management. Los secretos y la PKI no van en el chart: los crea el script.
4. **`scripts/k8s.sh`** (etapa `k8s`): cluster kind limpio, imágenes cargadas, secretos, `helm install --wait`, la demo de
   humo (retiro aprobado, QR, clearing), una `NetworkPolicy` probada por la negativa, y el cluster se borra.

## Fuera de alcance
Pentest, Renovate/Dependabot (decisión del humano), AWS real, EKS, multi-AZ real (el emulador es una zona lógica).

## Criterios de aceptación
- **B1** `terraform apply` de toda la topología en el emulador; un segundo plan sin cambios; `destroy` deja solo el
  bucket con versiones retenidas.
- **B2** Ninguna task definition desplegada tiene una variable de entorno con un secreto: todos van por `secrets`
  (ARN de Secrets Manager).
- **B3** Las bases desplegadas: cifradas con KMS, TLS forzado, sin acceso público; la del vault en su subred y su SG.
- **B4** RDS acepta TLS 1.3; MSK produce y consume por TLS.
- **B5** Los security groups no tienen `0.0.0.0/0` de entrada salvo los listeners públicos de los balanceadores.
- **B6** `helm lint` y `helm template` sin errores; los manifiestos cumplen Pod Security `restricted`.
- **B7** En kind: todos los pods listos, un retiro aprobado de punta a punta, una QR y el clearing del día.
- **B8** En kind, una `NetworkPolicy` corta un flujo que el diseño prohíbe (p. ej. qr-service → base del vault).
