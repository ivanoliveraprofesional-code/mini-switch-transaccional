package dev.miniswitch.common.iso;

/**
 * Campos de texto ISO 8583 que se usan como identificadores y terminan en logs, claves e hilos de auditoria
 * (campo 37 RRN, an 12; campo 41 terminal, ans 8). Solo ASCII imprimible: un byte de control o un caracter fuera de
 * rango (p. ej. U+FFFF, que llega por gRPC) no entra al ledger, a la cadena de hash ni a un log.
 */
public final class IsoText {

    private IsoText() {
    }

    /** {@code true} si tiene entre 1 y {@code max} caracteres ASCII imprimibles y no es todo espacios. */
    public static boolean printable(String s, int max) {
        if (s == null || s.isEmpty() || s.length() > max || s.isBlank()) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c > 0x7E) {
                return false;
            }
        }
        return true;
    }
}
