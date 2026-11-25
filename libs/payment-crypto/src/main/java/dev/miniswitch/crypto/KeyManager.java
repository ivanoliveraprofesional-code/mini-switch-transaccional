package dev.miniswitch.crypto;

/**
 * Consulta de claves por alias. No existe ninguna operacion que devuelva material de clave.
 */
public interface KeyManager {

    boolean exists(KeyAlias alias);
}
