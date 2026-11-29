package dev.miniswitch.qr.domain;

import dev.miniswitch.qr.domain.QrStateMachine.Kind;
import dev.miniswitch.qr.domain.QrStateMachine.State;

import java.time.Instant;
import java.util.UUID;

/**
 * Sesion QR. El token solo ata estos datos (HMAC); la fuente de verdad es la fila en Postgres.
 *
 * @param panToken        tarjeta virtual de la wallet (sin PIN); qr-service nunca ve un PAN
 * @param terminalId      terminal que escaneo (null hasta el escaneo)
 * @param stan            STAN propio de qr-service (null hasta el escaneo)
 * @param localDate       MMDD del escaneo (parte de la clave de idempotencia en el emisor)
 * @param countedMinor    conteo de billetes informado por la terminal (deposito)
 * @param verifiedMinor   importe verificado por la conciliacion (deposito): es lo que se acredita
 * @param responseCode    codigo del emisor (rechazo) o motivo del cierre
 * @param dispensedMinor  extraccion dispensada en parte: lo que entrego la terminal (0 < d < importe); null = todo
 *                        (o nada, si quedo REVERSED). Es el campo 95 del reverso parcial
 */
public record QrSession(
        UUID id,
        Kind kind,
        String walletId,
        String panToken,
        long amountMinor,
        String currency,
        State state,
        Instant createdAt,
        Instant expiresAt,
        String terminalId,
        String stan,
        String localDate,
        String localTime,
        String transmissionDateTime,
        String rrn,
        String authorizationId,
        Long countedMinor,
        Long verifiedMinor,
        String responseCode,
        Long dispensedMinor) {

    public boolean expiredAt(Instant now) {
        return !now.isBefore(expiresAt);
    }
}
