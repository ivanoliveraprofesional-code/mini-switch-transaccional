package dev.miniswitch.vault;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;

/**
 * KEK local (AES-256-GCM) para desarrollo y tests. La clave llega por secreto montado / variable de
 * entorno, nunca desde el repo. En el emulador AWS se reemplaza por KMS (ADR 0009).
 */
public final class LocalKeyEncryptionService implements KeyEncryptionService {

    private static final SecureRandom RANDOM = new SecureRandom();
    private final String keyId;
    private final SecretKeySpec kek;

    public LocalKeyEncryptionService(String keyId, byte[] kek) {
        if (kek.length != 32) {
            throw new IllegalArgumentException("la KEK debe ser AES-256");
        }
        this.keyId = keyId;
        this.kek = new SecretKeySpec(kek.clone(), "AES");
    }

    @Override
    public String keyId() {
        return keyId;
    }

    @Override
    public byte[] wrap(byte[] dek) {
        return Aead.encrypt(kek, dek, keyId.getBytes());
    }

    @Override
    public byte[] unwrap(String id, byte[] wrapped) {
        if (!keyId.equals(id)) {
            throw new IllegalStateException("KEK desconocida: " + id);
        }
        return Aead.decrypt(kek, wrapped, keyId.getBytes());
    }

    /** AES-GCM con nonce aleatorio de 96 bits prefijado al ciphertext. */
    static final class Aead {
        private Aead() {
        }

        static byte[] encrypt(SecretKeySpec key, byte[] plaintext, byte[] aad) {
            try {
                byte[] nonce = new byte[12];
                RANDOM.nextBytes(nonce);
                Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
                c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, nonce));
                c.updateAAD(aad);
                byte[] ct = c.doFinal(plaintext);
                return ByteBuffer.allocate(nonce.length + ct.length).put(nonce).put(ct).array();
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("error de cifrado");
            }
        }

        static byte[] decrypt(SecretKeySpec key, byte[] blob, byte[] aad) {
            try {
                Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
                c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, Arrays.copyOf(blob, 12)));
                c.updateAAD(aad);
                return c.doFinal(blob, 12, blob.length - 12);
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("error de descifrado (dato alterado o clave incorrecta)");
            }
        }
    }
}
