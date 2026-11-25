package dev.miniswitch.issuer.domain;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * Evento a publicar (outbox pattern, ADR 0005). Se escribe en la misma transaccion que el efecto;
 * el relay lo publica en Kafka con {@code aggregateId} (account id) como clave.
 * El payload nunca contiene PAN: como mucho el token.
 */
public record OutboxEvent(UUID eventId, String aggregateId, String type, Map<String, Object> payload,
                          Instant createdAt) {
}
