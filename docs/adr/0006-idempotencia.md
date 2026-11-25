# ADR 0006 — Idempotencia por clave natural ISO 8583

**Estado:** Propuesto (borrador del agente, 2026-11-25)

## Decisión
- Clave `(terminal_id, stan, fecha_local, mti_base)` como PK de `processed_message`; `mti_base` iguala 0200 y 0201.
- Se reserva la clave al **inicio** de la transacción (`INSERT ... ON CONFLICT DO NOTHING`). Un duplicado concurrente
  queda bloqueado por el índice único hasta que la primera transacción commitea y luego lee la respuesta guardada.
  Reserva y respuesta se commitean juntas: nunca se ve una clave "a medio procesar".
- Se guarda la huella del contenido. Misma clave con huella distinta = colisión ⇒ 94 sin efecto y sin registrar,
  para que el duplicado legítimo siga recibiendo la respuesta original.

## Consecuencias
- La fecha local es MMDD: la clave se repite cada año. Hace falta purgar registros de más de ~300 días (job en M5).
- Probado en tres niveles: teorema 2 (Lean), tests de aceptación y 32 duplicados concurrentes contra Postgres.
