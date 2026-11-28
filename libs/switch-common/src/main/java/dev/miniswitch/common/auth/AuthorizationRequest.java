package dev.miniswitch.common.auth;

import dev.miniswitch.common.iso.Mti;
import dev.miniswitch.common.money.Money;
import dev.miniswitch.common.pan.PanToken;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/**
 * Modelo canonico interno de una solicitud de autorizacion. Lo produce el acquirer-gateway a
 * partir del ISO 8583 y viaja por Kafka y gRPC. <b>Nunca contiene el PAN</b>: solo el token.
 *
 * @param mti                  MTI original (0200, 0201...)
 * @param processingCode       campo 3
 * @param panToken             token del PAN (ADR 0009)
 * @param amount               campo 4 + campo 49
 * @param transmissionDateTime campo 7 (MMDDhhmmss, UTC)
 * @param stan                 campo 11
 * @param localTime            campo 12 (hhmmss)
 * @param localDate            campo 13 (MMDD)
 * @param rrn                  campo 37
 * @param terminalId           campo 41
 * @param cardAcceptorId       campo 42 (puede ser null)
 * @param pinBlockUnderZpk     campo 52 traducido a la clave de zona, en hex (puede ser null)
 * @param replacementAmountMinor campo 95 de un reverso parcial: importe efectivamente dispensado (null = total)
 */
public record AuthorizationRequest(
        String mti,
        String processingCode,
        PanToken panToken,
        Money amount,
        String transmissionDateTime,
        String stan,
        String localTime,
        String localDate,
        String rrn,
        String terminalId,
        String cardAcceptorId,
        String pinBlockUnderZpk,
        Long replacementAmountMinor) {

    public AuthorizationRequest {
        new Mti(mti);
        Objects.requireNonNull(panToken, "panToken");
        Objects.requireNonNull(amount, "amount");
        Objects.requireNonNull(rrn, "rrn");
        // Campo 37 (an 12): termina en logs y en el ledger. Lo encontro IssuerGrpcRobustezProperties (U+FFFF por gRPC).
        if (!dev.miniswitch.common.iso.IsoText.printable(rrn, 12)) {
            throw new IllegalArgumentException("RRN invalido");
        }
        Objects.requireNonNull(terminalId, "terminalId");
        TransactionType.fromProcessingCode(processingCode);
        if (replacementAmountMinor != null && replacementAmountMinor < 0) {
            throw new IllegalArgumentException("importe de reemplazo negativo");
        }
    }

    /** Solicitud sin campo 95 (todo lo que no es un reverso parcial). */
    public AuthorizationRequest(String mti, String processingCode, PanToken panToken, Money amount,
                                String transmissionDateTime, String stan, String localTime, String localDate,
                                String rrn, String terminalId, String cardAcceptorId, String pinBlockUnderZpk) {
        this(mti, processingCode, panToken, amount, transmissionDateTime, stan, localTime, localDate, rrn, terminalId,
                cardAcceptorId, pinBlockUnderZpk, null);
    }

    /** 0120: advice de una aprobacion de STIP (spec M2). */
    public boolean isAdvice() {
        return new Mti(mti).base().equals("0120");
    }

    /** Advice 0120 de esta solicitud (lo genera el router cuando aprueba en STIP). */
    public AuthorizationRequest asAdvice() {
        return new AuthorizationRequest("0120", processingCode, panToken, amount, transmissionDateTime, stan,
                localTime, localDate, rrn, terminalId, cardAcceptorId, null);
    }

    /** Reverso parcial: este 0420 con el importe efectivamente dispensado (campo 95). */
    public AuthorizationRequest withReplacementAmount(long dispensedMinor) {
        return new AuthorizationRequest(mti, processingCode, panToken, amount, transmissionDateTime, stan, localTime,
                localDate, rrn, terminalId, cardAcceptorId, pinBlockUnderZpk, dispensedMinor);
    }

    public IdempotencyKey idempotencyKey() {
        return new IdempotencyKey(terminalId, stan, localDate, new Mti(mti).base());
    }

    /** 0220 con codigo 21: credito de un deposito QR verificado (spec M3, `Switch.credit` en Lean). */
    public boolean isCredit() {
        return new Mti(mti).base().equals("0220") && transactionType() == TransactionType.DEPOSIT;
    }

    /** 0400/0401/0420/0421: reverso de una solicitud financiera (spec M2). */
    public boolean isReversal() {
        String base = new Mti(mti).base();
        return base.equals("0400") || base.equals("0420");
    }

    /**
     * La original que este reverso anula. El reverso repite los campos del 0200 (mismo STAN, RRN, fecha y hora
     * local), asi que la original tiene la misma clave con MTI 0200 y, si los datos de negocio coinciden, la misma
     * huella.
     */
    public AuthorizationRequest asOriginal() {
        return new AuthorizationRequest("0200", processingCode, panToken, amount, transmissionDateTime, stan,
                localTime, localDate, rrn, terminalId, cardAcceptorId, null);
    }

    /** Reverso 0420 de esta solicitud (lo origina el gateway ante un resultado incierto). Sin PIN block. */
    public AuthorizationRequest asReversal() {
        return new AuthorizationRequest("0420", processingCode, panToken, amount, transmissionDateTime, stan,
                localTime, localDate, rrn, terminalId, cardAcceptorId, null);
    }

    public TransactionType transactionType() {
        return TransactionType.fromProcessingCode(processingCode);
    }

    /**
     * Huella de los campos de negocio. Dos mensajes con la misma clave de idempotencia y distinta
     * huella NO son duplicados: son una colision y se rechazan (94) sin efecto.
     * No incluye el PIN block ni el campo 7 (cambia en los reintentos de la terminal).
     */
    public String fingerprint() {
        String canonical = String.join("|",
                new Mti(mti).base(), processingCode, panToken.value(),
                Long.toString(amount.minorUnits()), amount.currency(),
                stan, String.valueOf(localTime), localDate, rrn, terminalId,
                cardAcceptorId == null ? "" : cardAcceptorId);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public String toString() {
        // El PIN block (aun cifrado) no se imprime.
        return "AuthorizationRequest[mti=" + mti + ", pc=" + processingCode + ", token=" + panToken.value()
                + ", amount=" + amount.minorUnits() + "/" + amount.currency() + ", stan=" + stan
                + ", rrn=" + rrn + ", terminal=" + terminalId + "]";
    }
}
