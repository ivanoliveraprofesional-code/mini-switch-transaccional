# token-vault (CDE)

Único lugar donde el PAN persiste, siempre cifrado.

- PAN: AES-256-GCM con DEK por registro (AAD = token); DEK envuelta por la KEK (`KeyEncryptionService`). Local:
  `LocalKeyEncryptionService`; con `vault.kms-key-alias`, `KmsKeyEncryptionService` (M6, ADR 0035): Encrypt/Decrypt
  por alias con contexto `purpose=token-vault-dek`, `kek_id = kms:<alias>`, sin fallback local si KMS no responde.
  `RoutingKeyEncryptionService` desenvuelve los registros viejos con su KEK (migracion). La KEK local y la clave del
  índice llegan por secreto, nunca del repo. Tests: `TokenVaultKmsIT` (A1-A3, aws-emulator).
- Idempotencia por `pan_index = HMAC-SHA256(clave_indice, PAN)` único. Nunca indexar ni buscar por PAN en claro.
- Token: mismo largo, BIN y últimos 4 preservados, nunca pasa Luhn (`TokenFormatProperties`).
- mTLS (ADR 0018): tokenizar solo `svc/acquirer-gateway` y `svc/demo-provisioner`; verificar PIN solo
  `svc/issuer-authorizer`. `/v1/detokenize` esta **cerrado** (allowlist vacia): todo intento es 403 y dispara la
  alerta `DetokenizationAbuse`. Habilitar un llamador exige un ADR.
- Destokenizar: auditado (tabla append-only) y con rate limit. La respuesta de `/v1/detokenize` contiene el PAN:
  nunca habilitar logging de requests/responses HTTP en este servicio.
