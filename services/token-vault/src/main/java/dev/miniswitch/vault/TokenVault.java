package dev.miniswitch.vault;

import dev.miniswitch.common.pan.Luhn;
import dev.miniswitch.common.pan.Pan;
import dev.miniswitch.common.pan.PanToken;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Optional;

/**
 * Tokenizacion (ADR 0009, PCI DSS req. 3).
 * <ul>
 *   <li>Token: mismo largo que el PAN, preserva BIN (6) y ultimos 4, medio aleatorio, nunca pasa Luhn.</li>
 *   <li>Idempotente: indice {@code HMAC-SHA256(clave_indice, PAN)} unico; el mismo PAN da siempre el mismo token
 *       sin poder buscar por PAN en claro.</li>
 *   <li>PAN guardado con AES-256-GCM bajo una DEK por registro, envuelta por la KEK; AAD = token.</li>
 * </ul>
 */
public class TokenVault {

    private static final Logger log = LoggerFactory.getLogger(TokenVault.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final KeyEncryptionService kek;
    private final SecretKeySpec indexKey;

    public TokenVault(JdbcClient jdbc, TransactionTemplate tx, KeyEncryptionService kek, byte[] indexKey) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.kek = kek;
        this.indexKey = new SecretKeySpec(indexKey.clone(), "HmacSHA256");
    }

    public PanToken tokenize(Pan pan) {
        String index = index(pan);
        Optional<String> existing = findByIndex(index);
        if (existing.isPresent()) {
            return new PanToken(existing.get());
        }
        for (int attempt = 0; attempt < 5; attempt++) {
            PanToken token = newToken(pan);
            try {
                tx.executeWithoutResult(s -> insert(token, pan, index));
                log.info("PAN tokenizado: token={}", token.value());
                return token;
            } catch (DuplicateKeyException e) {
                // Otro request tokenizo el mismo PAN en paralelo (indice) o colision de token: reintentar/leer.
                Optional<String> raced = findByIndex(index);
                if (raced.isPresent()) {
                    return new PanToken(raced.get());
                }
            }
        }
        throw new IllegalStateException("no se pudo generar un token unico");
    }

    /** Destokenizacion: solo para el gateway (mTLS, ADR 0018), auditada. */
    public Optional<Pan> detokenize(PanToken token, String caller, String purpose) {
        // Clase y no record: nunca se compara ni se imprime (PAN cifrado y DEK envuelta). Sonar S6218.
        final class Row {
            private final byte[] ct;
            private final byte[] dek;
            private final String keyId;

            Row(byte[] ct, byte[] dek, String keyId) {
                this.ct = ct;
                this.dek = dek;
                this.keyId = keyId;
            }

            byte[] ct() {
                return ct;
            }

            byte[] dek() {
                return dek;
            }

            String keyId() {
                return keyId;
            }
        }
        Optional<Row> row = jdbc.sql("SELECT pan_ciphertext, dek_wrapped, kek_id FROM token WHERE token = :t")
                .param("t", token.value())
                .query((rs, n) -> new Row(rs.getBytes(1), rs.getBytes(2), rs.getString(3))).optional();
        jdbc.sql("INSERT INTO detokenization_audit (token, caller, purpose, found) VALUES (:t, :c, :p, :f)")
                .param("t", token.value()).param("c", caller).param("p", purpose).param("f", row.isPresent())
                .update();
        log.info("destokenizacion token={} caller={} purpose={} found={}", token.value(), caller, purpose,
                row.isPresent());
        return row.map(r -> {
            byte[] dek = kek.unwrap(r.keyId(), r.dek());
            try {
                byte[] pan = LocalKeyEncryptionService.Aead.decrypt(new SecretKeySpec(dek, "AES"), r.ct(),
                        token.value().getBytes(StandardCharsets.US_ASCII));
                try {
                    return Pan.of(new String(pan, StandardCharsets.US_ASCII));
                } finally {
                    Arrays.fill(pan, (byte) 0);
                }
            } finally {
                Arrays.fill(dek, (byte) 0);
            }
        });
    }

    private void insert(PanToken token, Pan pan, String index) {
        byte[] dek = new byte[32];
        RANDOM.nextBytes(dek);
        byte[] panBytes = pan.reveal().getBytes(StandardCharsets.US_ASCII);
        try {
            byte[] ct = LocalKeyEncryptionService.Aead.encrypt(new SecretKeySpec(dek, "AES"), panBytes,
                    token.value().getBytes(StandardCharsets.US_ASCII));
            jdbc.sql("""
                            INSERT INTO token (token, pan_index, pan_ciphertext, dek_wrapped, kek_id, bin, last4)
                            VALUES (:t, :i, :ct, :dek, :kid, :bin, :l4)""")
                    .param("t", token.value()).param("i", index).param("ct", ct)
                    .param("dek", kek.wrap(dek)).param("kid", kek.keyId())
                    .param("bin", pan.bin()).param("l4", pan.last4())
                    .update();
        } finally {
            Arrays.fill(dek, (byte) 0);
            Arrays.fill(panBytes, (byte) 0);
        }
    }

    private Optional<String> findByIndex(String index) {
        return jdbc.sql("SELECT token FROM token WHERE pan_index = :i").param("i", index).query(String.class).optional();
    }

    private String index(Pan pan) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(indexKey);
            return HexFormat.of().formatHex(mac.doFinal(pan.reveal().getBytes(StandardCharsets.US_ASCII)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("error de HMAC");
        }
    }

    static PanToken newToken(Pan pan) {
        String p = pan.reveal();
        int middle = p.length() - 10;
        char[] t = new char[p.length()];
        p.getChars(0, 6, t, 0);
        p.getChars(p.length() - 4, p.length(), t, p.length() - 4);
        for (int i = 6; i < 6 + middle; i++) {
            t[i] = (char) ('0' + RANDOM.nextInt(10));
        }
        // Ajustar el ultimo digito del medio para que el token NO pase Luhn (y nunca sea igual al PAN).
        int adjust = 6 + middle - 1;
        for (int d = 0; d < 10 && (Luhn.isValid(new String(t)) || new String(t).equals(p)); d++) {
            t[adjust] = (char) ('0' + (t[adjust] - '0' + 1) % 10);
        }
        return new PanToken(new String(t));
    }
}
