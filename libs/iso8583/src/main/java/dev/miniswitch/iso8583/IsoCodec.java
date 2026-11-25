package dev.miniswitch.iso8583;

import org.jpos.iso.ISOException;
import org.jpos.iso.ISOMsg;

/**
 * Empaquetado/desempaquetado con el perfil del proyecto.
 *
 * <p><b>Nunca</b> loguear un {@link ISOMsg} con {@code dump()} o {@code toString()}: contiene el PAN.
 */
public final class IsoCodec {

    private IsoCodec() {
    }

    public static byte[] pack(ISOMsg msg) throws IsoFormatException {
        try {
            msg.setPackager(MiniSwitchPackager.INSTANCE);
            return msg.pack();
        } catch (ISOException e) {
            throw new IsoFormatException("no se pudo empaquetar el mensaje " + safeMti(msg));
        }
    }

    public static ISOMsg unpack(byte[] bytes) throws IsoFormatException {
        ISOMsg msg = new ISOMsg();
        msg.setPackager(MiniSwitchPackager.INSTANCE);
        try {
            int consumed = msg.unpack(bytes);
            if (consumed != bytes.length) {
                throw new IsoFormatException("bytes sobrantes despues del ultimo campo");
            }
            return msg;
        } catch (ISOException | RuntimeException e) {
            // jPOS puede lanzar RuntimeException (indices, NumberFormat) ante entradas hostiles.
            // No se encadena la causa: su mensaje podria incluir contenido del campo.
            throw new IsoFormatException("mensaje ISO 8583 invalido");
        }
    }

    private static String safeMti(ISOMsg msg) {
        try {
            return msg.getMTI();
        } catch (ISOException e) {
            return "?";
        }
    }
}
