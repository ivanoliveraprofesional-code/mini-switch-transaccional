package dev.miniswitch.iso8583;

import dev.miniswitch.common.auth.TransactionType;
import dev.miniswitch.common.iso.Mti;
import dev.miniswitch.common.money.Money;
import dev.miniswitch.common.pan.Pan;
import dev.miniswitch.crypto.EncryptedPinBlock;
import org.jpos.iso.ISOException;
import org.jpos.iso.ISOMsg;

import java.util.Optional;

/**
 * Vista tipada y validada de un 0200/0201 o de un reverso 0400/0420/0421 recibido. Solo vive dentro del gateway (CDE): tiene el PAN.
 */
public record FinancialRequest(
        Mti mti,
        Pan pan,
        String processingCode,
        Money amount,
        String transmissionDateTime,
        String stan,
        String localTime,
        String localDate,
        String rrn,
        String terminalId,
        String cardAcceptorId,
        Optional<EncryptedPinBlock> pinBlock,
        Optional<Long> replacementAmount) {

    public FinancialRequest {
        // Antes de tokenizar: un RRN con bytes de control es un 30 (formato), no un error despues del vault.
        if (!dev.miniswitch.common.iso.IsoText.printable(rrn, 12)) {
            throw new IllegalArgumentException("RRN invalido");
        }
    }

    public static FinancialRequest parse(ISOMsg msg) throws IsoFormatException {
        try {
            Mti mti = new Mti(msg.getMTI());
            boolean reversal = mti.base().equals("0400") || mti.base().equals("0420");
            if (!mti.base().equals("0200") && !reversal) {
                throw new IsoFormatException("MTI no soportado como solicitud financiera: " + mti);
            }
            if (reversal) {
                validateOriginalData(required(msg, Fields.ORIGINAL_DATA_ELEMENTS), required(msg, Fields.STAN));
            }
            Pan pan = Pan.of(required(msg, Fields.PAN));
            String pc = required(msg, Fields.PROCESSING_CODE);
            TransactionType.fromProcessingCode(pc);
            long amount = Long.parseLong(required(msg, Fields.AMOUNT));
            String currency = required(msg, Fields.CURRENCY);
            String terminalId = required(msg, Fields.TERMINAL_ID).trim();
            if (terminalId.isEmpty()) {
                throw new IsoFormatException("terminal vacia");
            }
            Optional<Long> replacement = Optional.empty();
            if (msg.hasField(Fields.REPLACEMENT_AMOUNTS)) {
                if (!reversal) {
                    throw new IsoFormatException("campo 95 solo en reversos");
                }
                long dispensed = Long.parseLong(msg.getString(Fields.REPLACEMENT_AMOUNTS).substring(0, 12));
                if (dispensed >= amount) {
                    throw new IsoFormatException("el importe dispensado debe ser menor al autorizado");
                }
                replacement = Optional.of(dispensed);
            }
            Optional<EncryptedPinBlock> pin = msg.hasField(Fields.PIN_BLOCK)
                    ? Optional.of(EncryptedPinBlock.of(msg.getBytes(Fields.PIN_BLOCK)))
                    : Optional.empty();
            return new FinancialRequest(mti, pan, pc, Money.of(amount, currency),
                    required(msg, Fields.TRANSMISSION_DATE_TIME),
                    required(msg, Fields.STAN),
                    required(msg, Fields.LOCAL_TIME),
                    required(msg, Fields.LOCAL_DATE),
                    required(msg, Fields.RRN),
                    terminalId,
                    msg.hasField(Fields.CARD_ACCEPTOR_ID) ? msg.getString(Fields.CARD_ACCEPTOR_ID).trim() : null,
                    pin, replacement);
        } catch (ISOException | IllegalArgumentException e) {
            // Los mensajes de Pan/Money/Mti nunca incluyen el valor recibido.
            throw new IsoFormatException("mensaje financiero invalido: " + e.getMessage());
        }
    }

    /**
     * Campo 90 de un reverso (spec M2): MTI original (4) + STAN original (6) + fecha/hora de transmision original
     * (10) + adquirente (11) + reenviador (11). El reverso repite el STAN del 0200, asi que tienen que coincidir.
     */
    static void validateOriginalData(String f90, String stan) throws IsoFormatException {
        if (f90.length() != 42) {
            throw new IsoFormatException("campo 90 con largo invalido");
        }
        if (!new Mti(f90.substring(0, 4)).base().equals("0200")) {
            throw new IsoFormatException("el reverso no referencia un 0200");
        }
        if (!f90.substring(4, 10).equals(stan)) {
            throw new IsoFormatException("el STAN del campo 90 no coincide con el del reverso");
        }
    }

    /** Campo 90 para el reverso de un 0200 con ese STAN y fecha/hora de transmision. */
    public static String originalDataElements(String stan, String transmissionDateTime) {
        return "0200" + stan + transmissionDateTime + "0".repeat(22);
    }

    /** Campo 95 de un reverso parcial: primeros 12 digitos = importe dispensado, el resto en cero. */
    public static String replacementAmounts(long dispensedMinor) {
        return String.format("%012d", dispensedMinor) + "0".repeat(30);
    }

    public boolean isReversal() {
        return mti.base().equals("0400") || mti.base().equals("0420");
    }

    private static String required(ISOMsg msg, int field) throws IsoFormatException {
        if (!msg.hasField(field)) {
            throw new IsoFormatException("falta el campo " + field);
        }
        return msg.getString(field);
    }

    @Override
    public String toString() {
        return "FinancialRequest[mti=" + mti + ", pan=" + pan + ", stan=" + stan + ", rrn=" + rrn
                + ", terminal=" + terminalId + "]";
    }
}
