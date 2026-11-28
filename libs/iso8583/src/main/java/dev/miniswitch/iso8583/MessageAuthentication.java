package dev.miniswitch.iso8583;

import dev.miniswitch.crypto.KeyAlias;
import dev.miniswitch.crypto.MacService;
import org.jpos.iso.ISOMsg;

import java.util.Arrays;

/**
 * MAC de mensajes ISO 8583 (campo 64, o 128 si hay bitmap secundario).
 *
 * <p>Regla del perfil: el campo MAC es siempre el <b>ultimo</b> campo del mensaje y el MAC se calcula
 * sobre los bytes empaquetados que lo preceden (MTI + bitmap, con el bit de MAC encendido, + campos).
 * Asi el receptor verifica sobre los bytes exactos recibidos, sin re-empaquetar.
 * IFA_BINARY(8) ocupa 16 caracteres hex al final del mensaje.
 */
public final class MessageAuthentication {

    private static final int PACKED_MAC_LENGTH = 16;

    private final MacService macService;

    public MessageAuthentication(MacService macService) {
        this.macService = macService;
    }

    /** Agrega el MAC al mensaje y devuelve los bytes listos para enviar. */
    public byte[] signAndPack(ISOMsg msg, KeyAlias key) throws IsoFormatException {
        int macField = macFieldFor(msg);
        msg.set(macField, new byte[8]);
        byte[] packed = IsoCodec.pack(msg);
        byte[] input = Arrays.copyOf(packed, packed.length - PACKED_MAC_LENGTH);
        msg.set(macField, macService.generateMac(key, input));
        return IsoCodec.pack(msg);
    }

    /**
     * Verifica el MAC de un mensaje recibido. {@code false} si falta, si no es el ultimo campo,
     * si la clave no existe o si no coincide.
     */
    public boolean verify(byte[] raw, ISOMsg parsed, KeyAlias key) {
        int macField = macFieldFor(parsed);
        if (!parsed.hasField(macField) || parsed.getMaxField() != macField
                || raw.length <= PACKED_MAC_LENGTH) {
            return false;
        }
        byte[] mac = parsed.getBytes(macField);
        // El MAC viaja en hex y jPOS acepta minusculas al decodificarlo: "fA" y "FA" dan los mismos bytes, y como el MAC
        // no se firma a si mismo, el mismo mensaje con otra codificacion del MAC pasaria. Solo vale la canonica
        // (mayusculas, como la genera signAndPack). Lo encontro el fuzzing (Iso8583FuzzTest, ADR 0028).
        byte[] packedMac = Arrays.copyOfRange(raw, raw.length - PACKED_MAC_LENGTH, raw.length);
        if (mac == null || !Arrays.equals(packedMac, java.util.HexFormat.of().withUpperCase().formatHex(mac)
                .getBytes(java.nio.charset.StandardCharsets.US_ASCII))) {
            return false;
        }
        byte[] input = Arrays.copyOf(raw, raw.length - PACKED_MAC_LENGTH);
        return macService.verifyMac(key, input, mac);
    }

    private static int macFieldFor(ISOMsg msg) {
        for (int i = 65; i < Fields.MAC_SECONDARY; i++) {
            if (msg.hasField(i)) {
                return Fields.MAC_SECONDARY;
            }
        }
        return Fields.MAC;
    }
}
