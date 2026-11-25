# Diagramas

| Archivo | Qué muestra |
|---|---|
| [`proyecto-mini-switch-transaccional.drawio`](proyecto-mini-switch-transaccional.drawio) | **Diseño objetivo** (abrir con draw.io / diagrams.net): 1. Arquitectura · 2. Verificación (Lean + tests) · 3. Máquina de estados QR + reversos · 4. Despliegue AWS · 5. Seguridad (zonas y claves) |
| [`01-arquitectura-implementada.md`](01-arquitectura-implementada.md) | Lo que existe hoy en el código (M1) y el estado de cada tramo |
| [`02-secuencia-0200.md`](02-secuencia-0200.md) | Secuencia de un retiro 0200/0210 con los cortes de cada etapa |
| [`03-reglas-del-emisor.md`](03-reglas-del-emisor.md) | Árbol de decisión del emisor (igual en Java y Lean) |
| [`04-modelo-de-datos.md`](04-modelo-de-datos.md) | Esquemas de issuer-authorizer y token-vault con sus defensas en la base |
| [`05-verificacion.md`](05-verificacion.md) | Teoremas Lean ↔ tests Java |
| [`06-pan-y-claves.md`](06-pan-y-claves.md) | Dónde vive el PAN y qué clave protege cada tramo |
| [`07-reversos.md`](07-reversos.md) | M2: reverso automático 0420, store-and-forward, reverso antes de la original |

Los diagramas `.md` están en Mermaid (GitHub los renderiza). Si cambia el código, actualizar el diagrama en la
misma entrega; el README raíz embebe copias de estos diagramas.
