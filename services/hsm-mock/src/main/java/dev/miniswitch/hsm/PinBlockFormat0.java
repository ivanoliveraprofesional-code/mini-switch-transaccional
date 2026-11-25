package dev.miniswitch.hsm;

import dev.miniswitch.common.pan.Pan;

/**
 * ISO 9564-1 formato 0 (PIN block "ISO-0"): {@code (0 || len || PIN || F...F) XOR (0000 || 12 digitos del PAN)}.
 * Los 12 digitos son los mas a la derecha del PAN excluyendo el digito verificador.
 * Uso exclusivo dentro del HSM simulado.
 */
final class PinBlockFormat0 {

    private PinBlockFormat0() {
    }

    static byte[] encode(char[] pin, Pan pan) {
        if (pin.length < 4 || pin.length > 12) {
            throw new IllegalArgumentException("largo de PIN invalido");
        }
        char[] pinField = new char[16];
        pinField[0] = '0';
        pinField[1] = Character.forDigit(pin.length, 16);
        for (int i = 0; i < 14; i++) {
            if (i < pin.length) {
                if (pin[i] < '0' || pin[i] > '9') {
                    throw new IllegalArgumentException("PIN no numerico");
                }
                pinField[2 + i] = pin[i];
            } else {
                pinField[2 + i] = 'F';
            }
        }
        byte[] a = hexNibbles(pinField);
        byte[] b = panField(pan);
        byte[] out = new byte[8];
        for (int i = 0; i < 8; i++) {
            out[i] = (byte) (a[i] ^ b[i]);
        }
        java.util.Arrays.fill(pinField, '0');
        java.util.Arrays.fill(a, (byte) 0);
        return out;
    }

    static char[] decode(byte[] clearBlock, Pan pan) {
        byte[] b = panField(pan);
        byte[] a = new byte[8];
        for (int i = 0; i < 8; i++) {
            a[i] = (byte) (clearBlock[i] ^ b[i]);
        }
        int control = (a[0] >> 4) & 0x0F;
        int len = a[0] & 0x0F;
        if (control != 0 || len < 4 || len > 12) {
            throw new IllegalArgumentException("PIN block formato 0 invalido");
        }
        char[] pin = new char[len];
        for (int i = 0; i < 14; i++) {
            int nibble = nibble(a, 2 + i);
            if (i < len) {
                if (nibble > 9) {
                    throw new IllegalArgumentException("PIN block formato 0 invalido");
                }
                pin[i] = (char) ('0' + nibble);
            } else if (nibble != 0xF) {
                throw new IllegalArgumentException("PIN block formato 0 invalido");
            }
        }
        java.util.Arrays.fill(a, (byte) 0);
        return pin;
    }

    private static byte[] panField(Pan pan) {
        String p = pan.reveal();
        String twelve = p.substring(p.length() - 13, p.length() - 1);
        char[] field = ("0000" + twelve).toCharArray();
        return hexNibbles(field);
    }

    private static byte[] hexNibbles(char[] hex) {
        byte[] out = new byte[hex.length / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) ((Character.digit(hex[2 * i], 16) << 4) | Character.digit(hex[2 * i + 1], 16));
        }
        return out;
    }

    private static int nibble(byte[] bytes, int index) {
        int b = bytes[index / 2] & 0xFF;
        return index % 2 == 0 ? b >> 4 : b & 0x0F;
    }
}
