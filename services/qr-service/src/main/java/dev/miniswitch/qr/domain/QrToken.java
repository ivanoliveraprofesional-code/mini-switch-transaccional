package dev.miniswitch.qr.domain;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.UUID;

/**
 * Token de un solo uso del QR: {@code base64url(session_id[16] ‖ expira[8] ‖ tag[16])}. El tag es
 * HMAC-SHA256 truncado a 128 bits sobre la sesion, su vencimiento y los datos que ata (tipo, wallet, importe, moneda).
 * La clave nunca sale de esta clase ni se loguea; en produccion vive en KMS (arquitectura 7.6) y se usa por alias.
 */
public final class QrToken {

    static final int TAG_BYTES = 16;
    private static final int TOKEN_BYTES = 16 + 8 + TAG_BYTES;
    private static final byte[] DOMAIN = "QR1".getBytes(StandardCharsets.US_ASCII);

    private final SecretKeySpec key;

    public QrToken(byte[] keyBytes) {
        if (keyBytes == null || keyBytes.length < 32) {
            throw new IllegalArgumentException("la clave HMAC de tokens QR debe tener al menos 256 bits");
        }
        this.key = new SecretKeySpec(keyBytes.clone(), "HmacSHA256");
    }

    /** Lo que el token afirma, antes de verificar el tag contra la sesion guardada. */
    public record Parsed(UUID sessionId, Instant expiresAt, byte[] tag) {
        @Override
        public boolean equals(Object o) {
            return o instanceof Parsed p && sessionId.equals(p.sessionId) && expiresAt.equals(p.expiresAt)
                    && java.util.Arrays.equals(tag, p.tag);
        }

        @Override
        public int hashCode() {
            return java.util.Objects.hash(sessionId, expiresAt, java.util.Arrays.hashCode(tag));
        }

        /** Sin el tag: es el autenticador del QR, no se imprime. */
        @Override
        public String toString() {
            return "Parsed[" + sessionId + ", " + expiresAt + "]";
        }
    }

    public String issue(QrSession s) {
        ByteBuffer b = ByteBuffer.allocate(TOKEN_BYTES);
        b.putLong(s.id().getMostSignificantBits()).putLong(s.id().getLeastSignificantBits());
        b.putLong(s.expiresAt().getEpochSecond());
        b.put(tag(s.id(), s.expiresAt(), s));
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b.array());
    }

    public static Parsed parse(String token) {
        byte[] raw;
        try {
            raw = Base64.getUrlDecoder().decode(token);
        } catch (IllegalArgumentException e) {
            throw new InvalidTokenException();
        }
        if (raw.length != TOKEN_BYTES) {
            throw new InvalidTokenException();
        }
        ByteBuffer b = ByteBuffer.wrap(raw);
        UUID id = new UUID(b.getLong(), b.getLong());
        Instant exp = Instant.ofEpochSecond(b.getLong());
        byte[] tag = new byte[TAG_BYTES];
        b.get(tag);
        return new Parsed(id, exp, tag);
    }

    /** Verifica en tiempo constante que el token fue emitido para esta sesion tal como esta guardada. */
    public boolean verify(Parsed p, QrSession s) {
        if (!p.sessionId().equals(s.id()) || !p.expiresAt().equals(s.expiresAt())) {
            return false;
        }
        return MessageDigest.isEqual(p.tag(), tag(s.id(), s.expiresAt(), s));
    }

    private byte[] tag(UUID id, Instant exp, QrSession s) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            mac.update(DOMAIN);
            mac.update(ByteBuffer.allocate(24).putLong(id.getMostSignificantBits())
                    .putLong(id.getLeastSignificantBits()).putLong(exp.getEpochSecond()).array());
            String bound = String.join("|", s.kind().name(), s.walletId(), Long.toString(s.amountMinor()),
                    s.currency());
            mac.update(bound.getBytes(StandardCharsets.UTF_8));
            return Arrays.copyOf(mac.doFinal(), TAG_BYTES);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC no disponible", e);
        }
    }

    /** Token mal formado o adulterado. Sin detalle: no ayuda a quien prueba tokens. */
    public static final class InvalidTokenException extends RuntimeException {
        public InvalidTokenException() {
            super("token QR invalido");
        }
    }
}
