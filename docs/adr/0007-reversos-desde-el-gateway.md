# ADR 0007 — Timeouts escalonados y reversos solo desde el gateway

**Estado:** Aceptado por el humano (2026-11-26). Formaliza arquitectura §3.6.

## Contexto
Un 0200 cruza cuatro saltos (terminal → gateway → Kafka → router → gRPC → issuer). Cualquiera puede demorarse, y un
timeout no dice si el emisor aplicó o no el efecto. Si varias capas originaran reversos podría haber reversos
duplicados o cruzados, y nadie sería responsable de que el reverso llegue.

## Decisión
1. **Timeouts escalonados:** terminal 30 s > gateway 12 s > router 10 s > deadline gRPC al emisor 8 s. Cada capa se
   rinde antes que la de arriba, así el gateway siempre se entera primero de un resultado incierto.
2. **Solo el gateway origina reversos** (0420), cuando el resultado es incierto: timeout del router o respuesta 91.
   El router y el emisor nunca generan reversos.
3. **Store-and-forward por Kafka** (`auth.reversals`): el gateway publica con `acks=all`; el router reintenta hacia el
   emisor con backoff sin confirmar el offset hasta el acuse. Errores permanentes van a una DLT.
4. **El emisor es idempotente** también para reversos y soporta el **reverso antes que la original** con una lápida
   sobre la clave de la original (spec M2, teorema 3).

## Alternativas descartadas
- *Reverso desde el router en su propio timeout:* el router no sabe si el gateway ya respondió a la terminal ni si
  ésta va a reintentar; duplicaría la lógica de reversos.
- *SAF en una tabla del gateway:* el gateway no tiene base (y está en el CDE: agregar una base suma alcance PCI).
  Kafka ya es durable y replicado.
- *Reintentar el 0200 en vez de reversar:* puede duplicar la extracción si el primero sí se aplicó.

## Consecuencias
- Un reverso pendiente bloquea su partición de `auth.reversals` hasta que el emisor vuelva: es lo deseado (orden
  por tarjeta), pero el lag de esa partición tiene que estar en el dashboard.
- Si Kafka está caído, el gateway retiene los reversos en un buffer acotado (el reverso en vuelo también ocupa lugar)
  y, con `gateway.saf-dir`, los escribe antes en un journal local con fsync (`FileReversalJournal`): sobreviven a un
  reinicio del gateway. Es un archivo del contenedor, no una base: no suma alcance PCI como la alternativa descartada.
