package dev.miniswitch.vault;

/**
 * Envuelve/desenvuelve claves de datos (DEK) con la clave maestra (KEK). La KEK nunca sale del servicio
 * de claves: en el emulador AWS es una CMK de KMS (Encrypt/Decrypt por alias, M6); en local,
 * {@link LocalKeyEncryptionService}.
 */
public interface KeyEncryptionService {

    /** Identificador de la KEK usada (permite rotacion: cada registro guarda con que KEK se envolvio). */
    String keyId();

    byte[] wrap(byte[] dek);

    byte[] unwrap(String keyId, byte[] wrappedDek);

    /** Si este servicio desenvuelve un registro con este {@code kek_id} (por defecto, solo el suyo). */
    default boolean handles(String keyId) {
        return keyId().equals(keyId);
    }
}
