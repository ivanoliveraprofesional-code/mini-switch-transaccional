# Verificación de PIN — propuestas

> **Estado: DECIDIDO por el humano (2026-11-25): propuesta A. Implementada** (ADR 0024). La C queda descartada como
> fallback de STIP: STIP solo aprueba sin PIN (ADR 0025).

## El problema
Hoy el gateway traduce el PIN block de la TPK de la terminal a la ZPK de la zona (ISO 9564 formato 0) y lo manda al
emisor, pero **nadie lo verifica**. Verificar un PIN siempre requiere tres cosas dentro de un HSM:

1. el **PIN block cifrado** (formato 0, 3 o 4 está ligado al PAN: para descifrarlo hace falta el PAN);
2. una **clave de verificación** (PVK) o de almacenamiento;
3. un **valor de referencia** de la tarjeta, y acá está la decisión: *de dónde sale*.

| Método (estándar público) | Valor de referencia | Necesita el PAN para verificar |
|---|---|---|
| **Visa PVV** | PVV de 4 dígitos (+ índice PVKI), en la base del emisor o en el track 2 | Sí (11 dígitos del PAN entran al cálculo) |
| **IBM 3624 offset** | offset de 4–12 dígitos en la base del emisor | Sí (el "PIN natural" se deriva del PAN) |
| **Base de PINs cifrados** | PIN cifrado bajo una clave de almacenamiento | No necesariamente (se puede indexar por token) |

Y en esta arquitectura **el emisor solo ve tokens** (ADR 0009). Por eso no puede verificar solo.

Dos restricciones que descartan atajos:
- **ISO 9564 formato 4 también lleva el PAN** (bloque PIN + bloque PAN cifrados en cadena). Pasar a formato 4 es
  recomendable por seguridad (AES), pero **no** elimina la dependencia del PAN. *La spec M1 decía lo contrario: era un
  error y ya está corregida.*
- **No se puede traducir de un formato con PAN (0, 3, 4) a formato 1** (sin PAN): los HSM lo bloquean por defecto
  porque habilita ataques sobre el PIN block.

## Propuestas

### A. Servicio de verificación de PIN dentro del CDE (recomendada)
El valor de referencia (PVV u offset, **calculado sobre el PAN real**) vive en la base del emisor, indexado por token. El
emisor no verifica él mismo: llama a un endpoint del CDE que tiene el PAN y el HSM.

```
issuer ── verifyPin(token, pinBlock bajo ZPK, PVV, PVKI) ──▶ token-vault (CDE)
                                                             ├─ destokeniza en memoria (auditado)
                                                             └─ HSM.VerifyPinData(pinBlock, ZPK, PVK, PAN, PVV) → ok / no ok
issuer ◀──────────────────────── ok / no ok ──────────────────┘   (el PAN nunca sale del CDE)
```
- **Pros:** el emisor sigue sin ver el PAN; el PIN nunca está en claro fuera del HSM; el emisor mantiene la decisión y
  el **contador de intentos** (55 → 75 al tercer intento); funciona con PVV o IBM 3624; corresponde 1:1 con
  `VerifyPinData` de AWS Payment Cryptography (el servicio del diseño, §3.13). Es el patrón de los tokens de red
  EMVCo: se destokeniza en un dominio confiable antes de verificar.
- **Contras:** un salto más (≈1–3 ms en red interna) en cada transacción con PIN; el vault pasa a tener una operación
  de criptografía de PIN (más alcance PCI PIN para el vault).
- **Cambios:** endpoint `POST /v1/pin/verify` en token-vault (mTLS, solo `issuer-authorizer`), `PinVerifier` en
  `payment-crypto` + implementación en hsm-mock (PVV), columnas `pvv`/`pvki`/`pin_tries` en `card`, regla nueva en el
  emisor (orden: después de 14 y antes de 57) y su contraparte en el modelo Lean.

### B. Valor de referencia calculado sobre el token
El PVV/offset se calcula **sobre el token** al emitir la tarjeta (el algoritmo solo necesita "11 dígitos de cuenta").
En la frontera gateway → zona, el HSM traduce el PIN block de "formato 0 con PAN" a "formato 0 con token" (traducción
con cambio de cuenta), y el emisor verifica con su propio HSM sin volver al CDE.
- **Pros:** el emisor queda completamente desacoplado del CDE; sin salto extra.
- **Contras:** requiere que el HSM permita traducir con una cuenta de salida distinta de la de entrada (**hay que
  confirmarlo con el proveedor**; no todos lo exponen); si el token se rota hay que regenerar PVVs (re-PIN); el PVV
  del track 2 de la tarjeta física deja de servir.

### C. Verificación en el adquirente con el PVV del track 2
El gateway (CDE) recibe el track 2 (campo 35), que trae el PVV, y verifica con la PVK en el HSM. Al emisor le manda un
indicador "PIN verificado".
- **Pros:** simple, sin base de PVVs.
- **Contras:** la PVK del emisor tiene que estar en el switch; el emisor delega la decisión; el contador de intentos
  queda del lado del switch. Es el modelo de **STIP** (stand-in), no el de un emisor.
- **Uso recomendado:** como fallback de STIP en M2 cuando el emisor no responde, no como camino normal.

### D. Base de PINs cifrados por token
El token-vault guarda el PIN cifrado bajo una clave de almacenamiento del HSM; se verifica comparando dentro del HSM.
- **Pros:** permite cambio de PIN en el cajero sin recalcular PVVs.
- **Contras:** guardar PINs (aunque estén cifrados) sube mucho el alcance y las exigencias de PCI PIN; no aporta nada
  sobre A para un ATM.

## Recomendación
**A para el camino normal + C como fallback de STIP (M2)**, migrando la zona a **formato 4 (AES)** cuando el HSM lo
soporte. Decisión pendiente del humano; cuando se elija se escribe el ADR y se implementa con su regla en Lean.

## Referencias
- ISO 9564-1 (formatos de PIN block) y PCI PIN Security Requirements.
- PCI SSC, *Implementing ISO Format 4 PIN Blocks — Information Supplement*.
- AWS Payment Cryptography: `TranslatePinData` (no permite pasar de formatos con PAN a formato 1) y `VerifyPinData`.
- IBM CCA `CSNBPTR2` (misma restricción de traducción).
