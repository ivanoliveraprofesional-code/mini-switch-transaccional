# acquirer-gateway (CDE)

Entrada ISO 8583 de terminales. Es uno de los tres componentes que ven el PAN.

- Orden de `MessageProcessor` (no reordenar): unpack → campo 41 == terminal de la conexión mTLS → 0800 → MAC → parse →
  tokenizar → traducir PIN → router.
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
- Pendiente: limite de conexiones por terminal.
