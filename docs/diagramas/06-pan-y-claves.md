# 06 — Dónde vive el PAN y qué claves protegen cada tramo

Diseño objetivo completo (KMS, DUKPT, control dual): pestaña 5 del `.drawio`. Esto es lo implementado.

```mermaid
flowchart LR
    subgraph TERM["Terminal"]
        P1["PAN en claro<br/>PIN cifrado bajo TPK<br/>MAC con TAK (AES-CMAC)"]
    end
    subgraph CDE["CDE"]
        GW["gateway: tipo Pan<br/>nunca loguea ISOMsg"]
        TV["token-vault:<br/>PAN cifrado AES-256-GCM<br/>DEK envuelta por KEK"]
        HSM["hsm-mock: claves por KeyAlias<br/>DevKeys solo dev/test"]
    end
    subgraph FUERA["Fuera del CDE: solo PanToken"]
        RT["switch-router"]
        IS["issuer-authorizer"]
        LOGS["logs de todos los servicios<br/>pan-safe-logback.xml enmascara Luhn"]
    end
    P1 --> GW
    GW <--> TV
    GW <--> HSM
    GW -- "token + PIN bajo ZPK" --> RT --> IS
```

| Clave (alias) | Uso | Dónde |
|---|---|---|
| TAK por terminal | MAC terminal ↔ gateway | hsm-mock |
| TPK por terminal | PIN block ISO 9564-0 en la terminal | hsm-mock |
| ZPK | PIN en la zona switch ↔ emisor | hsm-mock |
| KEK | envuelve la DEK de cada token | token-vault (`LocalKeyEncryptionService`; KMS pendiente) |
| clave de índice | HMAC del PAN para idempotencia de tokenización | token-vault |
