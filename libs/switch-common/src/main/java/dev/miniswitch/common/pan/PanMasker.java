package dev.miniswitch.common.pan;

/**
 * Enmascara cualquier secuencia de 13 a 19 digitos consecutivos que pase Luhn
 * (posible PAN, ISO/IEC 7812) dejando BIN (6) y ultimos 4 visibles: {@code 411111******1111}.
 *
 * <p>Se aplica como ultima linea de defensa en los logs (invariante: el PAN nunca aparece en logs).
 * Tambien detecta PAN separados por espacios o guiones ("4111 1111 1111 1111").
 *
 * <p>Estrategia: dentro de cada run de digitos se enmascara la <b>union</b> de los "medios" de todas
 * las ventanas de 13 a 19 digitos que pasan Luhn. Elegir una sola ventana no es seguro: con dos PAN
 * concatenados una ventana que cruza el limite puede dejar al segundo visible (lo encontro jqwik).
 * Sobre-enmascarar en un log es aceptable; sub-enmascarar no.
 */
public final class PanMasker {

    static final int MIN_PAN = 13;
    static final int MAX_PAN = 19;

    private PanMasker() {
    }

    public static String mask(String text) {
        if (text == null || text.length() < MIN_PAN) {
            return text;
        }
        StringBuilder out = null;
        int n = text.length();
        int[] positions = new int[n];
        StringBuilder digits = new StringBuilder();
        int i = 0;
        while (i < n) {
            if (!isDigit(text.charAt(i))) {
                i++;
                continue;
            }
            digits.setLength(0);
            int end = i;
            while (end < n) {
                char c = text.charAt(end);
                if (isDigit(c)) {
                    positions[digits.length()] = end;
                    digits.append(c);
                    end++;
                } else if ((c == ' ' || c == '-') && end + 1 < n && isDigit(text.charAt(end + 1))) {
                    end++;
                } else {
                    break;
                }
            }
            boolean[] hide = maskedPositions(digits);
            if (hide != null) {
                if (out == null) {
                    out = new StringBuilder(text);
                }
                for (int k = 0; k < digits.length(); k++) {
                    if (hide[k]) {
                        out.setCharAt(positions[k], '*');
                    }
                }
            }
            i = end;
        }
        return out == null ? text : out.toString();
    }

    private static boolean[] maskedPositions(CharSequence digits) {
        int len = digits.length();
        if (len < MIN_PAN) {
            return null;
        }
        boolean[] hide = null;
        for (int from = 0; from + MIN_PAN <= len; from++) {
            for (int size = MIN_PAN; size <= MAX_PAN && from + size <= len; size++) {
                if (Luhn.isValid(digits.subSequence(from, from + size))) {
                    if (hide == null) {
                        hide = new boolean[len];
                    }
                    for (int k = from + 6; k < from + size - 4; k++) {
                        hide[k] = true;
                    }
                }
            }
        }
        return hide;
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }
}
