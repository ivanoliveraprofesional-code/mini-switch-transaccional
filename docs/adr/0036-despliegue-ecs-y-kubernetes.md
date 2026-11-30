# ADR 0036 — Despliegue: topología AWS completa (ECS Fargate) en Terraform y el switch en Kubernetes con Helm

**Estado:** Propuesto (2026-11-29), pendiente de aceptación humana. Pedido humano: "seguí con el resto de la
implementación" después de M6a; Terraform y Helm son del agente. Spec: `docs/specs/M6b-despliegue.md`.

## Contexto
M6a (ADR 0035) dejó en Terraform lo que usan los adaptadores. El diseño (§4, diagrama 4) pide además red, bases,
Kafka, caché, contenedores, balanceadores y discovery. El spike de M6b mostró que **el RDS del emulador es una
traducción a SQLite** (sin secuencias, `ALTER TABLE ... ADD CONSTRAINT`, identity, advisory locks, `FOR UPDATE` ni
plpgsql): el esquema del switch no puede correr ahí. MSK sí habla Kafka de verdad; ECS acepta tareas y baja imágenes.

## Decisión
1. **Dos entornos de despliegue con roles distintos** (como ya decía el diseño, §3.16 y §6):
   - **aws-emulator**: la topología completa se despliega (apply, plan sin cambios, destroy) y se verifica lo
     desplegado leyendo las APIs (S5-S9): secretos solo por ARN, contenedores de solo lectura y no root, bases
     cifradas con TLS forzado y sin acceso público, el vault en la CDE, nada abierto a internet salvo los
     balanceadores, cada tarea leyendo solo su certificado (el emulador evalúa IAM), RDS por TLS 1.3 y MSK por TLS.
   - **Kubernetes (kind) con Helm**: el switch completo corre, con las mismas imágenes y los mismos archivos de
     configuración que el Compose, Pod Security `restricted` forzado y la segmentación del Compose como
     `NetworkPolicy` (probada por la negativa).
2. **Topología AWS**: VPC de tres capas en dos zonas + subredes propias para la base del vault; las tareas sin salida
   a internet (endpoints de VPC para ECR, logs, secretos, KMS, STS y la CA; S3 por gateway); un security group por
   componente con reglas **por flujo** (origen → destino:puerto, referenciando SG), derivadas de una sola tabla
   (`locals.tf`). CMK por dominio (datos, CDE, logs, además de las de M6a). Flow logs cifrados.
3. **ECS**: un servicio por componente, dos tareas, sin `execute-command`; un **rol de ejecución por servicio** que
   solo lee sus secretos; los secretos solo por ARN. El SAF del gateway en **EFS** (sobrevive a la tarea, ADR 0007).
4. **pki-sync** (`tools/pki-sync`, una imagen más con el mismo Dockerfile): ECS solo inyecta secretos como variables y
   `switch-tls` lee archivos. El sidecar escribe el certificado de la tarea (de **su** secreto) y mantiene al día el
   CRL de las CA privadas (de S3); el servicio arranca cuando pki-sync está listo (`dependsOn HEALTHY`) y relee el CRL
   sin reiniciar. `switch-tls` no cambia. Alternativa descartada: material por variables de entorno en `switch-tls`
   (cambiar el módulo de seguridad más crítico para un detalle de ECS, y el CRL igual necesitaba un refresco).
5. **Bases en AWS**: RDS no autentica por certificado de cliente: TLS `verify-full` contra la CA de RDS + usuario y
   contraseña por servicio. La del owner la **administra RDS** en Secrets Manager (`manage_master_user_password`: no
   pasa por Terraform); las de los usuarios de aplicación, efímeras + write-only.
6. **MSK**: autenticación por **certificado** de la CA privada de servicios (`switch.kafka.auth=mtls`). MSK hace TLS de
   cliente o SCRAM en listeners distintos, no los dos en una conexión: se queda el certificado (la identidad es el
   certificado, invariante 9). En el Compose sigue certificado + SCRAM (default `scram`).
7. **Entradas**: NLB TCP (passthrough) para lo que termina mTLS en el servicio (ISO 8583, terminales QR, journal) y
   ALB HTTPS (TLS 1.3, `drop_invalid_header_fields`) para la wallet, con reglas por host (wallet → qr-service, auth →
   Keycloak). qr-service confía en `X-Forwarded-*` solo desde las subredes públicas (ADR 0035).
8. **Helm** (`deploy/helm/mini-switch`): un template genérico (Deployment/StatefulSet/Job + Service) y `values.yaml`
   como traducción del Compose. Los secretos y la configuración **no** van en el chart: `scripts/k8s.sh` los crea desde
   `deploy/compose/.env`, `deploy/compose/pki` (nunca las claves de las CA) y `deploy/compose/<dir>`. NetworkPolicy:
   todo denegado y, por cada red del Compose, sus miembros se hablan (un pod en dos redes, como un contenedor de
   Docker en dos redes).

## Hallazgos del emulador (1.0.826)
- RDS: SQLite detrás del protocolo de Postgres (ver Contexto). `master_user_secret_kms_key_id` con una CMK propia hace
  fallar la creación del secreto (`InternalFailure`) y el provider espera 40 minutos: el secreto usa la clave
  administrada de Secrets Manager.
- ACM con CA privada: la CA tiene que durar más que la hoja (13 meses): con una raíz de 1 año, `PCA_INVALID_DURATION`
  (igual en AWS). Raíces de 10 años; las hojas mTLS siguen siendo de 30/90 días.
- Devuelve la referencia de un SG como `<cuenta>/sg-…` y el puerto de su listener en vez del de Valkey: sin
  `ignore_changes` el plan nunca queda vacío. No oculta cambios reales (ver los comentarios en el código).
- El listado de VPCs omite las creadas; por id aparecen.

## Consecuencias
- Una imagen más (pki-sync, ~128 MB de memoria por tarea).
- Dos etapas del pipeline: `aws` crece (≈300 recursos) y `k8s` (kind, ~8 GB) usa los puertos del Compose: va después
  de las etapas que lo usan.
- Pendiente para una cuenta real: los topics y las ACL de MSK (en el Compose los crea `kafka-init`), el bundle de la
  CA de RDS en el secreto de cada tarea (`rdsCa`, lo lee pki-sync) y un certificado público para el ALB.
