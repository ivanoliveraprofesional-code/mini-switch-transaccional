package dev.miniswitch.iso8583;

import dev.miniswitch.common.auth.AuthorizationResponse;
import dev.miniswitch.common.iso.Mti;
import dev.miniswitch.common.iso.ResponseCode;
import org.jpos.iso.ISOException;
import org.jpos.iso.ISOMsg;

/** Construccion de respuestas ISO 8583 a partir de la solicitud original. */
public final class Responses {

    /** Campos que se devuelven en eco. El PAN (2) y el PIN block (52) NO se devuelven. */
    private static final int[] ECHO = {
        Fields.PROCESSING_CODE, Fields.AMOUNT, Fields.TRANSMISSION_DATE_TIME, Fields.STAN,
        Fields.LOCAL_TIME, Fields.LOCAL_DATE, Fields.RRN, Fields.TERMINAL_ID, Fields.CARD_ACCEPTOR_ID,
        Fields.CURRENCY, Fields.NETWORK_MGMT_CODE
    };

    private Responses() {
    }

    public static ISOMsg responseTo(ISOMsg request, ResponseCode code) throws IsoFormatException {
        try {
            ISOMsg resp = new ISOMsg();
            resp.setPackager(MiniSwitchPackager.INSTANCE);
            resp.setMTI(new Mti(request.getMTI()).response().value());
            for (int f : ECHO) {
                if (request.hasField(f)) {
                    resp.set(f, request.getString(f));
                }
            }
            resp.set(Fields.RESPONSE_CODE, code.code());
            return resp;
        } catch (ISOException | IllegalArgumentException | IllegalStateException e) {
            throw new IsoFormatException("no se pudo construir la respuesta");
        }
    }

    public static ISOMsg financialResponse(ISOMsg request, AuthorizationResponse auth) throws IsoFormatException {
        ISOMsg resp = responseTo(request, auth.responseCode());
        if (auth.authorizationId() != null) {
            resp.set(Fields.AUTH_ID, auth.authorizationId());
        }
        if (auth.availableBalance() != null && request.hasField(Fields.CURRENCY)) {
            resp.set(Fields.ADDITIONAL_AMOUNTS,
                    additionalAmount(auth.availableBalance(), request.getString(Fields.CURRENCY)));
        }
        return resp;
    }

    /** Campo 54: tipo de cuenta(2) + tipo de importe "02" disponible(2) + moneda(3) + signo C/D + importe(12). */
    static String additionalAmount(long minorUnits, String currency) {
        char sign = minorUnits >= 0 ? 'C' : 'D';
        return "0002" + currency + sign + String.format("%012d", Math.abs(minorUnits));
    }
}
