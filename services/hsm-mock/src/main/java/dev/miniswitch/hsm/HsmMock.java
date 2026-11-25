package dev.miniswitch.hsm;

import dev.miniswitch.common.pan.Pan;
import dev.miniswitch.crypto.CryptoException;
import dev.miniswitch.crypto.EncryptedPinBlock;
import dev.miniswitch.crypto.KeyAlias;
import dev.miniswitch.crypto.KeyManager;
import dev.miniswitch.crypto.MacService;
import dev.miniswitch.crypto.PinTranslator;
import org.bouncycastle.crypto.engines.AESEngine;
import org.bouncycastle.crypto.macs.CMac;
import org.bouncycastle.crypto.params.KeyParameter;

import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.function.Predicate;

/**
 * HSM simulado. <b>Solo para fines didacticos</b>: claves fake, nunca crypto casera en produccion.
 *
 * <ul>
 *   <li>MAC: AES-CMAC (ISO 9797-1 algoritmo 5 / NIST SP 800-38B) truncado a 64 bits.</li>
 *   <li>PIN: ISO 9564-1 formato 0 cifrado con TDES (2 claves) en ECB de un bloque.</li>
 * </ul>
 * El PIN en claro existe solo dentro de {@link #translate} y se borra al salir.
 */
public final class HsmMock implements MacService, PinTranslator, KeyManager {

    public static final int MAC_LENGTH = 8;

    private final Predicate<KeyAlias> keyExists;

    /** @param keyExists politica de que alias existen (el material se deriva con {@link DevKeys}). */
    public HsmMock(Predicate<KeyAlias> keyExists) {
        this.keyExists = keyExists;
    }

    /** Todas las claves "existen": util para tests y desarrollo local. */
    public static HsmMock withAllDevKeys() {
        return new HsmMock(alias -> true);
    }

    @Override
    public boolean exists(KeyAlias alias) {
        return keyExists.test(alias);
    }

    @Override
    public byte[] generateMac(KeyAlias key, byte[] data) {
        requireKey(key, "tak", "zak");
        CMac cmac = new CMac(AESEngine.newInstance(), MAC_LENGTH * 8);
        byte[] k = DevKeys.aesKey(key);
        try {
            cmac.init(new KeyParameter(k));
            cmac.update(data, 0, data.length);
            byte[] out = new byte[MAC_LENGTH];
            cmac.doFinal(out, 0);
            return out;
        } finally {
            Arrays.fill(k, (byte) 0);
        }
    }

    @Override
    public boolean verifyMac(KeyAlias key, byte[] data, byte[] mac) {
        if (mac == null || mac.length != MAC_LENGTH || !exists(key)) {
            return false;
        }
        return MessageDigest.isEqual(generateMac(key, data), mac);
    }

    @Override
    public EncryptedPinBlock translate(EncryptedPinBlock pinBlock, Pan pan, KeyAlias from, KeyAlias to) {
        try {
            requireKey(from, "tpk", "zpk");
            requireKey(to, "tpk", "zpk");
        } catch (CryptoException e) {
            throw new PinTranslationException(e.getMessage());
        }
        byte[] clear = tdes(Cipher.DECRYPT_MODE, from, pinBlock.bytes());
        char[] pin = null;
        try {
            pin = PinBlockFormat0.decode(clear, pan);
            byte[] reencoded = PinBlockFormat0.encode(pin, pan);
            byte[] out = tdes(Cipher.ENCRYPT_MODE, to, reencoded);
            Arrays.fill(reencoded, (byte) 0);
            return EncryptedPinBlock.of(out);
        } catch (IllegalArgumentException e) {
            throw new PinTranslationException("PIN block invalido o clave incorrecta");
        } finally {
            Arrays.fill(clear, (byte) 0);
            if (pin != null) {
                Arrays.fill(pin, '0');
            }
        }
    }

    /**
     * Cifra un PIN como lo haria el PIN pad (EPP) de una terminal. Solo lo usa el terminal-simulator.
     */
    public EncryptedPinBlock encryptPinAtTerminal(char[] pin, Pan pan, KeyAlias terminalPinKey) {
        requireKey(terminalPinKey, "tpk");
        byte[] clear = PinBlockFormat0.encode(pin, pan);
        try {
            return EncryptedPinBlock.of(tdes(Cipher.ENCRYPT_MODE, terminalPinKey, clear));
        } finally {
            Arrays.fill(clear, (byte) 0);
        }
    }

    /**
     * Verificacion de PIN contra un valor de referencia. Solo para tests del propio mock:
     * la verificacion de PIN en el emisor esta abierta (ver docs/specs/M1-autorizacion-0200.md).
     */
    boolean pinMatches(EncryptedPinBlock pinBlock, Pan pan, KeyAlias key, char[] expected) {
        byte[] clear = tdes(Cipher.DECRYPT_MODE, key, pinBlock.bytes());
        char[] pin = PinBlockFormat0.decode(clear, pan);
        try {
            return Arrays.equals(pin, expected);
        } finally {
            Arrays.fill(pin, '0');
            Arrays.fill(clear, (byte) 0);
        }
    }

    private void requireKey(KeyAlias alias, String... allowedTypes) {
        String type = alias.value().substring(0, alias.value().indexOf('/'));
        if (Arrays.stream(allowedTypes).noneMatch(type::equals)) {
            throw new CryptoException("uso de clave no permitido para el tipo " + type);
        }
        if (!exists(alias)) {
            throw new CryptoException("clave inexistente: " + alias.value());
        }
    }

    private static byte[] tdes(int mode, KeyAlias alias, byte[] block) {
        byte[] k16 = DevKeys.tdesKey(alias);
        byte[] k24 = Arrays.copyOf(k16, 24);
        System.arraycopy(k16, 0, k24, 16, 8);
        try {
            Cipher c = Cipher.getInstance("DESede/ECB/NoPadding");
            c.init(mode, new SecretKeySpec(k24, "DESede"));
            return c.doFinal(block);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("error de cifrado", e);
        } finally {
            Arrays.fill(k16, (byte) 0);
            Arrays.fill(k24, (byte) 0);
        }
    }
}
