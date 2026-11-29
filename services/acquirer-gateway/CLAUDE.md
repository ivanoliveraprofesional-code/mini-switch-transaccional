# acquirer-gateway (CDE)

Entrada ISO 8583 de terminales. Es uno de los tres componentes que ven el PAN.

- Orden de `MessageProcessor` (no reordenar): unpack → campo 41 == terminal de la conexión mTLS → terminal ACTIVE
  (ADR 0030) → 0800 → MAC → parse → tokenizar → traducir PIN → router.
  Nada que tenga efecto (tokenizar, rutear) puede ocurrir antes de verificar el MAC (teorema 7).
- Nunca loguear `ISOMsg`, `FinancialRequest.pan().reveal()` ni el frame crudo. `MessageProcessorTest` falla si algún
  log contiene el PAN de prueba.
- Las respuestas financieras se firman con la TAK de la terminal; los rechazos por MAC inválido (63) no.
- Timeout del router = 12 s (ADR 0007). Timeout o 91 ⇒ 91 a la terminal + 0420 automático al SAF (`ReversalSink`).
  Con 92 o cualquier rechazo cierto NO se reversa. Es el único servicio que origina reversos.
- 0400/0420/0421 de la terminal: MAC → parse (campo 90 con MTI 0200 y mismo STAN) → tokenizar → SAF → 0430 00 firmado;
  SAF lleno o journal no escribible ⇒ 96 (sin persistencia no se acusa). `KafkaReversalSink` publica en `auth.reversals`
  con `acks=all`; con `gateway.saf-dir` cada reverso va antes a `FileReversalJournal` (fsync) y se recupera al arrancar.
  Campo 95 (reverso parcial): `FinancialRequest.replacementAmount`, debe ser menor al importe y solo en reversos.
- mTLS (ADR 0018): el puerto 8583 es TLS 1.3 con certificado de la CA de **terminales**; la identidad
  `terminal/<id>` de la conexion viaja con cada frame y un mensaje cuyo campo 41 no es esa terminal se descarta sin
  responder (`outcome=identity_mismatch`), antes del MAC. Al vault va con `svc/acquirer-gateway`.
- Terminal comprometida (ADR 0030): `TerminalRiskDetector` (D1–D5, funcion pura con reloj) + `TerminalGuard` (cuarentena
  local en el acto y publicacion en `terminal.status`, con reintento). `IsoTcpServer` registra las conexiones por
  terminal (D1 = misma identidad desde otra IP; la misma IP reemplaza), las corta al entrar en cuarentena o al
  revocarse el certificado, y chequea estado y CRL en cada frame. El gateway NO acepta terminales hasta leer
  `terminal.status` entero (`gateway.terminal-status-timeout`, si no, no arranca). Tests: `TerminalRiskDetectorTest`,
  `IsoTcpServerCuarentenaTest`, `e2e-tests/TerminalAislamientoEndToEndIT`.
- Fuzzing: `MessageProcessorFuzzTest` (Jazzer). Invariante: nada se tokeniza ni se rutea sin MAC valido de la terminal
  del campo 41 == conexion.
- Conexiones por terminal: como mucho UNA. Desde la misma IP la nueva reemplaza a la anterior; desde otra IP es D1
  (cuarentena y se cortan todas). Tope global `gateway.max-connections` (500). Tests:
  `IsoTcpServerCuarentenaTest` (reemplazo y clon). Cache de tokens con el vault caido: ADR 0032.
