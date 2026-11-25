package dev.miniswitch.iso8583;

import org.jpos.iso.IFA_BINARY;
import org.jpos.iso.IFA_BITMAP;
import org.jpos.iso.IFA_LLNUM;
import org.jpos.iso.IFA_NUMERIC;
import org.jpos.iso.IF_CHAR;
import org.jpos.iso.ISOBasePackager;
import org.jpos.iso.ISOFieldPackager;

/**
 * Perfil ISO 8583:1987 del proyecto (ASCII, bitmap en hex). Solo se definen los campos que usa el
 * switch: un campo no definido que llegue en un mensaje hace fallar el unpack (rechazo por formato).
 * Documentado en docs/specs/iso8583-perfil.md.
 */
public final class MiniSwitchPackager extends ISOBasePackager {

    public static final MiniSwitchPackager INSTANCE = new MiniSwitchPackager();

    private MiniSwitchPackager() {
        ISOFieldPackager[] f = new ISOFieldPackager[129];
        f[0] = new IFA_NUMERIC(4, "MESSAGE TYPE INDICATOR");
        f[1] = new IFA_BITMAP(16, "BIT MAP");
        f[Fields.PAN] = new IFA_LLNUM(19, "PAN");
        f[Fields.PROCESSING_CODE] = new IFA_NUMERIC(6, "PROCESSING CODE");
        f[Fields.AMOUNT] = new IFA_NUMERIC(12, "AMOUNT, TRANSACTION");
        f[Fields.TRANSMISSION_DATE_TIME] = new IFA_NUMERIC(10, "TRANSMISSION DATE AND TIME");
        f[Fields.STAN] = new IFA_NUMERIC(6, "SYSTEM TRACE AUDIT NUMBER");
        f[Fields.LOCAL_TIME] = new IFA_NUMERIC(6, "TIME, LOCAL TRANSACTION");
        f[Fields.LOCAL_DATE] = new IFA_NUMERIC(4, "DATE, LOCAL TRANSACTION");
        f[Fields.RRN] = new IF_CHAR(12, "RETRIEVAL REFERENCE NUMBER");
        f[Fields.AUTH_ID] = new IF_CHAR(6, "AUTHORIZATION ID RESPONSE");
        f[Fields.RESPONSE_CODE] = new IF_CHAR(2, "RESPONSE CODE");
        f[Fields.TERMINAL_ID] = new IF_CHAR(8, "CARD ACCEPTOR TERMINAL ID");
        f[Fields.CARD_ACCEPTOR_ID] = new IF_CHAR(15, "CARD ACCEPTOR ID CODE");
        f[Fields.ADDITIONAL_AMOUNTS] = new org.jpos.iso.IFA_LLLCHAR(120, "ADDITIONAL AMOUNTS");
        f[Fields.CURRENCY] = new IFA_NUMERIC(3, "CURRENCY CODE, TRANSACTION");
        f[Fields.PIN_BLOCK] = new IFA_BINARY(8, "PIN DATA");
        f[Fields.MAC] = new IFA_BINARY(8, "MAC");
        f[Fields.NETWORK_MGMT_CODE] = new IFA_NUMERIC(3, "NETWORK MANAGEMENT INFORMATION CODE");
        f[Fields.ORIGINAL_DATA_ELEMENTS] = new IFA_NUMERIC(42, "ORIGINAL DATA ELEMENTS");
        f[Fields.REPLACEMENT_AMOUNTS] = new IFA_NUMERIC(42, "REPLACEMENT AMOUNTS");
        f[Fields.MAC_SECONDARY] = new IFA_BINARY(8, "MAC (SECONDARY)");
        setFieldPackager(f);
    }
}
