# Perfil ISO 8583:1987 del proyecto

> **Estado: BORRADOR del agente, pendiente de revisión humana.** Basado solo en el estándar público.

Codificación ASCII, bitmap en hex (16 caracteres, 32 con secundario). Framing TCP: 2 bytes binarios big-endian con
el largo, máximo 2048 bytes por mensaje en el gateway. Implementación: `libs/iso8583/MiniSwitchPackager`.
Un campo no definido acá hace fallar el desempaquetado.

| Campo | Nombre | Formato | 0200 | 0210 | 0800/0810 | 0420/0421 | 0430 |
|---|---|---|---|---|---|---|---|
| 2 | PAN | LLNUM ..19 | M | — (nunca se devuelve) | | M | — |
| 3 | Código de procesamiento | N 6 | M | eco | | = 0200 | eco |
| 4 | Importe | N 12 (unidades menores) | M | eco | | = 0200 | eco |
| 7 | Fecha/hora de transmisión (UTC) | N 10 MMDDhhmmss | M | eco | M | M (nuevo) | eco |
| 11 | STAN | N 6 | M | eco | M | = 0200 | eco |
| 12 | Hora local | N 6 | M | eco | | = 0200 | eco |
| 13 | Fecha local | N 4 MMDD | M | eco | | = 0200 | eco |
| 37 | RRN | AN 12 | M | eco | | = 0200 | eco |
| 38 | Código de autorización | AN 6 | | si 00 | |  |  |
| 39 | Código de respuesta | AN 2 | | M | 0810 | M motivo (68/22) | M (00) |
| 41 | Terminal | ANS 8 | M | eco | | = 0200 | eco |
| 42 | Comercio / cajero | ANS 15 | O | eco | | = 0200 | eco |
| 49 | Moneda (ISO 4217 numérica) | N 3 | M | eco | | = 0200 | eco |
| 52 | PIN block (ISO 9564-0, TDES) | B 8 | O | — | | — |  |
| 54 | Importes adicionales (saldo disponible) | LLLVAR ..120 | | O | |  |  |
| 64 | MAC (AES-CMAC truncado a 8) | B 8 | M | M (salvo 63) | | M | M (salvo 63) |
| 70 | Código de gestión de red | N 3 | | | M |  |  |
| 90 | Datos originales: MTI(4)+STAN(6)+fecha/hora transmisión(10)+adquirente(11)+reenviador(11) | N 42 | | | | M |  |
| 128 | MAC con bitmap secundario | B 8 | | | O |  |  |

**MAC**: el campo MAC es siempre el último; se calcula sobre todos los bytes empaquetados que lo preceden (MTI,
bitmap con el bit del MAC encendido y campos). El receptor verifica sobre los bytes recibidos, sin re-empaquetar.

**Reversos (M2)**: el 0420 repite los campos del 0200 original (`= 0200`), con el campo 7 propio, el motivo en el 39
y el campo 90 apuntando al 0200 (MTI 0200 y mismo STAN). 0400/0410 se aceptan con la misma semántica. Spec:
[`M2-reversos.md`](M2-reversos.md).

**Campo 54**: `tipo de cuenta(2) + tipo de importe "02" (disponible)(2) + moneda(3) + C/D + importe(12)`.
