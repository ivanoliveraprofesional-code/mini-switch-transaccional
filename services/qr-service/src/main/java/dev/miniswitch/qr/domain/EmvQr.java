package dev.miniswitch.qr.domain;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Payload QR en formato EMVCo Merchant-Presented Mode (estandar publico): objetos TLV con ID de 2 digitos, largo de 2
 * digitos y valor, terminados en el CRC-16/CCITT-FALSE (ID 63). El token del switch va en la plantilla de cuenta 26
 * (sub-ID 00 = identificador unico global, 01 = token).
 */
public final class EmvQr {

    public static final String GUID = "dev.miniswitch.qr";
    static final String MCC_ATM_CASH = "6011";

    private EmvQr() {
    }

    /** Datos visibles del QR. {@code amountMinor} en centavos, {@code currency} ISO 4217 numerica (p. ej. 032). */
    public record Payload(String token, long amountMinor, String currency, String country, String name, String city) {
    }

    public static String encode(Payload p) {
        StringBuilder sb = new StringBuilder();
        sb.append(tlv("00", "01"));
        sb.append(tlv("01", "12"));
        sb.append(tlv("26", tlv("00", GUID) + tlv("01", p.token())));
        sb.append(tlv("52", MCC_ATM_CASH));
        sb.append(tlv("53", p.currency()));
        sb.append(tlv("54", formatAmount(p.amountMinor())));
        sb.append(tlv("58", p.country()));
        sb.append(tlv("59", p.name()));
        sb.append(tlv("60", p.city()));
        sb.append("6304");
        return sb + crcHex(sb.toString());
    }

    /** Valida estructura y CRC y devuelve el token. Cualquier inconsistencia ⇒ {@link QrToken.InvalidTokenException}. */
    public static String extractToken(String qr) {
        if (qr == null || qr.length() < 8 || qr.length() > 512) {
            throw new QrToken.InvalidTokenException();
        }
        String body = qr.substring(0, qr.length() - 4);
        if (!body.endsWith("6304") || !crcHex(body).equalsIgnoreCase(qr.substring(qr.length() - 4))) {
            throw new QrToken.InvalidTokenException();
        }
        Map<String, String> top = parse(body.substring(0, body.length() - 4));
        if (!"01".equals(top.get("00")) || !top.containsKey("26")) {
            throw new QrToken.InvalidTokenException();
        }
        Map<String, String> account = parse(top.get("26"));
        if (!GUID.equals(account.get("00")) || account.get("01") == null) {
            throw new QrToken.InvalidTokenException();
        }
        return account.get("01");
    }

    static Map<String, String> parse(String s) {
        Map<String, String> out = new LinkedHashMap<>();
        int i = 0;
        while (i < s.length()) {
            if (i + 4 > s.length()) {
                throw new QrToken.InvalidTokenException();
            }
            String id = s.substring(i, i + 2);
            int len;
            try {
                len = Integer.parseInt(s.substring(i + 2, i + 4));
            } catch (NumberFormatException e) {
                throw new QrToken.InvalidTokenException();
            }
            if (!id.chars().allMatch(Character::isDigit) || i + 4 + len > s.length() || out.containsKey(id)) {
                throw new QrToken.InvalidTokenException();
            }
            out.put(id, s.substring(i + 4, i + 4 + len));
            i += 4 + len;
        }
        return out;
    }

    static String tlv(String id, String value) {
        if (value.length() > 99) {
            throw new IllegalArgumentException("valor EMV demasiado largo para el ID " + id);
        }
        return id + String.format("%02d", value.length()) + value;
    }

    static String formatAmount(long minor) {
        return (minor / 100) + "." + String.format("%02d", minor % 100);
    }

    /** CRC-16/CCITT-FALSE (polinomio 0x1021, valor inicial 0xFFFF), como pide EMVCo. */
    static String crcHex(String data) {
        int crc = 0xFFFF;
        for (byte b : data.getBytes(StandardCharsets.UTF_8)) {
            crc ^= (b & 0xFF) << 8;
            for (int k = 0; k < 8; k++) {
                crc = (crc & 0x8000) != 0 ? (crc << 1) ^ 0x1021 : crc << 1;
                crc &= 0xFFFF;
            }
        }
        return String.format("%04X", crc);
    }
}
