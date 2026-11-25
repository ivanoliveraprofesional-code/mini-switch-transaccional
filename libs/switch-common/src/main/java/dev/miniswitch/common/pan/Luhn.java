package dev.miniswitch.common.pan;

/**
 * Algoritmo de Luhn (ISO/IEC 7812-1, anexo B).
 */
public final class Luhn {

    private Luhn() {
    }

    /** {@code true} si la secuencia (solo digitos, al menos 2) tiene digito verificador Luhn valido. */
    public static boolean isValid(CharSequence digits) {
        int n = digits.length();
        if (n < 2) {
            return false;
        }
        int sum = 0;
        boolean dbl = false;
        for (int i = n - 1; i >= 0; i--) {
            char c = digits.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
            int d = c - '0';
            if (dbl) {
                d *= 2;
                if (d > 9) {
                    d -= 9;
                }
            }
            sum += d;
            dbl = !dbl;
        }
        return sum % 10 == 0;
    }

    /** Calcula el digito verificador para el payload dado (sin el digito). */
    public static char checkDigit(CharSequence payload) {
        int sum = 0;
        boolean dbl = true;
        for (int i = payload.length() - 1; i >= 0; i--) {
            char c = payload.charAt(i);
            if (c < '0' || c > '9') {
                throw new IllegalArgumentException("payload no numerico");
            }
            int d = c - '0';
            if (dbl) {
                d *= 2;
                if (d > 9) {
                    d -= 9;
                }
            }
            sum += d;
            dbl = !dbl;
        }
        return (char) ('0' + (10 - sum % 10) % 10);
    }
}
