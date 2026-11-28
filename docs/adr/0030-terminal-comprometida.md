# ADR 0030 — Detección y aislamiento de una terminal comprometida

**Estado:** Aceptado (2026-11-28, aprobado por el humano tal cual). Propuesto el 2026-11-27. La política de respuesta la decidió el humano ("cuarentena automática y
reversible; la revocación la confirma un humano"); las reglas y umbrales son del agente. Spec:
`docs/specs/terminal-comprometida.md`.

## Contexto
Con el ADR 0018 una terminal comprometida ya no podía firmar mensajes válidos si se le daba de baja la TAK, pero
seguía conectándose, y nada **detectaba** el compromiso: había señales sueltas (MAC inválido, `identity_mismatch`,
94) y alertas que un humano tenía que mirar. Aislar a tiempo exige detectar, y detectar mal (falsos positivos) deja
cajeros fuera de servicio.

## Decisión
1. **Detector por reglas con puntaje** (spec, D1–D6), en el gateway (señales criptográficas y de comportamiento) y en
   la conciliación (señales de dinero del día). Reglas explicables y testeables: cada disparo dice qué regla y con qué
   evidencia. Señales de **alta confianza** (certificado clonado, una terminal operando en nombre de otra) ponen en
   cuarentena en el acto; las de confianza media suman en una ventana de 10 min con umbral.
2. **Dos niveles de respuesta**:
   - **Cuarentena** automática y reversible: no se mueve dinero (gateway y QR), se cortan las conexiones abiertas. La
     levanta solo operaciones (`svc/ops`).
   - **Revocación** del certificado, irreversible, confirmada por un humano con la clave de la CA (CRL, ADR 0018
     etapa 3): aislamiento total, ni siquiera hay handshake.
3. **Estado compartido por un topic compactado** (`terminal.status`): todas las instancias del gateway y qr-service lo
   aplican; leen el topic completo antes de aceptar terminales (un reinicio no pierde una cuarentena). La instancia que
   detecta aplica la cuarentena localmente sin esperar a Kafka.
4. **Formal**: la máquina de estados ACTIVE / QUARANTINED / REVOKED está en Lean (`Switch.Terminal`, teorema 9):
   REVOKED es absorbente y una terminal que no está ACTIVE no produce efecto en el ledger. El Java se ata al modelo con
   un test basado en modelo, como el resto del núcleo.

## Alternativas descartadas
- *Revocación automática*: más rápida, pero un falso positivo deja el cajero fuera hasta reemitir el certificado y
  la revocación no se deshace. La cuarentena cubre la urgencia (no se mueve dinero) y es reversible.
- *Solo alertas*: depende de que alguien mire a tiempo; un cash-out dura minutos.
- *Modelo de ML / scoring estadístico*: sin datos reales de fraude no se puede entrenar ni validar, y no es
  explicable. Las reglas dejan la puerta abierta: un modelo futuro puede ser una regla más (D7) del mismo detector.
- *Estado en una base compartida*: el gateway no tiene base (y no debe tenerla en el camino crítico); Kafka ya está y
  el topic compactado da el estado actual y su historia.

## Consecuencias
- Umbrales iniciales sin datos reales: se ajustan con la métrica `switch_terminal_risk_score` y los falsos positivos
  que vea operaciones. Cambiar un umbral no exige ADR; cambiar la política (p. ej. revocar sin humano), sí.
- El gateway arranca más lento (lee `terminal.status`) y depende de Kafka para estar listo, como ya dependía para
  autorizar.
- D6 llega tarde (al cierre del día): es la red de seguridad de lo que las reglas en línea no ven.
