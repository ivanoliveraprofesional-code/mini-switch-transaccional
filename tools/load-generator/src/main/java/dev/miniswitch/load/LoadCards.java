package dev.miniswitch.load;

import dev.miniswitch.common.pan.Luhn;

/**
 * Tarjetas y terminales de la carga (spec M4), derivadas del indice: el provisionador las da de alta y el generador
 * las usa sin que ningun PAN se escriba en un archivo. BIN de test 411111 (rutea al emisor del switch), zona
 * 9xxxxxxxx para no chocar con las tarjetas del demo. Todas con PIN 1234.
 */
public final class LoadCards {

    public static final String PIN = "1234";
    /** Menos que el umbral de D5 (15 tarjetas distintas por terminal en 10 min, ADR 0030): la carga no es cash-out. */
    public static final int CARDS_PER_TERMINAL = 10;

    private LoadCards() {
    }

    /** PAN de la tarjeta {@code i} (0..899 999 999), Luhn valido. */
    public static String pan(int i) {
        if (i < 0 || i >= 100_000_000) {
            throw new IllegalArgumentException("indice de tarjeta fuera de rango");
        }
        String body = "411111" + String.format("%09d", 900_000_000 + i);
        return body + Luhn.checkDigit(body);
    }

    /** Cuenta de la tarjeta {@code i} (una cuenta por tarjeta: los limites diarios no se pisan entre terminales). */
    public static String account(int i) {
        return String.format("ACC-CARGA-%06d", i);
    }

    /** Terminal {@code t} (1..999): CARGA001..CARGA999 (campo 41, ans 8). */
    public static String terminal(int t) {
        if (t < 1 || t > 999) {
            throw new IllegalArgumentException("terminal de carga fuera de rango");
        }
        return String.format("CARGA%03d", t);
    }

    /** Tarjeta {@code k} (0..CARDS_PER_TERMINAL-1) de la terminal {@code t}: cada terminal tiene las suyas. */
    public static int cardOf(int t, int k) {
        return (t - 1) * CARDS_PER_TERMINAL + k;
    }
}
