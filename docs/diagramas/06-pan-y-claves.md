# 06 — Dónde vive el PAN y qué claves protegen cada tramo

Diseño objetivo completo (KMS, DUKPT, control dual): pestaña 5 del `.drawio`. Esto es lo implementado.

```mermaid
flowchart LR
    subgraph TERM["Terminal"]
        P1["PAN en claro<br/>PIN cifrado bajo TPK<br/>MAC con TAK (AES-CMAC)<br/>certificado terminal/ID"]
    end
    subgraph CDE["CDE"]
        GW["gateway: tipo Pan<br/>nunca loguea ISOMsg"]
        TV["token-vault:<br/>PAN cifrado AES-256-GCM<br/>DEK envuelta por KEK<br/>PVV del PIN"]
        HSM["hsm-mock: claves por KeyAlias<br/>DevKeys solo dev/test"]
    end
    subgraph FUERA["Fuera del CDE: solo PanToken"]
        RT["switch-router"]
        IS["issuer-authorizer"]
        QR["qr-service"]
        CR["clearing-recon"]
        LOGS["logs de todos los servicios<br/>PanSafeJsonEncoder enmascara todo campo"]
    end
    P1 -- "TLS 1.3 mTLS" --> GW
    GW <--> TV
    GW <--> HSM
    GW -- "token + PIN bajo ZPK" --> RT --> IS
    IS -- "verificar PIN (red pin)" --> TV
    QR --> IS
    CR --> IS
```

| Clave (alias o archivo) | Uso | Dónde |
|---|---|---|
| TAK por terminal | MAC terminal ↔ gateway (solo hex en mayúsculas: la codificación canónica) | hsm-mock |
| TPK por terminal | PIN block ISO 9564-0 en la terminal | hsm-mock |
| ZPK | PIN en la zona switch ↔ emisor | hsm-mock |
| PVK | PVV de Visa para verificar el PIN (ADR 0024) | token-vault (CDE) |
| KEK | envuelve la DEK de cada token | token-vault (`LocalKeyEncryptionService`; KMS en M6) |
| clave de índice | HMAC del PAN para idempotencia de tokenización | token-vault |
| `QR_TOKEN_KEY` | HMAC del token QR de un solo uso (≥ 256 bits) | qr-service |
| CA de servicios / CA de terminales | firman los certificados mTLS (SAN SPIFFE) y los CRL; ningún contenedor monta su clave privada | `scripts/dev-pki.sh` (ACM Private CA en M6) |
| certificado de servicio | identidad `svc/<nombre>` en HTTPS, gRPC y Kafka | cada servicio |
| certificado de base por rol | CN == rol de Postgres, además de la contraseña | cada servicio, por rol |
| SCRAM de Kafka | segundo factor del mismo servicio que el certificado | `deploy/compose/.env` (`KAFKA_SCRAM_*`) |
