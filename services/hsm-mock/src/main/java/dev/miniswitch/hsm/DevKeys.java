package dev.miniswitch.hsm;

import dev.miniswitch.crypto.KeyAlias;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;

/**
 * Derivacion DETERMINISTICA de claves de desarrollo a partir del alias.
 *
 * <p><b>SOLO PARA DESARROLLO Y TESTS.</b> Permite que el simulador de terminal y el gateway compartan
 * claves fake sin distribuir material de claves. Es exactamente lo que un sistema real NUNCA debe
 * hacer (control dual, conocimiento dividido, DUKPT: ADR 0017, M2+).
 */
public final class DevKeys {

    private static final String DOMAIN = "mini-switch|DEV-ONLY-FAKE-KEY|";

    private DevKeys() {
    }

    /** AES-128 para MAC (tak/...). */
    public static byte[] aesKey(KeyAlias alias) {
        return Arrays.copyOf(sha256(DOMAIN + "aes|" + alias.value()), 16);
    }

    /** TDES de doble largo (16 bytes) para PIN (tpk/..., zpk/...). */
    public static byte[] tdesKey(KeyAlias alias) {
        return Arrays.copyOf(sha256(DOMAIN + "tdes|" + alias.value()), 16);
    }

    private static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
